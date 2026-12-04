package com.example.btswitch

import org.json.JSONObject
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * NetClient —— 手机端的 TCP 客户端：建连、配对、心跳、重连、收发。
 *
 * 职责：管理"连接的一生"——连上电脑、发 hello 配对、定时心跳、断线按退避重连、
 *       把收到的报文按 type 路由给回调。它**不解析播放状态、不执行暂停**：
 *       那些由外部的回调（onDecision / onPauseCmd）和 PlaybackService 负责。
 *
 * 依赖：NetFrame（帧收发）。用到的 JSONObject 来自 org.json（Android 自带，无需额外依赖）。
 * 副作用：真实建立/关闭 TCP 连接、发送网络报文、回调 UI 状态。
 *
 * 线程模型（关键）：
 *   1. start() 起一个「连接管理线程」，跑"连接 → 收发 → 断开 → 退避重连"循环。
 *   2. 连上后另起一个「心跳线程」，每 3 秒发 ping。
 *   3. 两个线程都会往同一个 socket 写 → 所以所有写都走加锁的 send()，防止帧交错损坏。
 *
 * 三个 volatile 字段的含义：
 *   running —— 总开关，stop() 置 false，所有线程据此退出。
 *   sock    —— 当前连接的 socket，stop() 靠 close() 它来打断阻塞中的 read。
 *   out     —— 当前连接的输出流，null 表示未连接；心跳线程靠它判断"连接是否还在"。
 */
class NetClient(
    private val host: String,          // 电脑 IP（用户填 / UDP 发现）
    private val port: Int,             // 电脑 TCP 端口（默认 8765）
    private val pairCode: String,      // 配对码（hello 时带上，电脑校验）
    private val deviceId: String,      // 手机唯一标识（首次启动生成并持久化）
    private val deviceName: String,    // 手机型号，仅显示用
    private val onDecision: (JSONObject) -> Unit,   // 收到 decision 时回调（给 UI 显示）
    private val onPauseCmd: (JSONObject) -> Unit,   // 收到 pause_cmd 时回调（去执行暂停）
    private val onConnChange: (Boolean) -> Unit,    // 连接状态变化回调（给 UI / 通知）
) {

    companion object {
        private const val PROTO_VER = 1                 // 协议版本，与电脑端 PROTO_VER 对齐
        private const val HEARTBEAT_S = 3L              // 心跳周期（秒），与电脑端 HEARTBEAT_S 对齐
        private const val CONNECT_TIMEOUT_MS = 5000     // TCP connect 超时 5 秒
        private const val APP_VER = "1.0"               // 本 App 版本，写进 hello；与 build.gradle.kts 的 versionName 一致
    }

    @Volatile private var running = false             // 总开关
    @Volatile private var sock: Socket? = null        // 当前连接
    @Volatile private var out: OutputStream? = null   // 当前输出流
    private val writeLock = Any()                     // 写锁：串行化所有写操作

    /**
     * 启动连接管理线程（只调用一次）。
     *
     * 作用：起一个线程，循环"建连 → 收发 → 断开 → 退避重连（1s/2s/4s/8s/10s 封顶）"。
     * 入参：无。
     * 返回：无。
     * 异常：无（内部线程的所有异常都在 connectAndServe 里消化）。
     * 依赖：connectAndServe()。
     * 副作用：起一个后台线程；直到 stop() 才结束。
     */
    fun start() {
        running = true
        Thread {
            var backoff = 1  // 重连等待秒数，指数增长、封顶 10
            while (running) {
                val retry = connectAndServe()
                if (!retry) break      // 配对失败（hello_reject），不再重连
                if (!running) break    // stop() 已被调用
                Thread.sleep(backoff * 1000L)
                backoff = minOf(backoff * 2, 10)
            }
        }.start()
    }

    /**
     * 单次"建连 + 收发"过程；返回是否应该重连。
     *
     * 作用：连上 → 发 hello → 等 hello_ok/reject → 起心跳 → 循环读报文分发。
     * 入参：无（用构造时传入的 host/port 等）。
     * 返回 (Boolean)：true=正常断开（网络问题），可以重连；false=配对被拒，停止。
     * 异常：内部全部 catch，不会抛给调用方；finally 保证清理资源、通知断开。
     * 依赖：NetFrame、send()、startHeartbeat()、dispatch()。
     * 副作用：建立/关闭 TCP 连接、回调 onConnChange。
     */
    private fun connectAndServe(): Boolean {
        val s = Socket()
        try {
            // connect 必须放在 try 内：连不上（ConnectException）也要走"可重连"分支，
            // 否则异常会一路抛到重连线程的 run()，线程崩溃后就不再重连了。
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            sock = s
            val o = s.getOutputStream()
            val input = s.getInputStream()
            out = o  // 连接就绪，开放写（此后 send 才真的发得出）

            // 1) 连上后的第一条：hello 配对
            send(json("hello",
                "device_id" to deviceId,
                "device_name" to deviceName,
                "pair_code" to pairCode,
                "app_ver" to APP_VER))

            // 2) 阻塞等电脑回 hello_ok / hello_reject
            val first = JSONObject(NetFrame.read(input))
            when (first.optString("type")) {
                "hello_ok" -> { /* 配对通过，继续 */ }
                "hello_reject" -> return false  // 配对失败：不再重连（协议要求，见 README 4.2）
                else -> return false            // 未知响应：视为失败，不重连
            }
            onConnChange(true)  // 配对通过，通知 UI「已连接」

            // 3) 起心跳线程
            startHeartbeat()

            // 4) 收发循环：阻塞读，收到就按 type 分发
            while (running) {
                val msg = JSONObject(NetFrame.read(input))
                dispatch(msg)
            }
            return true
        } catch (e: Exception) {
            // 网络断开 / 读异常 / stop() 关闭 socket：一律按"可重连"处理，
            // 若是 stop() 导致的，外层循环会因 running=false 退出，不会真的重连。
            return true
        } finally {
            out = null          // 先关写：让心跳线程下一次循环发现 out 为 null 而退出
            sock = null
            onConnChange(false) // 通知 UI「已断开」（覆盖所有退出路径）
            runCatching { s.close() }
        }
    }

    /**
     * 起心跳线程：每 3 秒发一次 ping（探活）。
     *
     * 作用：电脑端靠心跳判断手机是否还活着；同时这也是手机"我在线"的信号。
     * 入参：无。
     * 返回：无。
     * 异常：无（写失败由 send() 吞掉）。
     * 依赖：send()；用 out 是否为 null 判断连接是否还在。
     * 副作用：起一个后台线程，周期性发 ping。
     */
    private fun startHeartbeat() {
        Thread {
            while (running && out != null) {
                send(json("ping", "ts" to System.currentTimeMillis()))
                try {
                    Thread.sleep(HEARTBEAT_S * 1000L)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.start()
    }

    /**
     * 按 type 分发收到的报文。
     *
     * 作用：decision / pause_cmd 交给外部回调；ping 回 pong；error 和未知类型忽略。
     * 入参：msg (JSONObject)：已解析的一条消息。
     * 返回：无。
     * 异常：无（回调若抛异常会中断收发循环——由上层保证回调不抛）。
     * 依赖：send() 与构造传入的回调。
     * 副作用：可能触发回调、可能回 pong。
     */
    private fun dispatch(msg: JSONObject) {
        when (msg.optString("type")) {
            "decision" -> onDecision(msg)
            "pause_cmd" -> onPauseCmd(msg)
            "ping" -> send(json("pong", "ts" to msg.optLong("ts")))  // ts 原样回传，供电脑估往返时间
            "error" -> { /* 收到 error 不重连不重试，首版只记日志（暂忽略） */ }
            else -> { /* 未知类型忽略 */ }
        }
    }

    /**
     * 主动上报手机播放状态（给 PlaybackService 的轮询线程用）。
     *
     * 作用：把"手机现在在播什么"发给电脑，供其做调度决策。
     * 入参：
     *   seq (Int)：自增序号，从 1 起，用于发现丢包乱序。
     *   playing (Boolean)：是否有正在播放的合规 App。
     *   pkg (String)：正在播放的包名；playing=false 时传空串 ""。
     *   appName (String)：App 显示名，仅日志/界面用。
     *   stateCode (Int)：Android PlaybackState 常量（3=PLAYING 等）。
     * 返回：无。
     * 异常：无（未连接时 send() 静默失败，丢弃这条上报）。
     * 依赖：send()。
     * 副作用：发网络报文。
     * 注意：has_control 首版写死 true——只有 Shizuku 授权通过后才会走到上报，
     *       此时必然能下发暂停，故恒为 true。
     */
    fun sendPhoneState(seq: Int, playing: Boolean, pkg: String, appName: String, stateCode: Int) {
        send(json("phone_state",
            "seq" to seq,
            "playing" to playing,
            "package" to pkg,
            "app_name" to appName,
            "state_code" to stateCode,
            "has_control" to true))
    }

    /**
     * 回暂停执行结果（收到一条 pause_cmd 后回一条）。
     *
     * 作用：把"暂停指令是否真的生效"回给电脑，电脑据此记日志。
     * 入参：
     *   cmdId (Int)：原样回传 pause_cmd 里的值，用于配对。
     *   ok (Boolean)：执行并回读后，该 App 是否确实已不在播放。
     *   stateCode (Int)：回读到的 PlaybackState 常量。
     *   err (String)：失败原因；成功时传空串。
     * 返回：无。
     * 异常：无。
     * 依赖：send()。
     * 副作用：发网络报文。
     */
    fun sendPauseAck(cmdId: Int, ok: Boolean, stateCode: Int, err: String) {
        send(json("pause_ack",
            "cmd_id" to cmdId,
            "ok" to ok,
            "state_code" to stateCode,
            "err" to err))
    }

    /**
     * 停止客户端：关闭连接并让所有线程退出。
     *
     * 作用：置 running=false，再 close socket 打断阻塞中的 read。
     * 入参：无。
     * 返回：无。
     * 异常：无（close 的异常用 runCatching 吞掉）。
     * 依赖：sock 字段。
     * 副作用：关闭 TCP 连接；心跳/连接线程随后自行退出。
     */
    fun stop() {
        running = false
        runCatching { sock?.close() }  // close 会让阻塞的 read 抛异常，促使收发循环退出
    }

    /**
     * 加锁发送一帧（所有写的唯一出口）。
     *
     * 作用：串行化所有写操作，避免两个线程同时写把帧交错损坏。
     * 入参：json (String)：已拼好的完整消息字符串。
     * 返回 (Boolean)：true=发送成功；false=未连接或写失败（调用方可忽略）。
     * 异常：无（写异常被吞掉，返回 false）。
     * 依赖：NetFrame.send()。
     * 副作用：写网络流。
     */
    private fun send(json: String): Boolean = synchronized(writeLock) {
        val o = out ?: return@synchronized false  // 未连接：静默丢弃
        try {
            NetFrame.send(o, json)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 拼一条带公共字段（type / v / ts）的 JSON 字符串。
     *
     * 作用：所有消息都必须带 type / v / ts，这里统一补上，调用方只填特有字段。
     * 入参：
     *   type (String)：消息类型，如 "hello"、"phone_state"。
     *   fields (vararg Pair<String, Any>)：该类型特有的字段。
     * 返回 (String)：完整 JSON 字符串。
     * 异常：无。
     * 依赖：org.json.JSONObject。
     * 副作用：无（只拼字符串）。
     */
    private fun json(type: String, vararg fields: Pair<String, Any>): String {
        val o = JSONObject()
        o.put("type", type)
        o.put("v", PROTO_VER)
        o.put("ts", System.currentTimeMillis())
        for ((k, v) in fields) o.put(k, v)
        return o.toString()
    }
}
