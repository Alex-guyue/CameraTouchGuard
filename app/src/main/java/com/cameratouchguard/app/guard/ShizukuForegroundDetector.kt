package com.cameratouchguard.app.guard

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/**
 * Shizuku 通道：shell(uid=2000) 轮询 dumpsys 解析前台应用。
 */
class ShizukuForegroundDetector : ForegroundDetector {

    override val modeName = "Shizuku"

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var running = false
    private var callback: ((String?) -> Unit)? = null
    private var lastPkg: String? = null

    override fun isAvailable(): Boolean = ShellRunner.probeShizuku()

    override fun pollOnce(): String? {
        return try {
            var p = ForegroundParser.parse(
                ShellRunner.exec("dumpsys activity activities | grep -m1 topResumedActivity")
            )
            if (p == null) {
                p = ForegroundParser.parse(
                    ShellRunner.exec("dumpsys window | grep -m1 \"mCurrentFocus\"")
                )
            }
            p
        } catch (t: Throwable) {
            null
        }
    }

    override fun start(onResult: (String?) -> Unit) {
        callback = onResult
        running = true
        lastPkg = null
        val ht = HandlerThread("fg-shizuku").also { it.start() }
        thread = ht
        handler = Handler(ht.looper)
        schedule(0)
    }

    private fun schedule(delayMs: Long) {
        handler?.postDelayed(::poll, delayMs)
    }

    private fun poll() {
        if (!running) return
        val t0 = SystemClock.elapsedRealtime()
        val t0 = SystemClock.elapsedRealtime()
        // 轻量化：先查 activity 层 topResumedActivity（比 dumpsys window 快得多），空了才查焦点窗口
        var pkg = ForegroundParser.parse(
            ShellRunner.exec("dumpsys activity activities | grep -m1 topResumedActivity")
        )
        if (pkg == null) {
            pkg = ForegroundParser.parse(
                ShellRunner.exec("dumpsys window | grep -m1 \"mCurrentFocus\"")
            )
        }
        if (pkg != null && pkg != lastPkg) {
            lastPkg = pkg
            callback?.invoke(pkg)
        }
        val cost = SystemClock.elapsedRealtime() - t0
        schedule((POLL_MS - cost).coerceAtLeast(150))
    }

    override fun stop() {
        running = false
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        handler = null
        callback?.invoke(null)
    }

    companion object {
        private const val POLL_MS = 1200L
    }
}
