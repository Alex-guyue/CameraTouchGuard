package com.cameratouchguard.app

import com.cameratouchguard.app.guard.ForegroundAccessibilityService

/**
 * 跨组件共享状态总线：Activity <-> GuardService <-> 无障碍服务。
 */
object GuardBus {

    // 状态机取值
    const val STATE_IDLE = 0
    const val STATE_ARMED = 1
    const val STATE_ENGAGED = 2

    /** 无障碍服务是否已连接 */
    @Volatile
    var a11yConnected: Boolean = false

    /** 无障碍服务实例（用于手势回放透传） */
    @Volatile
    var a11yService: ForegroundAccessibilityService? = null

    /** 无障碍服务最近一次上报的窗口包名（迟滞复核用） */
    @Volatile
    var a11yLastPkg: String? = null

    /** 无障碍服务上报的前台包名监听（由 AccessibilityForegroundDetector 注册） */
    private var a11yListener: ((String) -> Unit)? = null

    fun onA11yForeground(pkg: String) {
        a11yListener?.invoke(pkg)
    }

    fun setA11yListener(l: ((String) -> Unit)?) {
        a11yListener = l
    }

    /** 以下状态供主界面展示 */
    @Volatile
    var serviceRunning: Boolean = false

    @Volatile
    var modeName: String = "无可用模式"

    @Volatile
    var guardState: Int = STATE_IDLE

    @Volatile
    var foregroundPkg: String? = null

    @Volatile
    var uiListener: (() -> Unit)? = null

    fun notifyUi() {
        uiListener?.invoke()
    }
}
