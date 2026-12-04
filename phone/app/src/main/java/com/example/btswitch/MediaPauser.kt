package com.example.btswitch

/**
 * MediaPauser —— 派发"暂停"并回读确认，返回 pause_ack 需要的三要素。
 *
 * 职责：把暂停请求派发给系统当前媒体会话，然后重新读一次状态，确认手机
 *       真的"不再出声"了，把结果（ok / state_code / err）交给上层回 pause_ack。
 *       它**不联网**，只做"派发 + 回读"，网络上报由 PlaybackService 负责。
 *
 * 为什么要"回读"而不是派发了就完事：
 *   dispatch pause 是"请求"不是"保证"，个别 App 会忽略或自动续播。
 *   必须再读一次 PlaybackState 确认真的停了，ok=false 要如实上报（协议 M7）。
 *
 * 为什么 pause() 不需要包名参数（与 IMPLEMENTATION.md 参考骨架不同）：
 *   `cmd media_session dispatch pause` 等价"按一下耳机暂停键"，由系统把暂停
 *   路由给**当前活跃会话**，命令本身不指定包名。协议 M6 里的 package 字段是
 *   电脑端记日志用的，手机端执行时用不到。
 *
 * 判据修正（重要，与参考骨架不同）：
 *   参考骨架把"回读到的包名 != 目标包名"也算成功，这是错的——用户可能在暂停
 *   后立刻切到另一个 App 继续播（state=3），此时手机其实还在出声，却会误报
 *   ok=true。正确判据是"回读后手机是否还有 App 在播"（state==3），与具体包名无关。
 */
object MediaPauser {

    /** 暂停派发后等多久再回读，给系统一点时间真正停下。 */
    private const val PAUSE_WAIT_MS = 400L

    /**
     * 暂停手机当前的播放，返回 (ok, state_code, err) 三要素。
     *
     * 流程：dispatch pause → 等 400ms → 回读；还在播则换 keyevent 127 兜底
     *       → 再等 400ms → 再回读。
     *
     * 入参：无。
     * 返回 (Triple<Boolean, Int, String>)：
     *   ok        —— true=手机已不再出声；false=仍有个 App 在播（停不掉）。
     *   state_code—— 最后一次回读到的 PlaybackState 常量（3=PLAYING、2=PAUSED 等）。
     *   err       —— 失败原因，成功为空串；失败固定 "STILL_PLAYING"（协议 M7 约定）。
     * 异常：可能抛 IllegalStateException（Shizuku 未运行/未授权，来自 ShizukuShell.exec）。
     * 依赖：ShizukuShell.exec、MediaStateReader.readNowPlaying。
     * 副作用：真的把当前媒体会话暂停（改变手机播放状态）。
     */
    fun pause(): Triple<Boolean, Int, String> {
        // 1) 官方派发暂停：等价按耳机暂停键，系统路由给当前活跃会话
        ShizukuShell.exec("cmd media_session dispatch pause")
        Thread.sleep(PAUSE_WAIT_MS)

        var now = MediaStateReader.readNowPlaying()
        if (!isStillPlaying(now)) {
            return Triple(true, now?.state ?: 0, "")
        }

        // 2) 派发无效（个别 App 忽略 dispatch），换媒体键兜底：KEYCODE_MEDIA_PAUSE 只暂停不切播
        ShizukuShell.exec("input keyevent 127")
        Thread.sleep(PAUSE_WAIT_MS)

        now = MediaStateReader.readNowPlaying()
        return if (!isStillPlaying(now)) {
            Triple(true, now?.state ?: 0, "")
        } else {
            Triple(false, 3, "STILL_PLAYING")
        }
    }

    /**
     * 判断"手机现在是否还有 App 在播"。
     *
     * 入参：s (ActiveSession?)：回读到的活跃会话；null 表示没有活跃会话。
     * 返回 (Boolean)：true=还在播；false=没在播（含"无活跃会话"）。
     * 异常：无。
     * 依赖：无。
     * 副作用：无（纯判断）。
     * 注意：只有 state==3(PLAYING) 算"在出声"（协议 M4 定义），BUFFERING(6) 不算。
     */
    private fun isStillPlaying(s: ActiveSession?): Boolean = s?.state == 3
}
