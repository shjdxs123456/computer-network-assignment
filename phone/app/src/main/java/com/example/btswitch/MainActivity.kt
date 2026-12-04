package com.example.btswitch

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import rikka.shizuku.Shizuku

/**
 * MainActivity —— 唯一的界面：状态页 + 启停入口。
 *
 * 职责：把用户要填的（电脑 IP / 端口 / 配对码）收集起来，去启动/停止 PlaybackService；
 *       同时显示三样状态——Shizuku 是否就绪、是否连上电脑、电脑当前决策（谁在播）。
 *
 * 三块状态的来源：
 *   1. Shizuku 状态：直接查 ShizukuShell（isReady / hasPermission），并在授权回调里刷新。
 *   2. 连接/决策状态：PlaybackService 通过本地广播 ACTION_STATE_CHANGED 推过来，
 *      onResume 注册接收器、onPause 注销（只在界面可见时刷新，省电）。
 *
 * 注意：这里不做任何 shell / 网络操作（那些都在 PlaybackService 的子线程里），
 *       本类只负责"填参数、点按钮、看状态"，全部轻量、跑在主线程安全。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** 通知权限请求码（Android 13+ 前台服务通知需要）。 */
        private const val REQ_NOTIF = 2002
        /** 端口未填时的默认值，与电脑端 DEFAULT_PORT 对齐。 */
        private const val DEFAULT_PORT = 8765
    }

    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etPairCode: EditText
    private lateinit var btnShizuku: Button
    private lateinit var btnToggle: Button
    private lateinit var tvShizuku: TextView
    private lateinit var tvConn: TextView
    private lateinit var tvDecision: TextView

    /** Shizuku 授权结果回调：授权框被用户点掉后触发，据此刷新授权状态显示。 */
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == ShizukuShell.REQUEST_CODE) {
            refreshShizuku()
        }
    }

    /** 接收 PlaybackService 的状态广播，刷新连接/决策显示。 */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val connected = intent?.getBooleanExtra(PlaybackService.EXTRA_CONNECTED, false) ?: false
            val mode = intent?.getStringExtra(PlaybackService.EXTRA_MODE) ?: "none"
            updateState(connected, mode)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        etHost = findViewById(R.id.et_host)
        etPort = findViewById(R.id.et_port)
        etPairCode = findViewById(R.id.et_pair_code)
        btnShizuku = findViewById(R.id.btn_shizuku)
        btnToggle = findViewById(R.id.btn_toggle)
        tvShizuku = findViewById(R.id.tv_shizuku)
        tvConn = findViewById(R.id.tv_conn)
        tvDecision = findViewById(R.id.tv_decision)

        loadConfig()
        btnShizuku.setOnClickListener { ShizukuShell.requestPermission() }
        btnToggle.setOnClickListener { toggleService() }

        requestNotifPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        // 授权回调：注册监听（add 与 remove 成对，onResume/onPause 各一次）
        runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }
        // 状态广播：只在界面可见时接收（RECEIVER_NOT_EXPORTED 限制只收本 App 广播）
        ContextCompat.registerReceiver(
            this, stateReceiver,
            IntentFilter(PlaybackService.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshShizuku()
        syncToggleButton()
    }

    override fun onPause() {
        super.onPause()
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        runCatching { unregisterReceiver(stateReceiver) }
    }

    /**
     * 刷新 Shizuku 状态显示和授权按钮的可用性。
     *
     * 三种状态：未运行 / 运行中未授权 / 已授权。
     * 授权按钮只在"运行中未授权"时可点，其余状态禁用或变文案。
     */
    private fun refreshShizuku() {
        when {
            !ShizukuShell.isReady() -> {
                tvShizuku.text = "未运行：请先打开并启动 Shizuku App"
                btnShizuku.isEnabled = false
                btnShizuku.text = "申请授权"
            }
            !ShizukuShell.hasPermission() -> {
                tvShizuku.text = "Shizuku 运行中，但未授权"
                btnShizuku.isEnabled = true
                btnShizuku.text = "申请授权"
            }
            else -> {
                tvShizuku.text = "已授权，可正常使用"
                btnShizuku.isEnabled = false
                btnShizuku.text = "已授权"
            }
        }
    }

    /**
     * 按服务真实状态同步"启动/停止"按钮文案。
     * 处理"Activity 被销毁重建、但前台服务还在跑"的情况。
     */
    private fun syncToggleButton() {
        btnToggle.text = if (PlaybackService.isRunning) "停止服务" else "启动服务"
    }

    /**
     * 启动 / 停止服务。
     *
     * 启动前校验：Shizuku 已授权、IP 与配对码非空，并把用户填的配置存起来。
     * 端口留空则用默认 8765。
     */
    private fun toggleService() {
        if (PlaybackService.isRunning) {
            stopService(Intent(this, PlaybackService::class.java))
            btnToggle.text = "启动服务"
            tvConn.text = "未连接"
            tvDecision.text = "决策：—"
            return
        }

        if (!ShizukuShell.hasPermission()) {
            Toast.makeText(this, "请先授权 Shizuku", Toast.LENGTH_SHORT).show()
            return
        }
        val host = etHost.text.toString().trim()
        val pairCode = etPairCode.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, "请填电脑 IP", Toast.LENGTH_SHORT).show()
            return
        }
        if (pairCode.isEmpty()) {
            Toast.makeText(this, "请填配对码", Toast.LENGTH_SHORT).show()
            return
        }
        val port = etPort.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT

        saveConfig(host, port, pairCode)

        val intent = Intent(this, PlaybackService::class.java).apply {
            putExtra(PlaybackService.EXTRA_HOST, host)
            putExtra(PlaybackService.EXTRA_PORT, port)
            putExtra(PlaybackService.EXTRA_PAIR_CODE, pairCode)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)  // 前台服务必须用这个方法启动（O 及以上）
        } else {
            startService(intent)
        }
        btnToggle.text = "停止服务"  // 服务 isRunning 稍后置 true，这里先改文案避免闪烁
    }

    /**
     * 按广播内容刷新连接/决策显示。
     */
    private fun updateState(connected: Boolean, mode: String) {
        tvConn.text = if (connected) "已连接" else "未连接"
        tvDecision.text = when (mode) {
            "pc" -> "决策：电脑播放"
            "phone" -> "决策：手机播放"
            else -> "决策：空闲"
        }
    }

    /**
     * 把用户填的配置存进 SharedPreferences，下次打开自动回填。
     */
    private fun saveConfig(host: String, port: Int, pairCode: String) {
        getSharedPreferences("btswitch", MODE_PRIVATE).edit()
            .putString("host", host)
            .putInt("port", port)
            .putString("pair_code", pairCode)
            .apply()
    }

    /**
     * 回填上次保存的配置（端口没保存过时留空，靠 hint 提示默认值）。
     */
    private fun loadConfig() {
        val prefs = getSharedPreferences("btswitch", MODE_PRIVATE)
        etHost.setText(prefs.getString("host", ""))
        val port = prefs.getInt("port", -1)
        etPort.setText(if (port > 0) port.toString() else "")
        etPairCode.setText(prefs.getString("pair_code", ""))
    }

    /**
     * Android 13+ 前台服务通知需要运行时权限，缺了就申请。
     */
    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF
            )
        }
    }
}
