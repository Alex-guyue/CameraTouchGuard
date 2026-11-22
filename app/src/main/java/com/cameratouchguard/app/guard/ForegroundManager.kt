package com.cameratouchguard.app.guard

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.GuardBus
import com.cameratouchguard.app.Prefs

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

    /** 单次复核当前前台（后台线程执行，主线程回调），用于迟滞期确认真实前台 */
    fun queryForeground(onResult: (String?) -> Unit) {
        val d = current ?: run { onResult(null); return }
        Thread {
            val pkg = try {
                d.pollOnce()
            } catch (t: Throwable) {
                ErrorLog.err("FG", "复核查询异常", t)
                null
            }
            main.post { onResult(pkg) }
        }.start()
    }

    fun stop() {
        started = false
        current?.stop()
        current = null
        onModeChanged("已停止")
        GuardBus.modeName = "已停止"
    }

    private fun buildChain(): List<ForegroundDetector> = listOf<ForegroundDetector>(
        RootForegroundDetector(),
        ShizukuForegroundDetector(),
        a11yDetector,
        UsageStatsForegroundDetector(context)
    )

    private fun pick() {
        Thread {
            val chain = buildChain()
            val pref = Prefs(context).preferredMode
            // 首选模式优先探测；不可用再回退自动链
            var candidates = if (pref != "auto") {
                val first = chain.filter { it.modeName == pref }
                if (first.isNotEmpty()) first else chain
            } else chain
            var chosen: ForegroundDetector? = null
            for (c in candidates) {
                try {
                    ErrorLog.log("FG", "探测 ${c.modeName} …")
                    val ok = c.isAvailable()
                    ErrorLog.log("FG", "探测 ${c.modeName} => $ok")
                    if (ok) {
                        chosen = c
                        break
                    }
                } catch (t: Throwable) {
                    ErrorLog.err("FG", "探测 ${c.modeName} 异常", t)
                }
            }
            if (chosen == null && pref != "auto") {
                ErrorLog.log("FG", "首选模式 $pref 不可用，回退自动链")
                candidates = chain
                for (c in candidates) {
                    try {
                        val ok = c.isAvailable()
                        ErrorLog.log("FG", "回退探测 ${c.modeName} => $ok")
                        if (ok) {
                            chosen = c
                            break
                        }
                    } catch (t: Throwable) {
                        ErrorLog.err("FG", "回退探测 ${c.modeName} 异常", t)
                    }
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
                    ErrorLog.log("FG", "选定模式=${d.modeName}")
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
