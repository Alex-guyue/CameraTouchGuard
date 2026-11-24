package com.cameratouchguard.app

import android.app.Application

/**
 * Application：初始化应用内日志 + 崩溃捕获。
 */
class GuardApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ErrorLog.init(filesDir)
        ErrorLog.installCrashHandler()
        ErrorLog.log("App", "应用启动 v1.1")
    }
}
