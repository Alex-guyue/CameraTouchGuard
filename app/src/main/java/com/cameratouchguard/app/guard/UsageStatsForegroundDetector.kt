package com.cameratouchguard.app.guard

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock

/**
 * 普通模式：UsageStatsManager 轮询（需“使用情况访问”权限）。
 */
class UsageStatsForegroundDetector(private val context: Context) : ForegroundDetector {

    override val modeName = "普通模式"

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var running = false
    private var callback: ((String?) -> Unit)? = null
    private var lastPkg: String? = null

    override fun isAvailable(): Boolean {
        return try {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            ) == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            false
        }
    }

    override fun pollOnce(): String? {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val end = System.currentTimeMillis()
            val events = usm.queryEvents(end - 15000, end)
            var last: String? = null
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    last = e.packageName
                }
            }
            last
        } catch (t: Throwable) {
            null
        }
    }

    override fun start(onResult: (String?) -> Unit) {
        callback = onResult
        running = true
        val ht = HandlerThread("fg-usage").also { it.start() }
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
        try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - 6000, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    lastPkg = e.packageName
                }
            }
            val pkg = lastPkg
            if (pkg != null) callback?.invoke(pkg)
        } catch (t: Throwable) {
            // 权限被撤销等情况：降级
            running = false
            callback?.invoke(null)
            return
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
        private const val POLL_MS = 800L
    }
}
