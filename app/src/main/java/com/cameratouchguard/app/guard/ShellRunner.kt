package com.cameratouchguard.app.guard

import com.topjohnwu.superuser.Shell
import dev.rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 高权限 Shell 执行器：统一封装 Root(libsu) 与 Shizuku 两种通道。
 * 仅在后台线程调用。
 */
object ShellRunner {

    enum class Channel { ROOT, SHIZUKU, NONE }

    @Volatile
    var channel: Channel = Channel.NONE

    /** 是否具备 Root 通道（触发 Magisk 授权，需后台线程） */
    fun probeRoot(): Boolean {
        return try {
            Shell.getShell()
            Shell.isAppGrantedRoot() == true
        } catch (t: Throwable) {
            false
        }
    }

    /** 是否具备 Shizuku 通道（binder 存活且已授权） */
    fun probeShizuku(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 执行 shell 命令并返回 stdout 合并结果；失败返回空串。
     */
    fun exec(cmd: String): String {
        return try {
            when (channel) {
                Channel.ROOT -> Shell.cmd(cmd).exec().out.joinToString("\n")
                Channel.SHIZUKU -> {
                    val p = Shizuku.newProcess(arrayOf("sh", "-c", cmd), null, null)
                    p.inputStream.use { ins ->
                        BufferedReader(InputStreamReader(ins)).readText().trim()
                    }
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
