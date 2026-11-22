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

    private fun append(level: String, tag: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(fmt.format(Date()))
            append(' ').append(level).append('/').append(tag).append(": ")
            append(msg)
            if (t != null) {
                append(" | ").append(t.javaClass.simpleName)
                append(": ").append(t.message ?: "")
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
