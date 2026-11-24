package com.cameratouchguard.app.guard

import android.content.Context
import android.provider.Settings
import com.cameratouchguard.app.GuardBus

/**
 * 无障碍通道：事件驱动（TYPE_WINDOW_STATE_CHANGED），实时性最好。
 * 前台包名由 ForegroundAccessibilityService 经 GuardBus 上报。
 */
class AccessibilityForegroundDetector(
    private val context: Context,
    selfPkg: String,
    serviceClass: String
) : ForegroundDetector {

    override val modeName = "无障碍"

    private val flatComponent = "$selfPkg/$serviceClass"
    private var callback: ((String?) -> Unit)? = null

    override fun isAvailable(): Boolean {
        if (!GuardBus.a11yConnected) return false
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            enabled.contains(flatComponent)
        } catch (t: Throwable) {
            GuardBus.a11yConnected
        }
    }

    /** 无障碍模式复核：取服务最近上报的窗口包名 */
    override fun pollOnce(): String? = GuardBus.a11yLastPkg

    override fun start(onResult: (String?) -> Unit) {
        callback = onResult
        GuardBus.setA11yListener { pkg ->
            callback?.invoke(pkg)
        }
    }

    override fun stop() {
        GuardBus.setA11yListener(null)
        callback?.invoke(null)
        callback = null
    }
}
