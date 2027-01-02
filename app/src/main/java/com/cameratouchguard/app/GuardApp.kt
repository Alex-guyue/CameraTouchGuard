package com.cameratouchguard.app

import android.app.Application

/**
 * Application：初始化应用内日志 + 崩溃捕获 + Material You 动态取色。
 */
class GuardApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ErrorLog.init(filesDir)
        ErrorLog.installCrashHandler()
        // v0.2.0：Material You 动态取色——Android 12+ 读取系统动态 MD 色板，
        // 低版本自动回退 baseline 配色（不再依赖写死的颜色）
        com.google.android.material.color.DynamicColors.applyToActivitiesIfAvailable(this)
        val ver = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            (pi.versionName ?: "?") + " (" + pi.longVersionCode + ")"
        } catch (_: Exception) { "?" }
        ErrorLog.log("App", "应用启动 v$ver")
    }
}
