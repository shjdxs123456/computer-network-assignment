package com.example.btswitch

/**
 * MediaStateReader —— 经 Shizuku 读"当前活跃的媒体会话是谁、什么状态"。
 *
 * 职责：跑 `dumpsys media_session` 拿到系统级媒体会话快照，解析出
 *       "当前活跃会话（active=true）的包名 + 播放状态码"。它**不暂停、不联网**，
 *       只回答"现在谁在播 / 播没播"这一个问题，供 PlaybackService 轮询上报。
 *
 * 为什么用 dumpsys 而不是 list-sessions：
 *   `cmd media_session list-sessions` 只给包名、没有状态（实测结论见 process.md）；
 *   要判断"是不是正在播"必须看 `dumpsys media_session` 里的 `state=3`(PLAYING)。
 *
 * 关键设计：返回"活跃会话"而非"正在播放的会话"
 *   参考实现只返回 state==3 的会话，那 PlaybackService 就分不清"没会话"
 *   和"有会话但暂停了"，上报的 state_code 永远是 3 或 0，丢失 PAUSED/STOPPED。
 *   所以这里返回 active=true 的第一个会话，state 原样带上，交给上层判断。
 *
 * 状态码对照（协议 M4 的 state_code）：
 *   0=NONE、1=STOPPED、2=PAUSED、3=PLAYING、6=BUFFERING、7=ERROR。只有 3 算"正在出声"。
 *
 * 注意：dumpsys 输出格式随 Android 版本有差异，本文件的正则是启发式的。
 *   真机第一次联调务必先调 readRawForDebug() 把原始输出贴出来核对（见 IMPLEMENTATION.md 第 3 节）。
 */
data class ActiveSession(
    val pkg: String,   // 活跃会话的包名，如 com.netease.cloudmusic
    val state: Int,    // PlaybackState 状态码（3=PLAYING）
)

object MediaStateReader {

    // 每个媒体会话块以 "ownerPid=" 字段行开头（华为 Pura 70 / HarmonyOS 4.2 实测）。
    // 注意：参考实现按 "SessionRecord{" 切块是旧版 AOSP 格式，本机真实输出没有这种标记，
    // 会话块实际长这样：
    //     MediaSession com.netease.cloudmusic/MediaSession (userId=0)
    //       ownerPid=23892, ownerUid=11207, userId=0
    //       package=com.netease.cloudmusic
    //       active=true
    //       state=PlaybackState {state=3, ...}
    // 所以改用 ownerPid= 作为块起点（每个会话块都有、且是块内第一个字段）。
    // MULTILINE 让 ^ 匹配每行行首。
    private val blockStart = Regex("""^\s*ownerPid=""", RegexOption.MULTILINE)

    // 包名：package=com.netease.cloudmusic
    private val pkgRe = Regex("""package=([A-Za-z0-9_.]+)""")

    // 播放状态，两种写法都兼容（不同 Android 版本有差异）：
    //   完整形式：state=PlaybackState {state=3, ...}
    //   孤立形式：state=3
    private val stateRe = Regex("""state=PlaybackState \{state=(\d+)""")
    private val stateReLoose = Regex("""\bstate=(\d+)""")

    // 活跃标记：active=true 表示该会话拿到媒体焦点（正在出声的那个）
    private val activeRe = Regex("""active=(true|false)""")

    /**
     * 读当前活跃会话；没有活跃会话时返回 null。
     *
     * 作用：跑 dumpsys 并解析，回答"现在谁在播"。
     * 入参：无。
     * 返回 (ActiveSession?)：活跃会话的包名+状态；无活跃会话（手机没在出声）返回 null。
     * 异常：可能抛 IllegalStateException（Shizuku 未运行/未授权，来自 ShizukuShell.exec）。
     * 依赖：ShizukuShell.exec、parse()。
     * 副作用：每次调用执行一次 shell 命令（较重，轮询线程控制调用频率）。
     */
    fun readNowPlaying(): ActiveSession? {
        val raw = ShizukuShell.exec("dumpsys media_session")
        return parse(raw)
    }

    /**
     * 返回 dumpsys media_session 的原始输出，仅供真机联调核对格式用。
     *
     * 作用：正则写错时，靠它看真实长什么样再改（IMPLEMENTATION.md 第 3 节要求）。
     * 入参：无。
     * 返回 (String)：原始输出全文（可能很长，别在轮询循环里调）。
     * 异常：同 readNowPlaying。
     * 依赖：ShizukuShell.exec。
     * 副作用：执行一次 shell 命令。
     */
    fun readRawForDebug(): String = ShizukuShell.exec("dumpsys media_session")

    /**
     * 把 dumpsys 输出按"会话块"切开，逐块提取 package / state / active，
     * 返回第一个活跃会话；没有就返回 null。
     *
     * 入参：raw (String)：dumpsys media_session 的原始输出。
     * 返回 (ActiveSession?)：活跃会话；无则 null。
     * 异常：无（解析失败一律返回 null，不抛）。
     * 依赖：本类的几个正则。
     * 副作用：无（纯函数）。
     */
    private fun parse(raw: String): ActiveSession? {
        // 1) 找每个会话块的起点，切成若干块
        val starts = blockStart.findAll(raw).map { it.range.first }.toList()
        if (starts.isEmpty()) return null

        val blocks = starts.mapIndexed { i, start ->
            val end = if (i + 1 < starts.size) starts[i + 1] else raw.length
            raw.substring(start, end)
        }

        // 2) 逐块解析，返回第一个活跃会话（active=true）
        for (b in blocks) {
            val pkg = pkgRe.find(b)?.groupValues?.get(1) ?: continue
            val state = (stateRe.find(b) ?: stateReLoose.find(b))
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val active = activeRe.find(b)?.groupValues?.get(1) == "true"
            if (active) return ActiveSession(pkg, state)
        }
        return null
    }
}
