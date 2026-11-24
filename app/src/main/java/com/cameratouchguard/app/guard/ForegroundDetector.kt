package com.cameratouchguard.app.guard

/**
 * 前台应用检测器（策略模式）。
 * 实现链：Root -> Shizuku -> 无障碍 -> 普通模式(使用记录)。
 */
interface ForegroundDetector {
    /** 展示用模式名 */
    val modeName: String

    /** 通道是否可用（可能触发授权检查，勿在主线程调用） */
    fun isAvailable(): Boolean

    /** 启动检测，持续回调当前前台包名（可能为 null 表示未知） */
    fun start(onResult: (String?) -> Unit)

    /** 停止检测 */
    fun stop()

    /**
     * 单次同步查询当前前台包名（勿在主线程调用）。
     * 用于迟滞期复核：过渡界面消失后确认真实前台，避免悬浮窗被误拆。
     */
    fun pollOnce(): String? = null
}
