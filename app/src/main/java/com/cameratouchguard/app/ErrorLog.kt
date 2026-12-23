package com.cameratouchguard.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 应用内运行日志：
 *  - 内存环形缓冲 + 文件持久化（filesDir/guard_log.txt）
 *  - 设置页可查看 / 复制 / 清空
 *  - 全局崩溃捕获兜底
 */
object ErrorLog {

    private const val MAX_MEMORY = 400
    private const val MAX_FILE_BYTES = 256 * 1024

    private val buf = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val lock = Any()
    private var logFile: File? = null

    fun init(filesDir: File) {
        synchronized(lock) { logFile = File(filesDir, "guard_log.txt") }
    }

    fun log(tag: String, msg: String) = append("I", tag, msg, null)

    fun err(tag: String, msg: String, t: Throwable? = null) = append("E", tag, msg, t)

    fun warn(tag: String, msg: String) = append("W", tag, msg, null)

    /** 全局未捕获异常兜底：崩溃栈直接落盘（用户要求 W/E 级全部进日志） */
    fun attachCrashHook() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            append("E", "Crash", "线程=" + t.name + " 未捕获异常", e)
            prev?.uncaughtException(t, e)
        }
    }

    /** 采集系统 logcat W/E 尾部（Shizuku shell 有读取权限；应用进程自身无权限时降级） */
    fun captureSystemLog(why: String, shizukuExec: ((String) -> String)? = null) {
        val out = try {
            if (shizukuExec != null) shizukuExec("logcat -d -t 300 *:W 2>/dev/null")
            else ProcessBuilder("sh", "-c", "logcat -d -t 300 *:W 2>/dev/null")
                .start().inputStream.bufferedReader().readText()
        } catch (t: Throwable) {
            append("W", "Logcat", why + "：采集异常 " + (t.message ?: "?"), null)
            return
        }
        if (out.isBlank()) {
            append("W", "Logcat", why + "：无输出", null)
        } else {
            append("W", "Logcat", "---- " + why + " ----\n" + out.take(12000), null)
        }
    }

    private fun append(level: String, tag: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(fmt.format(Date()))
            append(' ').append(level).append('/').append(tag).append(": ")
            append(msg)
            if (t != null) {
                append(" | ").append(t.javaClass.simpleName)
                append(": ").append(t.message ?: "")
                // 关键：堆栈帧（前6帧）——空消息的 NPE 必须靠行号定位
                try {
                    t.stackTrace.take(6).forEach { el ->
                        append("\n    at ").append(el.toString())
                    }
                    t.cause?.let { c ->
                        append("\n    Caused by: ").append(c.javaClass.simpleName)
                            .append(": ").append(c.message ?: "")
                    }
                } catch (_: Throwable) {}
            }
        }
        synchronized(lock) {
            buf.addLast(line)
            while (buf.size > MAX_MEMORY) buf.removeFirst()
            try {
                val f = logFile ?: return
                if (f.length() > MAX_FILE_BYTES) {
                    val tail = f.readText().takeLast(MAX_FILE_BYTES / 2)
                    f.writeText("-- 日志过长已截断 --\n" + tail)
                }
                f.appendText(line + "\n")
            } catch (_: Throwable) {
            }
        }
        // v0.2.8k 架构修复：ErrorLog 此前只落内存环+文件，logcat 完全看不到——
        // 用户 `logcat -s GlassPanel` 时直启/退出/自愈等关键消息全部缺失，历次误判来源。
        // 现同步镜像到 logcat（logcat 里堆栈取首行+消息，文件里保留完整栈）。
        try {
            val pri = when (level) {
                "W" -> android.util.Log.WARN
                "E" -> android.util.Log.ERROR
                else -> android.util.Log.INFO
            }
            android.util.Log.println(pri, tag, if (t != null) "$msg | ${t.javaClass.simpleName}: ${t.message ?: "?"}" else msg)
        } catch (_: Throwable) {}
    }

    fun dump(): String = synchronized(lock) { buf.joinToString("\n") }

    fun clear(): Unit = synchronized(lock) {
        buf.clear()
        try {
            logFile?.writeText("")
        } catch (_: Throwable) {
        }
    }

    /** 崩溃兜底：崩溃前把异常写入日志 */
    fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            err("CRASH", "未捕获异常 in ${t.name}", e)
            prev?.uncaughtException(t, e)
        }
    }
}
