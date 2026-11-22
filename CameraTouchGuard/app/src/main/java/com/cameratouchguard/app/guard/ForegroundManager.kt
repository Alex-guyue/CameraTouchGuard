package com.cameratouchguard.app.guard

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.cameratouchguard.app.GuardBus

/**
 * 前台检测策略管理器：
 *   Root -> Shizuku -> 无障碍 -> 普通模式(使用记录)
 * 依次探测可用性，选择最高优先级通道；运行中通道失效时自动降级。
 */
class ForegroundManager(
    private val context: Context,
    private val onForeground: (String?) -> Unit,
    private val onModeChanged: (String) -> Unit
) {

    private val main = Handler(Looper.getMainLooper())
    private var current: ForegroundDetector? = null
    private var started = false

    private val a11yDetector by lazy {
        AccessibilityForegroundDetector(
            context,
            context.packageName,
            "com.cameratouchguard.app.guard.ForegroundAccessibilityService"
        )
    }

    fun start() {
        started = true
        pick()
    }

    fun refresh() {
        current?.stop()
        current = null
        if (started) pick()
    }

    fun stop() {
        started = false
        current?.stop()
        current = null
        onModeChanged("已停止")
        GuardBus.modeName = "已停止"
    }

    private fun pick() {
        Thread {
            val candidates = listOf<ForegroundDetector>(
                RootForegroundDetector(),
                ShizukuForegroundDetector(),
                a11yDetector,
                UsageStatsForegroundDetector(context)
            )
            var chosen: ForegroundDetector? = null
            for (c in candidates) {
                try {
                    if (c.isAvailable()) {
                        chosen = c
                        break
                    }
                } catch (t: Throwable) {
                    // 探测失败则尝试下一级
                }
            }
            main.post {
                if (!started) return@post
                val d = chosen
                if (d == null) {
                    current = null
                    GuardBus.modeName = "无可用模式"
                    onModeChanged("无可用模式")
                    GuardBus.notifyUi()
                    // 无可用通道时定期重试（等待用户授权）
                    main.postDelayed({ if (started && current == null) pick() }, RETRY_MS)
                } else {
                    current = d
                    GuardBus.modeName = d.modeName
                    onModeChanged(d.modeName)
                    GuardBus.notifyUi()
                    d.start { pkg ->
                        main.post { onForeground(pkg) }
                    }
                }
            }
        }.start()
    }

    companion object {
        private const val RETRY_MS = 8000L
    }
}
