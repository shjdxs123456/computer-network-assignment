package com.example.btswitch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.UUID

/**
 * PlaybackService —— 前台服务，把前面几个模块拼起来的"总指挥"。
 *
 * 职责：
 *   1. 持有 NetClient（连电脑、配对、心跳、收发）。
 *   2. 跑一个 1 秒轮询线程：读状态 → 连续 2 次 PLAYING 才认定在播 → 状态有变
 *      或每 1 秒兜底就发 phone_state 上报。
 *   3. 收到 pause_cmd 就调 MediaPauser 回 pause_ack；收到 decision 就更新通知。
 *   4. 用前台服务 + 常驻通知保活（后台不被系统杀）。
 *
 * 配置从哪来：
 *   host / port / pair_code 由 MainActivity 通过 Intent extras 传入（用户填的）。
 *   device_id 首次启动生成后存 SharedPreferences；device_name 直接取 Build.MODEL。
 *
 * 状态对外暴露：
 *   连接状态、当前决策 mode 通过本地广播（ACTION_STATE_CHANGED）发给 MainActivity，
 *   同时更新前台通知文案。广播用 setPackage 限制在本 App 内，不外泄。
 *
 * 线程注意：所有 shell（ShizukuShell.exec）和网络（NetClient 的 read/write）
 *   都在子线程跑，主线程只做 onStartCommand 这些轻量启动工作，避免 ANR。
 */
class PlaybackService : Service() {

    companion object {
        /** MainActivity 启动服务时带的 extras 键。 */
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PAIR_CODE = "pair_code"

        /** 状态广播 action，MainActivity 据此刷新状态页。 */
        const val ACTION_STATE_CHANGED = "com.example.btswitch.action.STATE_CHANGED"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_MODE = "mode"

        private const val CHANNEL_ID = "btswitch"
        private const val NOTIFICATION_ID = 1
        private const val DEFAULT_PORT = 8765  // 与电脑端 protocol.py 的 DEFAULT_PORT 对齐

        /**
         * 服务是否正在运行（跨 Activity 实例的静态标志）。
         * MainActivity 退出再回来时靠它恢复"启动/停止"按钮的真实状态——
         * 前台服务与 Activity 同进程，进程被杀则两者一起消失，所以静态标志足够准确。
         */
        @Volatile var isRunning = false

        /** 轮询周期（秒），协议第 8 节约定 1 秒。 */
        private const val POLL_MS = 1000L
        /** 连续读到"非播放"的次数阈值：停止播放连续 2 次才认定已停（防误判）。 */
        private const val PLAYING_CONFIRM = 2
    }

    private var net: NetClient? = null
    private var pollThread: Thread? = null

    @Volatile private var running = false       // 总开关：置 false 让轮询线程退出
    @Volatile private var connected = false     // 当前是否连上电脑（供通知/广播）
    @Volatile private var lastMode = "none"     // 电脑最近的决策（供通知/广播）

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("未连接"))
    }

    /**
     * 启动服务：读入配置，启动 NetClient 和轮询线程。
     *
     * 入参：intent 带 host / port / pair_code。
     * 返回：START_NOT_STICKY —— 服务被系统杀掉后不自动重启（重启时 intent 为 null，
     *       拿不到用户填的 IP/配对码，与其带着旧配置空跑，不如让用户重开 App 再启）。
     * 异常：无。
     * 依赖：getOrCreateDeviceId、NetClient、startPolling。
     * 副作用：建 TCP 连接、起子线程、更新通知。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = intent?.getStringExtra(EXTRA_HOST) ?: run { stopSelf(); return START_NOT_STICKY }
        val port = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        val pairCode = intent?.getStringExtra(EXTRA_PAIR_CODE) ?: run { stopSelf(); return START_NOT_STICKY }

        startAll(host, port, pairCode)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null  // 不绑定，纯 startService 方式

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    /**
     * 用最新配置（重新）启动连接和轮询。重复启动服务时会先停掉旧的。
     */
    private fun startAll(host: String, port: Int, pairCode: String) {
        stopAll()  // 若已在运行，先停旧连接/旧轮询，避免两条连接并存

        running = true
        isRunning = true
        net = NetClient(
            host = host,
            port = port,
            pairCode = pairCode,
            deviceId = getOrCreateDeviceId(),
            deviceName = Build.MODEL,
            onDecision = { handleDecision(it) },
            onPauseCmd = { handlePauseCmd(it) },
            onConnChange = { handleConnChange(it) },
        )
        net?.start()
        startPolling()
    }

    /**
     * 停掉连接和轮询（onDestroy 与重复启动共用）。
     */
    private fun stopAll() {
        running = false
        isRunning = false
        net?.stop()
        net = null
        pollThread?.interrupt()  // 打断 sleep，让轮询线程尽快退出
        pollThread = null
        if (connected) {
            connected = false
            notifyState()
        }
    }

    /**
     * 起 1 秒轮询线程：读状态 → 防抖判定 → 变化/兜底上报 phone_state。
     *
     * 上报规则（协议 M4）：
     *   - 读到 state==3 立即认定 playing=true（响应快）；停止才连续 2 次非 3 才认定
     *     playing=false（防误判停止）
     *   - 状态有变立即发；即使没变也每 1 秒兜底发一次（让电脑区分"没播"和"掉线"）
     *   - 200ms 限速（轮询周期 1 秒已天然满足，仍保留判断对齐协议）
     */
    private fun startPolling() {
        pollThread = Thread {
            var seq = 0
            var lastPkg: String? = null
            var lastStateCode = -1
            var playing = false       // 当前认定是否在播（黏性）
            var playingPkg = ""       // 在播（或刚停待确认）的包名
            var stoppedStreak = 0     // 连续读到"非播放"的次数
            var lastSendAt = 0L

            while (running) {
                // 读状态可能因 Shizuku 未就绪/未授权抛异常，包一层降级为"无会话"
                val now = runCatching { MediaStateReader.readNowPlaying() }.getOrNull()

                // 不对称防抖：开始播放立即认定（响应快），停止播放连续 PLAYING_CONFIRM
                // 次非播放才认定（防误判停止）。原来"开始也要连续 2 次"让响应慢约 1 秒。
                if (now?.state == 3) {
                    playing = true
                    playingPkg = now.pkg
                    stoppedStreak = 0
                } else {
                    stoppedStreak++
                    if (stoppedStreak >= PLAYING_CONFIRM) {
                        playing = false
                        playingPkg = ""
                    }
                }

                val pkg = playingPkg
                val stateCode = now?.state ?: 0

                val changed = pkg != lastPkg || stateCode != lastStateCode
                val nowMs = System.currentTimeMillis()
                val dueFallback = nowMs - lastSendAt >= POLL_MS
                val rateOk = nowMs - lastSendAt >= 200

                if (rateOk && (changed || dueFallback)) {
                    net?.sendPhoneState(++seq, playing, pkg, appNameOf(pkg), stateCode)
                    lastPkg = pkg
                    lastStateCode = stateCode
                    lastSendAt = nowMs
                }

                try {
                    Thread.sleep(POLL_MS)
                } catch (e: InterruptedException) {
                    break  // stopAll() 里 interrupt 触发，退出循环
                }
            }
        }.apply { start() }
    }

    /**
     * 处理电脑发来的 decision：更新 lastMode，刷新通知和广播。
     *
     * 入参：msg (JSONObject)：含 mode（pc/phone/none）等字段。
     * 异常：无。
     * 副作用：更新通知文案、发本地广播。
     */
    private fun handleDecision(msg: JSONObject) {
        lastMode = msg.optString("mode", "none")
        notifyState()
    }

    /**
     * 处理电脑发来的 pause_cmd：调 MediaPauser 暂停并回 pause_ack。
     *
     * 入参：msg (JSONObject)：含 cmd_id。
     * 异常：无（MediaPauser 的异常在这里不吞掉会导致回调线程崩溃，包一层降级为失败）。
     * 依赖：MediaPauser.pause、NetClient.sendPauseAck。
     * 副作用：真的暂停手机当前播放、发 pause_ack。
     */
    private fun handlePauseCmd(msg: JSONObject) {
        val cmdId = msg.optInt("cmd_id", -1)
        val (ok, stateCode, err) = runCatching { MediaPauser.pause() }
            .getOrElse { Triple(false, 0, "NO_CONTROL") }  // Shizuku 异常 = 没控制权
        net?.sendPauseAck(cmdId, ok, stateCode, err)
    }

    /**
     * 连接状态变化：更新 connected，刷新通知和广播。
     */
    private fun handleConnChange(c: Boolean) {
        connected = c
        notifyState()
    }

    /**
     * 更新前台通知文案 + 发本地广播（两者统一从这里走）。
     */
    private fun notifyState() {
        val text = when {
            !connected -> "未连接"
            lastMode == "pc" -> "已连接 · 电脑播放"
            lastMode == "phone" -> "已连接 · 手机播放"
            else -> "已连接 · 空闲"
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification(text))

        val intent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)  // 限制只在本 App 内传播，不发到系统
            putExtra(EXTRA_CONNECTED, connected)
            putExtra(EXTRA_MODE, lastMode)
        }
        sendBroadcast(intent)
    }

    /**
     * 把包名解析成 App 显示名（用 PackageManager 的 label）；查不到就用包名兜底。
     */
    private fun appNameOf(pkg: String): String {
        if (pkg.isEmpty()) return ""
        return runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)
    }

    /**
     * 取设备唯一标识：首次生成 UUID 存 SharedPreferences，之后复用。
     */
    private fun getOrCreateDeviceId(): String {
        val prefs = getSharedPreferences("btswitch", MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    /**
     * 建通知渠道（Android 8+ 需要，8 以下忽略）。
     */
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "蓝牙耳机调度", NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    /**
     * 构建一条前台通知，点击回到 MainActivity。
     */
    private fun buildNotification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)  // 系统自带图标，先占位
            .setContentTitle("蓝牙耳机调度")
            .setContentText(text)
            .setOngoing(true)  // 常驻，用户划不掉
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
}
