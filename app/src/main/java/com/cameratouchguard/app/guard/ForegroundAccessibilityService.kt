package com.cameratouchguard.app.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.cameratouchguard.app.GuardBus

/**
 * 无障碍服务：
 *  1) 上报前台应用（TYPE_WINDOW_STATE_CHANGED）供策略链第三级使用
 *  2) dispatchGesture 手势回放：传感条内识别到的手指操作透传给下层应用
 */
class ForegroundAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        GuardBus.a11yService = this
        GuardBus.a11yConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        // 过滤输入法等系统窗口
        if (pkg.contains("inputmethod", ignoreCase = true)) return
        GuardBus.a11yLastPkg = pkg
        GuardBus.onA11yForeground(pkg)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        GuardBus.a11yService = null
        GuardBus.a11yConnected = false
        super.onDestroy()
    }

    /** 回放一次点按（传感条内手指透传） */
    fun forwardTap(x: Float, y: Float, done: (() -> Unit)? = null) {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 40)
        dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    done?.invoke()
                }

                override fun onCancelled(g: GestureDescription?) {
                    done?.invoke()
                }
            },
            null
        )
    }

    /** 回放一次滑动 */
    fun forwardSwipe(
        x1: Float, y1: Float, x2: Float, y2: Float,
        durationMs: Long, done: (() -> Unit)? = null
    ) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    done?.invoke()
                }

                override fun onCancelled(g: GestureDescription?) {
                    done?.invoke()
                }
            },
            null
        )
    }
}
