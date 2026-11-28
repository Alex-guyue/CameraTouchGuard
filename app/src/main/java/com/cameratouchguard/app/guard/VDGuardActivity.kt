package com.cameratouchguard.app.guard

import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import com.cameratouchguard.app.overlay.DynamicIslandView

/**
 * 虚拟屏守护宿主（全屏透传 Activity，替代悬浮窗方案）：
 *  - 底层 SurfaceView 渲染虚拟屏镜像（目标 APP 在虚拟屏里运行）
 *  - 流体云 = Activity 内普通控件 DynamicIslandView（模糊/动效走标准视图渲染，无需悬浮窗层级管理）
 *  - 触摸路由：面板区（ENGAGED 且上半屏）吞掉；其余注入转发到虚拟屏
 *  - HOME 退出（onStop）=> 通知守护解除并搬回任务
 */
class VDGuardActivity : Activity() {

    companion object {
        @Volatile var instance: VDGuardActivity? = null
    }

    lateinit var island: DynamicIslandView
        private set
    private lateinit var mirror: SurfaceView
    private var halfHpx = 0
    private var pendingFrame: Bitmap? = null

    private var immersive = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        } catch (_: Throwable) {}
        try {
            // 镜像铺满全屏（内容延伸进系统栏区域）；系统栏显隐由 setImmersive 按目标 APP 状态自适应
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        } catch (_: Throwable) {}
        applyBars()

        val root = FrameLayout(this)
        mirror = SurfaceView(this)
        root.addView(mirror, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        island = DynamicIslandView(this)
        island.setBlurAmount(GuardService.instance?.currentBlurAmount() ?: 0.72f)
        island.setBottomAnchored(GuardService.instance?.isInverted() ?: false)
        island.setBodyAlphaScale(0.55f)
        island.setRoundOutline((28 * resources.displayMetrics.density).toInt())
        root.addView(island, FrameLayout.LayoutParams(0, 0))
        setContentView(root)
        instance = this
        // 镜像 Surface 就绪前可能已有帧：.SurfaceHolder 回调里补画
        mirror.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                pendingFrame?.let { render(it) }
            }
            override fun surfaceChanged(holder: android.view.SurfaceHolder, f: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {}
        })
    }

    /** 胶囊模式：小窗尺寸 + 顶部居中（与悬浮窗版 showPill 几何一致） */
    fun setModePill(pillW: Int, pillH: Int, topMarginDp: Int) {
        val lp = island.layoutParams as FrameLayout.LayoutParams
        lp.width = pillW
        lp.height = pillH
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.topMargin = (topMarginDp * resources.displayMetrics.density).toInt()
        island.layoutParams = lp
        island.showFluid()
        island.onShownAsPill()
    }

    /** 面板模式：全宽 × 半屏，顶部（inverted 时底部） */
    fun setModeFluid(halfH: Int, inverted: Boolean) {
        halfHpx = halfH
        val lp = island.layoutParams as FrameLayout.LayoutParams
        lp.width = FrameLayout.LayoutParams.MATCH_PARENT
        lp.height = halfH
        lp.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
        lp.topMargin = 0
        island.layoutParams = lp
        island.showFluid()
        island.post { island.expand() }
        if (inverted) halfHpx = halfH // 底部模式触摸判定仍按高度带
    }

    fun render(bmp: Bitmap) {
        val sf = mirror.holder
        if (sf.surface?.isValid != true) {
            pendingFrame = bmp
            return
        }
        pendingFrame = null
        val c = try { sf.lockHardwareCanvas() } catch (_: Throwable) { null } ?: return
        try {
            c.drawBitmap(bmp, 0f, 0f, null)
        } finally {
            try { sf.unlockCanvasAndPost(c) } catch (_: Throwable) {}
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val svc = GuardService.instance
        if (svc != null) {
            // ENGAGED 且触点落在面板区 => 守护吞掉（不透传）
            val panelTop = if (svc.isInverted()) svc.screenH() - halfHpx else 0
            val inPanel = svc.isEngaged() &&
                ev.y >= panelTop && ev.y <= panelTop + halfHpx && island.progress > 0.5f
            if (inPanel) return true
            // 其余全部注入虚拟屏（透传）
            if (svc.injectToVd(ev)) return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 目标 APP 沉浸=>隐藏系统栏（全屏镜像可见）；目标 APP 需要状态栏=>透明系统栏悬浮于镜像上 */
    fun setVdImmersive(hide: Boolean) {
        immersive = hide
        applyBars()
    }

    private fun applyBars() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val c = window.insetsController ?: return
                if (immersive) {
                    c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    c.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (immersive) {
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                } else {
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                }
            }
        } catch (_: Throwable) {}
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyBars()  // 沉浸模式被系统栏唤出打断后自动恢复
    }

    override fun onStop() {
        super.onStop()
        // HOME/切换应用 => 守护解除（与悬浮窗版"前台不在名单即退出"语义一致）
        if (isFinishing) return
        GuardService.instance?.onVdGuardClosed()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun finishVd() {
        finish()
    }
}
