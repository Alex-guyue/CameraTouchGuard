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
            ForegroundParser.parse(
                ShellRunner.exec(
                    "dumpsys activity activities | grep -m3 -E \"topResumedActivity|mResumedActivity\";" +
                        "dumpsys window | grep -m1 \"mCurrentFocus\""
                )
            )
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
        val out = ShellRunner.exec(
            "dumpsys activity activities | grep -m3 -E \"topResumedActivity|mResumedActivity\";" +
                "dumpsys window | grep -m1 \"mCurrentFocus\""
        )
        val pkg = ForegroundParser.parse(out)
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
        private const val POLL_MS = 900L
    }
}
