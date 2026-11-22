package com.cameratouchguard.app.guard

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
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
            Shell.isAppGrantedRoot() == true
        } catch (t: Throwable) {
            false
        }
    }

    /** 是否具备 Shizuku 通道（binder 存活、已授权且 UserService 可用） */
    fun probeShizuku(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED &&
                ensureRemote()
        } catch (t: Throwable) {
            false
        }
    }

    /** 绑定运行在 Shizuku 服务进程内的 ShellService */
    private fun ensureRemote(): Boolean {
        if (remote != null) return true
        val latch = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(
            ComponentName("com.cameratouchguard.app", "com.cameratouchguard.app.service.ShellService")
        ).version(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                synchronized(lock) {
                    remote = IShellService.Stub.asInterface(binder)
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) {
                    remote = null
                }
            }
        }
        Shizuku.bindUserService(args, conn)
        val ok = latch.await(6, TimeUnit.SECONDS) && synchronized(lock) { remote != null }
        if (!ok) {
            try { Shizuku.unbindUserService(args, conn, true) } catch (_: Throwable) {}
        }
        return ok
    }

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
