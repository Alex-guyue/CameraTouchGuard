package com.cameratouchguard.app.guard

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.service.IShellService
import com.topjohnwu.superuser.Shell
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 高权限 Shell 执行器：统一封装 Root(libsu) 与 Shizuku 两种通道。
 *
 * Shizuku 通道采用官方 UserService 机制：ShellService 被拉起到
 * Shizuku 服务进程内（adb shell 或 root 身份），本地经 Binder 调用。
 * 仅在后台线程调用。
 */
object ShellRunner {

    enum class Channel { ROOT, SHIZUKU, NONE }

    @Volatile
    var channel: Channel = Channel.NONE

    @Volatile
    private var remote: IShellService? = null
    private val lock = Any()

    /** 是否具备 Root 通道（触发 Magisk 授权，需后台线程） */
    fun probeRoot(): Boolean {
        return try {
            Shell.getShell()
            val ok = Shell.isAppGrantedRoot() == true
            ErrorLog.log("Shell", "probeRoot=$ok")
            ok
        } catch (t: Throwable) {
            ErrorLog.err("Shell", "probeRoot 异常", t)
            false
        }
    }

    /** 是否具备 Shizuku 通道（binder 存活、已授权且 UserService 可用） */
    fun probeShizuku(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) {
                ErrorLog.log("Shell", "probeShizuku: binder 不可用")
                return false
            }
            val granted = Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ErrorLog.log("Shell", "probeShizuku: 已授权判定=否")
                return false
            }
            if (!ensureRemote()) {
                ErrorLog.err("Shell", "probeShizuku: UserService 绑定失败")
                return false
            }
            val echo = try {
                remote?.exec("echo __probe__")?.trim()
            } catch (t: Throwable) {
                ErrorLog.err("Shell", "probeShizuku: 远程调用异常", t)
                null
            }
            if (echo == "__probe__") {
                ErrorLog.log("Shell", "probeShizuku: 通道就绪")
                true
            } else {
                ErrorLog.err("Shell", "probeShizuku: 远程回声异常 echo=$echo")
                false
            }
        } catch (t: Throwable) {
            ErrorLog.err("Shell", "probeShizuku 异常", t)
            false
        }
    }

    /** 绑定运行在 Shizuku 服务进程内的 ShellService */
    private fun ensureRemote(): Boolean {
        if (remote != null) return true
        val latch = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(
            ComponentName("com.cameratouchguard.app", "com.cameratouchguard.app.service.ShellService")
        )
            .processNameSuffix("cameratouchguard_shell") // Shizuku 要求必填，缺失会 NPE
            // ShellService.kt 有改动时必须递增版本，否则 Shizuku 服务端缓存旧类
            .version(10) // 建屏 flags 全部加 OWN_CONTENT_ONLY（PUBLIC 无 OWN=共享型需 ADD_MIRROR_DISPLAY，我们没有） // ShellService 建屏重写：shell uid 公开API（scrcpy同款），规避 Flyme 对应用 uid 的 SHOW_WHEN_LOCKED_INSECURE 注入 // ShellService.kt 有改动时必须递增；7→8 修复：Shizuku 复用旧进程跑旧类导致 AIDL 返回 null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                synchronized(lock) {
                    remote = IShellService.Stub.asInterface(binder)
                }
                ErrorLog.log("Shell", "UserService 已连接")
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) {
                    remote = null
                }
                ErrorLog.log("Shell", "UserService 断开")
            }
        }
        Shizuku.bindUserService(args, conn)
        val ok = latch.await(6, TimeUnit.SECONDS) && synchronized(lock) { remote != null }
        if (!ok) {
            ErrorLog.err("Shell", "UserService 绑定超时(6s)，请确认 Shizuku 服务端为较新版本")
            try { Shizuku.unbindUserService(args, conn, true) } catch (_: Throwable) {}
        }
        return ok
    }

    /** 服务启动时后台预绑定，加速首次切换与探测 */
    fun preBind() {
        try {
            if (Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            ) {
                ensureRemote()
            }
        } catch (t: Throwable) {
            ErrorLog.err("Shell", "preBind 异常", t)
        }
    }

    /** 供原始触摸流等高级功能获取 UserService 接口 */
    fun remoteService(): IShellService? = synchronized(lock) { remote }

    /** 确保UserService已绑定（须后台线程调用） */
    fun ensureRemoteNow(): Boolean = ensureRemote()

    /**
     * 执行 shell 命令并返回 stdout；失败返回空串。
     */
    fun exec(cmd: String): String {
        return try {
            when (channel) {
                Channel.ROOT -> Shell.cmd(cmd).exec().out.joinToString("\n")
                Channel.SHIZUKU -> {
                    var svc = synchronized(lock) { remote }
                    if (svc == null && ensureRemote()) {
                        svc = synchronized(lock) { remote }
                    }
                    svc?.exec(cmd)?.trim() ?: ""
                }
                Channel.NONE -> ""
            }
        } catch (t: Throwable) {
            ErrorLog.err("Shell", "exec 失败 channel=$channel cmd=${cmd.take(80)}", t)
            ""
        }
    }

    /** 手指点按回放（传感条内的手指透传） */
    fun forwardTap(x: Int, y: Int) {
        when (channel) {
            Channel.ROOT, Channel.SHIZUKU -> exec("input tap $x $y")
            Channel.NONE -> Unit
        }
    }

    /** 手指滑动回放 */
    fun forwardSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durMs: Int) {
        when (channel) {
            Channel.ROOT, Channel.SHIZUKU ->
                exec("input swipe $x1 $y1 $x2 $y2 $durMs")
            Channel.NONE -> Unit
        }
    }
}
