package com.cameratouchguard.app.guard

import android.app.Activity
import com.cameratouchguard.app.ErrorLog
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

    lateinit var island: DynamicIslandView   // 旧字段（保留兼容，VD 模式不再使用）
    lateinit var pillIsland: DynamicIslandView    // 宿主独立胶囊
    lateinit var panelIsland: DynamicIslandView   // 宿主独立面板
        private set
    private lateinit var rootLayout: FrameLayout
    private lateinit var mirror: android.widget.ImageView  // 普通视图：彻底规避 Flyme 上 SurfaceView 压住窗口内容的 z 序问题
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

        val root = FrameLayout(this).also { rootLayout = it }
        mirror = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        root.addView(mirror, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        island = DynamicIslandView(this)
        island.elevation = 16 * resources.displayMetrics.density  // 双保险：控件永远在镜像之上
        island.setBlurAmount(GuardService.instance?.currentBlurAmount() ?: 0.72f)
        island.setBottomAnchored(GuardService.instance?.isInverted() ?: false)
        island.setBodyAlphaScale(0.55f)
        island.setRoundOutline((28 * resources.displayMetrics.density).toInt())
        root.addView(island, FrameLayout.LayoutParams(0, 0))

        // ===== 宿主独立 UI（VD 模式两套系统之一；与悬浮窗系统完全分离）=====
        val commonInit: (DynamicIslandView) -> Unit = { v ->
            v.setBlurAmount(GuardService.instance?.currentBlurAmount() ?: 0.72f)
            v.setBottomAnchored(GuardService.instance?.isInverted() ?: false)
            v.setBodyAlphaScale(0.55f)
            v.setRoundOutline((28 * resources.displayMetrics.density).toInt())
        }
        pillIsland = DynamicIslandView(this).also {
            commonInit(it)
            it.setBodyAlphaScale(0.55f)  // 胶囊磨砂质感（与悬浮窗胶囊一致）
            it.visibility = View.GONE
            it.elevation = 8 * resources.displayMetrics.density
            root.addView(it, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        panelIsland = DynamicIslandView(this).also {
            commonInit(it)
            // 面板保持默认 1f：顶部完全不透明（模糊+染色为底），向下渐变透明——悬浮窗面板即此参数
            it.visibility = View.GONE
            it.elevation = 8 * resources.displayMetrics.density
            root.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0))
        }
        setContentView(root)
        instance = this
    }

    /** 宿主独立胶囊（显示参数直接设置，alpha 直接 1，不依赖动画链） */
    fun showHostPill(pillW: Int, pillH: Int) {
        try {
            panelIsland.visibility = View.GONE
            val lp = pillIsland.layoutParams as FrameLayout.LayoutParams
            lp.width = pillW
            lp.height = pillH
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.topMargin = (10 * resources.displayMetrics.density).toInt()
            pillIsland.layoutParams = lp
            pillIsland.visibility = View.VISIBLE
            pillIsland.alpha = 1f
            pillIsland.scaleX = 1f; pillIsland.scaleY = 1f
            pillIsland.showFluid()
            pillIsland.onShownAsPill()
            ErrorLog.log("VD", "宿主胶囊显示（" + pillW + "x" + pillH + "）")
        } catch (t: Throwable) { ErrorLog.err("VD", "宿主胶囊显示失败", t) }
    }

    /** 拉起中的面板：可见但进度 0，不展开（跟手用） */
    fun showHostPullPanel(halfH: Int, inverted: Boolean) {
        try {
            halfHpx = halfH
            val lp = panelIsland.layoutParams as FrameLayout.LayoutParams
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = halfH
            lp.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            lp.topMargin = 0
            panelIsland.layoutParams = lp
            panelIsland.visibility = View.VISIBLE
            panelIsland.alpha = 1f
            panelIsland.scaleX = 1f; panelIsland.scaleY = 1f
            panelIsland.setPullProgress(0f)
        } catch (t: Throwable) { ErrorLog.err("VD", "拉起面板失败", t) }
    }

    fun hidePillDirect() {
        try { pillIsland.visibility = View.GONE } catch (_: Throwable) {}
    }

    private var hostIntercept: View? = null

    /** 拦截层（含上拉收起手势）作为宿主子视图挂载在面板之上 */
    fun addHostIntercept(v: View, halfH: Int, inverted: Boolean) {
        try {
            removeHostIntercept()
            hostIntercept = v
            v.elevation = 12 * resources.displayMetrics.density
            rootLayout.addView(v, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, halfH,
                if (inverted) Gravity.BOTTOM else Gravity.TOP))
        } catch (t: Throwable) { ErrorLog.err("VD", "拦截层挂载失败", t) }
    }

    fun removeHostIntercept() {
        try { hostIntercept?.let { rootLayout.removeView(it) } } catch (_: Throwable) {}
        hostIntercept = null
    }

    /** 宿主独立面板 */
    fun showHostPanel(halfH: Int, inverted: Boolean) {
        try {
            pillIsland.visibility = View.GONE
            halfHpx = halfH
            val lp = panelIsland.layoutParams as FrameLayout.LayoutParams
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = halfH
            lp.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            lp.topMargin = 0
            panelIsland.layoutParams = lp
            panelIsland.visibility = View.VISIBLE
            panelIsland.alpha = 1f
            panelIsland.scaleX = 1f; panelIsland.scaleY = 1f
            panelIsland.showFluid()
            panelIsland.post { panelIsland.expand() }
            ErrorLog.log("VD", "宿主面板显示（halfH=" + halfH + " inverted=" + inverted + "）")
        } catch (t: Throwable) { ErrorLog.err("VD", "宿主面板显示失败", t) }
    }

    fun hideHostUi() {
        try { pillIsland.visibility = View.GONE } catch (_: Throwable) {}
        try { panelIsland.visibility = View.GONE } catch (_: Throwable) {}
        removeHostIntercept()
    }

    /** UI 状态探针（诊断"控件不显示"类问题：可见性/透明度/尺寸/挂载状态全量落盘） */
    fun uiState(): String {
        fun st(v: android.view.View) =
            "vis=" + (v.visibility == View.VISIBLE) + " a=" + String.format("%.2f", v.alpha) +
                " " + v.width + "x" + v.height + " shown=" + v.isShown
        return "pill[" + st(pillIsland) + "] panel[" + st(panelIsland) + "] mirror[" + st(mirror) + "]"
    }

    /** 校准探针：前台宿主用 launchDisplayId 拉上虚拟屏（前台启动不被 ROM 拦截） */
    fun launchProbeOnDisplay(displayId: Int) {
        try {
            val i = android.content.Intent(this, ColorProbeActivity::class.java)
            val opts = android.app.ActivityOptions.makeBasic()
            opts.launchDisplayId = displayId
            startActivity(i, opts.toBundle())
        } catch (t: Throwable) {
            ErrorLog.err("VD", "探针前台拉起失败", t)
        }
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
        // ImageView 直接显示位图：硬件上传 ~2-4ms，帧率足够且无任何 z 序/表面兼容性问题
        mirror.setImageBitmap(bmp)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val svc = GuardService.instance
        if (svc != null) {
            // ENGAGED：面板区触摸交拦截层（守护判定 + 边缘横条上拉收起手势）
            if (svc.isEngaged() && hostIntercept != null && halfHpx > 0) {
                val panelTop = if (svc.isInverted()) svc.screenH() - halfHpx else 0
                if (ev.y >= panelTop && ev.y <= panelTop + halfHpx) {
                    return hostIntercept!!.dispatchTouchEvent(ev)
                }
            }
            // ARMED：下拉进行中 → 全程路由胶囊实例（手指可越过胶囊区域，跟手到底）
            if (svc.isArmed() && svc.isPulling()) {
                return pillIsland.dispatchTouchEvent(ev)
            }
            // ARMED：胶囊区触摸交胶囊实例（下拉展开手势）
            if (svc.isArmed()) {
                val loc = IntArray(2)
                pillIsland.getLocationOnScreen(loc)
                val pad = 24 * resources.displayMetrics.density
                if (ev.rawX >= loc[0] - pad && ev.rawX <= loc[0] + pillIsland.width + pad &&
                    ev.rawY >= loc[1] - pad && ev.rawY <= loc[1] + pillIsland.height + pad) {
                    return pillIsland.dispatchTouchEvent(ev)
                }
            }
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
