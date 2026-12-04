package com.example.btswitch

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * ShizukuShell —— 手机端所有 shell 权限操作的统一入口（object = 单例）。
 *
 * 职责：把「Shizuku 是否可用 / 是否已授权 / 申请授权 / 执行 shell 命令」四件事包成方法，
 * 上层（读播放状态、发暂停）只跟这里打交道，不用关心 Shizuku 内部细节。
 *
 * 为什么需要它：Android 13+ 封死了普通 App 直接暂停第三方播放器（需要系统级权限），
 * 我们的方案（D18）是借 Shizuku 拿到 shell（uid 2000）权限，再用系统命令绕开限制。
 * 这个文件就是"借权限"和"跑命令"的封装层。
 *
 * 依赖：手机上必须先装好 Shizuku App 并已启动，否则 isReady() 永远返回 false。
 * 副作用：exec() 会真实执行 shell 命令（读系统状态 / 暂停播放器），属于有副作用的外部调用。
 */
object ShizukuShell {

    /** 授权请求码：自定义整数，回调时用来识别"这是哪次授权请求"。 */
    const val REQUEST_CODE = 1001  // public：MainActivity 的授权回调要按这个码匹配

    /**
     * 判断 Shizuku 服务是否在运行。
     *
     * 作用：探测 Shizuku 的 Binder（进程间通信通道）是否还活着。手机重启、Shizuku 被杀后都会变 false。
     * 入参：无。
     * 返回：true=Shizuku 在运行，false=不在（此时所有 shell 操作都做不了）。
     * 异常：pingBinder 可能抛异常，用 runCatching 兜底，任何异常一律当成"不可用"返回 false。
     * 依赖：Shizuku.pingBinder()。
     * 副作用：无（只探测，不改变任何状态）。
     */
    fun isReady(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /**
     * 判断是否已经拿到 shell 授权。
     *
     * 作用：先确认服务在运行，再确认本 App 已被用户授权。两者缺一都算"没权限"。
     * 入参：无。
     * 返回：true=可以放心跑 shell 命令，false=还不能跑（要么没启动 Shizuku，要么没授权）。
     * 异常：无——isReady() 为 false 时短路，不会去调用需要 binder 就绪的 checkSelfPermission()。
     * 依赖：isReady() + Shizuku.checkSelfPermission()。
     * 副作用：无。
     */
    fun hasPermission(): Boolean =
        isReady() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    /**
     * 申请授权（弹系统授权框）。
     *
     * 作用：用户还没授权时，弹一个 Shizuku 授权对话框让用户点"允许"。
     * 入参：无（复用固定的 REQUEST_CODE）。
     * 返回：无。
     * 异常：无——isReady() 为 false 时不发起请求，避免 binder 未就绪时抛 IllegalStateException。
     * 依赖：isReady() + hasPermission() + Shizuku.requestPermission()。
     * 副作用：弹出授权框；用户的选择通过 Shizuku.OnRequestPermissionResultListener 异步回调。
     *         注意：listener 的注册/注销放在 MainActivity（2.5 那轮），本文件不处理回调。
     */
    fun requestPermission() {
        if (isReady() && !hasPermission()) {
            Shizuku.requestPermission(REQUEST_CODE)
        }
    }

    /**
     * 执行一条 shell 命令，返回命令输出的全文（stdout）。
     *
     * 作用：整个手机端的地基——读播放状态（dumpsys media_session）、发暂停
     *       （cmd media_session dispatch pause）最终都靠它。
     * 入参：command，要执行的完整 shell 命令字符串，例如 "dumpsys media_session"。
     * 返回：命令的 stdout 全文；命令没有输出时是空字符串 ""。
     * 异常：Shizuku 服务未运行、或未授权时抛 IllegalStateException（用 check 提前拦截，报错信息更清楚）。
     *       调用方必须在子线程调用本方法——shell 命令会阻塞直到结束，放主线程会 ANR。
     * 依赖：isReady() + Shizuku.checkSelfPermission() + Shizuku.newProcess()。
     * 副作用：真实执行 shell 命令，可能读取系统状态、改变播放状态，属于外部副作用。
     *
     * 局限：当前只读 stdout、不读 stderr（错误输出）。对我们用到的 dumpsys / media_session
     *       命令 stderr 几乎为空，暂不处理；若后续命令报错难排查，再补 stderr 读取。
     */
    fun exec(command: String): String {
        // binder 未就绪时 newProcess 会抛 IllegalStateException，这里提前拦截并给出中文原因
        check(isReady()) { "Shizuku 服务未运行，无法执行 shell 命令" }
        check(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            "未获得 Shizuku 授权，请先授权"
        }

        // newProcess：以 shell 身份起一个子进程执行命令。
        // 参数：命令数组（sh -c 让整串当一条命令跑）、环境变量（null=继承）、工作目录（null=默认）。
        // 注意：此方法官方已标 @Deprecated（计划 API 14 移除），但我们锁定 Shizuku 13.1.0
        //       就是为了在它仍 public 时使用；编译时的 deprecation 警告是预期内的，可忽略。
        val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)

        // 先读 stdout 再 waitFor：输出量大时子进程会因管道缓冲写满而卡住，必须先读完。
        // bufferedReader().use{} 保证读完自动关闭流，避免句柄泄漏。
        val out = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        return out
    }
}
