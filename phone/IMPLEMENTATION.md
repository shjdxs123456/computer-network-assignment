# 手机端实现参考（代码级）

> 本文是 [README.md](./README.md) 的**代码补充**：README 讲"要做什么、报文长什么样"，本文讲"Kotlin 具体怎么写"。
> 报文字段、超时、重连退避等**数值一律以 [README.md](./README.md) 和 [../computer/net/protocol.md](../computer/net/protocol.md) 为准**，本文不重复定义。
> **未在真机编译验证**：以下为参考骨架，`dumpsys media_session` 的输出格式随 Android 版本有差异，解析部分务必先打印原始输出核对（见第 3 节）。

---

## 0. 文件与职责一览

| 文件 | 职责 |
| --- | --- |
| `build.gradle.kts`、`AndroidManifest.xml` | 引入 Shizuku SDK、声明权限与前台服务 |
| `ShizukuShell.kt` | 绑定 Shizuku、申请授权、执行 shell 命令并读输出 |
| `MediaStateReader.kt` | 跑 `dumpsys media_session`，解析出"谁在播、状态码" |
| `MediaPauser.kt` | 派发暂停、回读确认是否真停了 |
| `NetFrame.kt` | 4 字节长度前缀 + UTF-8 JSON 的收 / 发 |
| `NetClient.kt` | TCP 建连、`hello`、心跳、重连、按 `type` 分发收到的报文 |
| `Discovery.kt` | UDP 广播找电脑（可选，手填 IP 可跳过） |
| `PlaybackService.kt` | 前台服务：跑 1 秒轮询循环 + 持有 `NetClient` |

依赖方向只有一条：`PlaybackService` → `NetClient` / `MediaStateReader` / `MediaPauser` → `ShizukuShell`。底层不反向依赖上层。

---

## 1. 工程配置

### 1.1 依赖（`app/build.gradle.kts`）

```kotlin
dependencies {
    // Shizuku API + provider，版本号到官方仓库查最新：
    // https://github.com/RikkaApps/Shizuku-API
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
```

### 1.2 `AndroidManifest.xml` 关键项

```xml
<!-- 网络 -->
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<!-- 前台服务（Android 14 必须声明类型，否则崩溃） -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<application ...>
    <!-- Shizuku 必须声明这个 provider，否则 pingBinder 永远 false -->
    <provider
        android:name="rikka.shizuku.ShizukuProvider"
        android:authorities="${applicationId}.shizuku"
        android:multiprocess="false"
        android:enabled="true"
        android:exported="true"
        android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />

    <service
        android:name=".PlaybackService"
        android:exported="false"
        android:foregroundServiceType="mediaPlayback" />
</application>
```

---

## 2. `ShizukuShell.kt` —— 拿 shell 权限、跑命令

**职责**：把"Shizuku 是否能用 / 申请授权 / 执行一条 shell 命令拿回字符串"这三件事包成静态方法，上层不关心 Shizuku 细节。

```kotlin
object ShizukuShell {
    private const val REQ_CODE = 1001

    /** Shizuku 服务在不在（App 被杀、手机重启后都会变 false）。 */
    fun isReady(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** 是否已经拿到授权（shell 权限）。 */
    fun hasPermission(): Boolean =
        isReady() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    /** 弹授权框；结果在 Activity 的 onRequestPermissionsResult 里回调。 */
    fun requestPermission(activity: Activity) = Shizuku.requestPermission(REQ_CODE)

    /**
     * 执行一条 shell 命令，返回 stdout 全文。
     * 注意：Shizuku.newProcess 的调用必须已拿到权限，且在子线程执行（会阻塞）。
     */
    fun exec(command: String): String {
        val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
        val out = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        return out
    }
}
```

> `Shizuku.newProcess` 返回的是标准 `Process`，读 `inputStream` 就是 shell 的 stdout。命令里别拼用户输入，避免注入。

---

## 3. `MediaStateReader.kt` —— 读"现在谁在播"

**职责**：跑 `dumpsys media_session`，从输出里找出**当前正在播放**的包名和状态码。包名用于上报，状态码用于判断。

### 3.1 调什么命令

```kotlin
// 直接拿完整 dumpsys（格式稳定但很长）；如担心太大可在命令里加过滤：
//   dumpsys media_session | grep -E "package=|state=PlaybackState|active="
val raw = ShizukuShell.exec("dumpsys media_session")
```

### 3.2 怎么解析（**先打印原始输出再定正则**）

不同 Android 版本块格式略有差别，**第一次务必把 `raw` 打日志贴出来**，确认下面两个字段的确切写法：

- 包名：`package=com.netease.cloudmusic`
- 播放状态：`state=PlaybackState {state=3, ...}`，其中 `3 = PLAYING`
- 活跃标记：`active=true`（表示这是当前拿到媒体焦点的会话）

下面是一份**基于实测输出**的启发式解析：按"会话块"切分，块内同时出现 `package=` 和 `state=PlaybackState {state=N`，取 `active=true` 且 `state==3` 的那块。

```kotlin
data class NowPlaying(val pkg: String, val state: Int, val active: Boolean)

object MediaStateReader {

    fun readNowPlaying(): NowPlaying? {
        val raw = ShizukuShell.exec("dumpsys media_session")
        return parse(raw)
    }

    /**
     * 把 dumpsys 输出按会话块切开，逐块提取 package / state / active。
     * 返回"活跃且 state==3(PLAYING)"的第一个；没有就返回 null。
     * 若块格式对不上，重点调这里（见 3.2 说明）。
     */
    private fun parse(raw: String): NowPlaying? {
        // 每个媒体会话通常以形如 "  0: SessionRecord{...}" 或
        // "MediaSessionRecord{...}" 的一行开头。用行首缩进+Record 兜住两种写法。
        val blockStart = Regex("""^\s*\d*:?\s*\w*Record\{""", RegexOption.MULTILINE)
        val pkgRe     = Regex("""package=([A-Za-z0-9_.]+)""")
        val stateRe   = Regex("""state=PlaybackState \{state=(\d+)""")
        val activeRe  = Regex("""active=(true|false)""")

        val starts = blockStart.findAll(raw).map { it.range.first }.toList()
        if (starts.isEmpty()) return null

        val blocks = starts.mapIndexed { i, start ->
            val end = if (i + 1 < starts.size) starts[i + 1] else raw.length
            raw.substring(start, end)
        }

        for (b in blocks) {
            val pkg = pkgRe.find(b)?.groupValues?.get(1) ?: continue
            val state = stateRe.find(b)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val active = activeRe.find(b)?.groupValues?.get(1) == "true"
            if (active && state == 3) return NowPlaying(pkg, state, true)
        }
        return null
    }
}
```

> 若某台机器上 `SessionRecord` 不在块首行（字段跨行乱序），退而求其次：对**整段**找 `state=PlaybackState {state=3` 出现的位置，再往上找最近的 `package=`。逻辑不变，只是分块方式不同。

**状态码对照**（协议 M4 的 `state_code`）：`0` NONE、`1` STOPPED、`2` PAUSED、`3` PLAYING、`6` BUFFERING、`7` ERROR。只有 `3` 算"正在出声"。

---

## 4. `MediaPauser.kt` —— 派发暂停并回读

**职责**：把"暂停"派发给系统当前媒体会话，然后重新读一次状态，确认真的停了，结果交给上层回 `pause_ack`。

```kotlin
object MediaPauser {

    /**
     * 暂停当前播放的 App，返回 pause_ack 需要的三要素。
     * 用 `cmd media_session dispatch pause`（官方派发，等价按耳机暂停键）；
     * 个别机器派发无效时，退化为 `input keyevent 127`（KEYCODE_MEDIA_PAUSE，只暂停不切播）。
     */
    fun pause(pkg: String): Triple<Boolean, Int, String> {
        ShizukuShell.exec("cmd media_session dispatch pause")
        Thread.sleep(400) // 给系统一点时间真正停下

        val now = MediaStateReader.readNowPlaying()
        return when {
            now == null || now.pkg != pkg -> Triple(true, 2, "")      // 已不在播（或换了别的），视为成功
            now.state != 3                -> Triple(true, now.state, "") // 停了
            else                          -> {                          // 还在播，换 keyevent 再试一次
                ShizukuShell.exec("input keyevent 127")
                Thread.sleep(400)
                val again = MediaStateReader.readNowPlaying()
                if (again == null || again.state != 3) Triple(true, 2, "")
                else Triple(false, 3, "STILL_PLAYING")
            }
        }
    }
}
```

> **为什么必须回读**：`pause` 是"请求"不是"保证"，个别 App 会忽略或自动续播。`ok=false` 要如实上报，电脑端会记日志，不能假装成功。

---

## 5. `NetFrame.kt` —— 帧的收发

**职责**：只管"把 Map 发出去 / 从流里读一个 Map"，长度前缀和 UTF-8 都在这里，别的地方不碰字节。

```kotlin
object NetFrame {
    private const val MAX = 65535

    /** 发送：先写 4 字节大端长度 N，再写 UTF-8 正文 N 字节。 */
    fun send(out: OutputStream, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        require(body.size <= MAX) { "frame too large" }
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(body.size).array()
        out.write(len)
        out.write(body)
        out.flush()
    }

    /** 接收：先在流上读满 4 字节拿长度，再读满 N 字节正文。 */
    fun read(input: InputStream): String {
        val lenBuf = readFully(input, 4)
        val n = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int
        require(n in 0..MAX) { "bad frame length $n" }
        return String(readFully(input, n), Charsets.UTF_8)
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException("peer closed")
            off += r
        }
        return buf
    }
}
```

> `readFully` 是关键：TCP 一次 `read` 不保证读满，必须循环到正好 N 字节，否则粘包/拆包就出错。

JSON 用任意库都行（`org.json` 就够，`JSONObject` / `JSONObject.getString/int/getBoolean`）。

---

## 6. `NetClient.kt` —— 连接、心跳、重连、分发

**职责**：持有 TCP 连接，负责握手、定时发 `phone_state`/心跳、把收到的报文按 `type` 路由给回调。它**不解析播放状态**，状态由外部传进来。

```kotlin
class NetClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val deviceId: String,
    private val deviceName: String,
    private val onDecision: (JSONObject) -> Unit,   // 收到 decision 时回调给 UI
    private val onPauseCmd: (JSONObject) -> Unit,   // 收到 pause_cmd 时回调去执行暂停
    private val onConnChange: (Boolean) -> Unit,    // 连接状态变化，给 UI / 通知用
) {
    @Volatile private var running = false
    private var sock: Socket? = null

    /** 连接主循环：连上→hello→收发；断开按退避重连（1/2/4/8/10 秒，见 README 5.3）。 */
    fun start() {
        running = true
        Thread {
            var backoff = 1
            while (running) {
                try {
                    connectAndServe()          // 正常返回或抛异常都走重连
                    backoff = 1
                } catch (_: Exception) {
                    onConnChange(false)
                }
                if (!running) break
                Thread.sleep(backoff * 1000L)
                backoff = minOf(backoff * 2, 10)
            }
        }.start()
    }

    private fun connectAndServe() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000) // TCP connect 超时 5 秒
        sock = s
        val out = s.getOutputStream()

        // 1) hello —— 连上后的第一条
        NetFrame.send(out, json("hello",
            "device_id" to deviceId,
            "device_name" to deviceName,
            "pair_code" to pairCode,
            "app_ver" to BuildConfig.VERSION_NAME))

        // 2) 等 hello_ok / hello_reject
        val first = JSONObject(NetFrame.read(s.getInputStream()))
        when (first.optString("type")) {
            "hello_ok" -> onConnChange(true)
            "hello_reject" -> { onConnChange(false); s.close(); return } // 配对失败不再重试
            else -> { s.close(); return }
        }

        // 3) 正常收发循环（读阻塞在这，心跳由单独线程发）
        startHeartbeat(out)
        val input = s.getInputStream()
        while (running) {
            val msg = JSONObject(NetFrame.read(input))
            dispatch(msg, out)
        }
    }

    /** 按 type 分发收到的报文；未知类型忽略。 */
    private fun dispatch(msg: JSONObject, out: OutputStream) {
        when (msg.optString("type")) {
            "decision"  -> onDecision(msg)
            "pause_cmd" -> onPauseCmd(msg)
            "ping"      -> NetFrame.send(out, json("pong", "ts" to msg.optLong("ts")))
            "error"     -> Unit // 收到 error 不重连（见 README 4.6）
        }
    }

    private fun startHeartbeat(out: OutputStream) = Thread {
        while (running) {
            NetFrame.send(out, json("ping", "ts" to System.currentTimeMillis()))
            Thread.sleep(3000)
        }
    }.start()

    /** 给外部（轮询线程）主动上报 phone_state 用。 */
    fun sendPhoneState(out: OutputStream, seq: Int, playing: Boolean, pkg: String, name: String, stateCode: Int) {
        NetFrame.send(out, json("phone_state",
            "seq" to seq, "playing" to playing, "package" to pkg,
            "app_name" to name, "state_code" to stateCode, "has_control" to true))
    }

    /** 回 pause_ack。 */
    fun sendPauseAck(cmdId: Int, ok: Boolean, stateCode: Int, err: String) {
        NetFrame.send(sock!!.getOutputStream(), json("pause_ack",
            "cmd_id" to cmdId, "ok" to ok, "state_code" to stateCode, "err" to err))
    }

    fun stop() { running = false; runCatching { sock?.close() } }

    /** 拼一条带公共字段(type/v/ts)的 JSON。 */
    private fun json(type: String, vararg fields: Pair<String, Any>): String {
        val o = JSONObject()
        o.put("type", type); o.put("v", 1); o.put("ts", System.currentTimeMillis())
        fields.forEach { o.put(it.first, it.second) }
        return o.toString()
    }
}
```

> 上面的 `sendPhoneState` / `sendPauseAck` 共用 `out` 时要注意并发：实际实现建议把"写"串行化（一把锁或单写线程），否则两个线程同时 `send` 会交错写坏帧。简单做法是加 `synchronized(out) { ... }`。

---

## 7. `PlaybackService.kt` —— 把上面拼起来

**职责**：前台服务里跑一个 1 秒循环：读状态 → 判断是否真的在播（连续 2 次 PLAYING）→ 状态有变或兜底就发 `phone_state`；同时持有 `NetClient`，收到 `pause_cmd` 就调 `MediaPauser` 回 ack。

关键规则（数值见 README 3.2 / 第 6 节，这里只给骨架）：

```kotlin
private fun loop() = Thread {
    var seq = 0
    var lastPkg: String? = null
    var playingStreak = 0
    var lastSendAt = 0L
    var lastStateCode = -1

    while (running) {
        val now = MediaStateReader.readNowPlaying()

        // 连续 2 次 state==3 才认定"真在播"，避免提示音误触发
        playingStreak = if (now?.state == 3) playingStreak + 1 else 0
        val playing = playingStreak >= 2
        val pkg = if (playing) now!!.pkg else ""
        val stateCode = now?.state ?: 0

        val changed = pkg != lastPkg || stateCode != lastStateCode
        val dueFallback = System.currentTimeMillis() - lastSendAt >= 1000
        val rateOk = System.currentTimeMillis() - lastSendAt >= 200 // 200ms 限速

        if (rateOk && (changed || dueFallback)) {
            net.sendPhoneState(out, ++seq, playing, pkg, appNameOf(pkg), stateCode)
            lastPkg = pkg; lastStateCode = stateCode; lastSendAt = System.currentTimeMillis()
        }
        Thread.sleep(1000)
    }
}.start()
```

收到 `pause_cmd` 时：

```kotlin
// onPauseCmd 回调里（子线程执行，别放主线程）
val cmdId = msg.getInt("cmd_id")
val pkg = msg.getString("package")
val (ok, stateCode, err) = MediaPauser.pause(pkg)
net.sendPauseAck(cmdId, ok, stateCode, err)
```

---

## 8. `Discovery.kt` —— UDP 广播找电脑（可选）

手填 IP 能用就**先跳过这节**。要做自动发现时：

```kotlin
object Discovery {
    private const val DISCOVERY_PORT = 8766

    /** 广播 discover，连发 3 次（间隔 200ms），收到 discover_ok 即返回电脑 IP。 */
    fun findPc(fromIp: String, timeoutMs: Long = 2000): String? {
        Socket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 500
            val target = InetAddress.getByName("255.255.255.255")
            val ask = JSONObject()
                .put("type", "discover").put("v", 1).put("from_ip", fromIp)
                .toString().toByteArray(Charsets.UTF_8)

            val reply = ByteArray(2048)
            var deadline = System.currentTimeMillis() + timeoutMs
            repeat(3) { sock.send(DatagramPacket(ask, ask.size, target, DISCOVERY_PORT)); Thread.sleep(200) }
            while (System.currentTimeMillis() < deadline) {
                try {
                    val p = DatagramPacket(reply, reply.size)
                    sock.receive(p)
                    val o = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                    if (o.optString("type") == "discover_ok") return o.optString("ip")
                } catch (_: SocketTimeoutException) { /* 继续等，直到总超时 */ }
            }
        }
        return null
    }
}
```

> UDP 报文**不带长度前缀**（数据报自带边界），与 TCP 帧不同，别混。

---

## 9. 最容易出错的 5 个点

1. **`dumpsys` 解析**：不同 ROM 输出格式不同，先把原始输出打印出来再定正则，别照抄本文硬编码。
2. **并发写 socket**：轮询线程和心跳线程都往同一个 `OutputStream` 写，必须加锁串行化，否则帧会交错损坏。
3. **`readFully`**：必须循环读满长度声明的字节数，单次 `read` 不够。
4. **Shizuku 状态**：手机重启后华为要重新 USB 激活，`pingBinder()` 会 false，App 要提示用户，不要静默失败。
5. **主线程禁止跑 shell / 网络**：所有 `ShizukuShell.exec`、`NetFrame.read` 放子线程或前台服务的线程里，否则 ANR。
