package com.cameratouchguard.app

import android.content.Context
import android.content.SharedPreferences

/**
 * 全局配置存取（SharedPreferences）。
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("guard_prefs", Context.MODE_PRIVATE)

    /** 防误触总开关（与主界面 Switch 同步） */
    var guardEnabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_ENABLED, v).apply()

    /** 手掌判定阈值：触点评分 >= 该值判定为手掌 */
    var sensitivity: Float
        get() = sp.getFloat(KEY_SENSITIVITY, 0.22f)
        set(v) = sp.edit().putFloat(KEY_SENSITIVITY, v).apply()

    /** 传感器触发灵敏度 0~1：0=仅极值（完全贴紧/近乎全黑）才触发；1=预留更大空间 */
    var sensorSensitivity: Float
        get() = sp.getFloat(KEY_SENSOR_SENS, 0.30f)
        set(v) = sp.edit().putFloat(KEY_SENSOR_SENS, v).apply()

    /** 灵动岛面板顶部实色区域不透明度 0.30~0.95 */
    /** 顶部模糊程度（0~1，滑块"模糊程度"）——原"不透明度"语义改造，KEY 不变无需迁移 */
    var blurAmount: Float
        get() = sp.getFloat(KEY_OPACITY, 0.72f)
        set(v) = sp.edit().putFloat(KEY_OPACITY, v).apply()

    /** 最大模糊半径（dp）：设置页输入框，理论上限 64dp、下限 2dp（防崩溃收敛） */
    var blurRadiusDp: Float
        get() = sp.getFloat(KEY_BLUR_RADIUS, 12f)
        // v0.2.8o 下限 2→0：0=纯衍射色散（1:1 全清晰拷贝铺满面板）
        set(v) = sp.edit().putFloat(KEY_BLUR_RADIUS, v.coerceIn(0f, 64f)).apply()

    /** 顶部传感条高度（dp） */
    var stripHeightDp: Int
        get() = sp.getInt(KEY_STRIP_H, 48)
        set(v) = sp.edit().putInt(KEY_STRIP_H, v).apply()

    /** 上下反转：开启后屏蔽下半屏，灵动岛显示在底部 */
    var inverted: Boolean
        get() = sp.getBoolean(KEY_INVERTED, false)
        set(v) = sp.edit().putBoolean(KEY_INVERTED, v).apply()

    /** 首选检测模式：auto / Root / Shizuku / 无障碍 / 普通模式 */
    var preferredMode: String
        get() = sp.getString(KEY_PREF_MODE, "auto") ?: "auto"
        set(v) = sp.edit().putString(KEY_PREF_MODE, v).apply()

    /** 虚拟屏模式（实验性）：开启后通过 Shizuku shell 建立虚拟显示器读取目标 APP 画面
     *  （替代标准录屏 API，天然排除自身悬浮窗）。未显式设置过时：仅 Shizuku 模式默认开启。
     *  过渡期（虚拟屏管线未落地）该开关控制静态截图管线的启停。 */
    var virtualDisplayMode: Boolean
        get() = sp.getBoolean(KEY_VIRTUAL_DISPLAY, false)
        set(v) = sp.edit().putBoolean(KEY_VIRTUAL_DISPLAY, v).apply()

    /** 是否显式设置过虚拟屏开关（决定默认值：未设置时仅 Shizuku 模式默认开启） */
    val virtualDisplayTouched: Boolean
        get() = sp.contains(KEY_VIRTUAL_DISPLAY)
    /** v0.2.3.10：异常死亡取证——服务运行标志（优雅退出清除，被杀残留） */
    var serviceWasRunning: Boolean
        get() = sp.getBoolean("forensics_service_running", false)
        set(v) = sp.edit().putBoolean("forensics_service_running", v).apply()

    /** v0.2.4.3：调试探针 PNG 落盘开关（默认关——不再往 Download 拉屎） */
    var probeDump: Boolean
        get() = sp.getBoolean("debug_probe_dump", false)
        set(v) = sp.edit().putBoolean("debug_probe_dump", v).apply()
    // v0.2.4.10:玻璃管线 A/B（开=开源库 LiquidGlassView，关=内置 AGSL）
    var libGlassOn: Boolean
        get() = sp.getBoolean("glass_lib_on", false)
        set(v) = sp.edit().putBoolean("glass_lib_on", v).apply()
    // v0.2.4.16:采集解码管线二分（开=CPU planes 软解+烘焙链 v24-v28 久经验证；关=GPU 直采 wrap 链 v0.2.4.4 起引入鬼影）
    var vdSoftDecode: Boolean
        get() = sp.getBoolean("vd_soft_decode", false)
        set(v) = sp.edit().putBoolean("vd_soft_decode", v).apply()

    var lastTombstone: String
        get() = sp.getString("forensics_last_tombstone", "") ?: ""
        set(v) = sp.edit().putString("forensics_last_tombstone", v).apply()


    /** 传感器辅助判定（距离/光线）：持续覆盖 1.5 秒才触发。默认关闭——
     *  握持姿势可能让距离传感器持续报"近"，引发误触发；主判定靠原始触摸流 */
    /** 实验室：实时模糊背景（MediaProjection 采集；Shizuku 模式下默认开启） */
    var realtimeBlur: Boolean
        get() = sp.getBoolean(KEY_REALTIME_BLUR, true)
        set(v) = sp.edit().putBoolean(KEY_REALTIME_BLUR, v).apply()

    var sensorAssist: Boolean
        get() = sp.getBoolean(KEY_SENSOR_ASSIST, false)
        set(v) = sp.edit().putBoolean(KEY_SENSOR_ASSIST, v).apply()

    /** 防误触应用白名单（默认含魅族相机） */
    val whitelist: MutableSet<String>
        get() = sp.getStringSet(KEY_WHITELIST, DEFAULT_WHITELIST)?.toMutableSet()
            ?: DEFAULT_WHITELIST.toMutableSet()

    fun saveWhitelist(set: Set<String>) {
        sp.edit().putStringSet(KEY_WHITELIST, set).apply()
    }

    companion object {
        private const val KEY_ENABLED = "guard_enabled"
        private const val KEY_SENSITIVITY = "sensitivity"
        private const val KEY_OPACITY = "opacity"
        private const val KEY_BLUR_RADIUS = "blur_radius"
        private const val KEY_STRIP_H = "strip_height_dp"
        private const val KEY_INVERTED = "inverted"
        private const val KEY_PREF_MODE = "preferred_mode"
        private const val KEY_SENSOR_ASSIST = "sensor_assist"
        private const val KEY_VIRTUAL_DISPLAY = "virtual_display_mode"
        private const val KEY_REALTIME_BLUR = "realtime_blur"
        private const val KEY_SENSOR_SENS = "sensor_sensitivity"
        private const val KEY_WHITELIST = "whitelist"

        /** 默认名单：魅族相机 */
        val DEFAULT_WHITELIST: Set<String> = setOf("com.meizu.media.camera")
    }
}
