package com.cameratouchguard.app.service

/** Shizuku 服务进程内执行器（adb shell/root 身份），本地经 Binder 调用 */
class ShellService : IShellService.Stub() {
    override fun exec(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            try { p.destroy() } catch (_: Throwable) {}
            out
        } catch (t: Throwable) {
            ""
        }
    }

    override fun exit() {
        System.exit(0)
    }
}
