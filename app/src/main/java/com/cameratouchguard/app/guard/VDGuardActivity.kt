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
    lateinit var vdGlass: GlassPanelView
        // VD 专用液态玻璃（原生模糊）
        private set
    // v0.2.4.8：库玻璃（QWEA0 LiquidGlassView——backdrop=窗口合成内容，全分辨率零降采样）
    private var libGlass: com.example.liquidglass.LiquidGlassView? = null

    private fun ensureLibGlass() {
        if (libGlass != null) return
        if (!com.cameratouchguard.app.Prefs(this).libGlassOn) return  // v0.2.4.10 A/B 开关
        try {
            val lv = com.example.liquidglass.LiquidGlassView(this)
            try { lv.enableBackdropBlur = true } catch (_: Throwable) {}
            try { lv.blurAmount = 0.0625f } catch (_: Throwable) {}  // v0.2.4.10:库demo值(此前0.6=10倍超界=拖尾+闪烁)
            try { lv.enableChromaticAberration = false } catch (_: Throwable) {}
            libGlass = lv
            rootLayout.addView(lv, 1, android.widget.FrameLayout.LayoutParams(0, 0))
            vdGlass.libGlassActive = true
            vdGlass.onGeometryChanged = { syncLibGlass() }
            lv.post { syncLibGlass() }
            ErrorLog.log("VD", "LiquidGlassView 已挂载（backdrop 全分辨率 1/1）")
        } catch (t: Throwable) {
            ErrorLog.err("VD", "LiquidGlassView 挂载失败→沿用内置 AGSL 链", t)
            libGlass = null
        }
    }

    private fun syncLibGlass() {
        val lv = libGlass ?: return
        try { vdGlass.libGlassSync(rootLayout, lv) } catch (t: Throwable) { ErrorLog.err("VD", "库玻璃同步失败", t) }
    }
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

        // ===== VD 专用玻璃面板 v28（AGSL 逐行高斯+色散+圆角蒙版，与悬浮窗系统完全分离的第二套实现）=====
        vdGlass = GlassPanelView(this).also {
            it.visibility = View.GONE
            it.elevation = 8 * resources.displayMetrics.density
            root.addView(it, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 0,
                Gravity.TOP))
        }
        setContentView(root)
        instance = this
        probeScreenCorner()
    }

    /** v28.26：屏幕物理圆角三级探测——系统 RoundedCorner insets > dumpsys display(shell) > 7mm 估算（GlassPanelView 默认） */
    private fun probeScreenCorner() {
        Thread {
            var r = -1f
            var src = "none"
            try {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    val rc = window.decorView.rootWindowInsets
                        .getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                    if (rc != null && rc.radius > 0) { r = rc.radius.toFloat(); src = "insets" }
                }
            } catch (_: Throwable) {}
            if (r <= 0) try {
                // VD 窗口的 insets 可能不含物理屏圆角——shell 直接问显示服务（Shizuku/Root 可用时）
                val out = ShellRunner.exec("dumpsys display | grep -i corner")
                val m = Regex("cornerRadiusTopLeft\\D*(\\d+)").find(out ?: "")
                    ?: Regex("roundedCornerRadius\\D*(\\d+)").find(out ?: "")
                if (m != null && m.groupValues[1].toFloat() > 0) { r = m.groupValues[1].toFloat(); src = "dumpsys" }
            } catch (_: Throwable) {}
            android.util.Log.i("GlassPanel", "屏幕圆角来源=$src r=" + if (r > 0) "${r}px" else "未获取→用估算值")
            if (r > 0) runOnUiThread { try { vdGlass.setScreenCornerPx(r) } catch (_: Throwable) {} }
        }.start()
    }

    private var mirrorLogged = false

    /** 镜像渲染（实时帧直达 ImageView） */
    fun render(bmp: Bitmap) {
        if (!mirrorLogged) {
            mirrorLogged = true
            try {
                // v28.25：镜像位图 vs 视图尺寸——FIT_CENTER 信箱化会破坏玻璃采样与可见内容的对齐
                android.util.Log.i("GlassPanel", "MIRROR bmp=" + bmp.width + "x" + bmp.height +
                    " view=" + mirror.width + "x" + mirror.height)
            } catch (_: Throwable) {}
        }
        mirror.setImageBitmap(bmp)
    }

    /** 校准探针：前台宿主用 launchDisplayId 拉上虚拟屏（CPU 回退路径的字节序自检用） */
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

    /** 宿主胶囊（VD 玻璃控件，胶囊模式） */
    fun showHostPill(pillW: Int, pillH: Int) {
        try { vdGlass.showPill(pillW, pillH) } catch (t: Throwable) { ErrorLog.err("VD", "宿主胶囊显示失败", t) }
    }

    /** 拉起中：面板几何、进度 0（跟手） */
    fun showHostPullPanel(halfH: Int, inverted: Boolean) {
        try { vdGlass.showPullPanel(halfH, inverted) } catch (t: Throwable) { ErrorLog.err("VD", "拉起面板失败", t) }
    }

    fun hidePillDirect() { /* 单容器形变，胶囊→面板无需显式隐藏 */ }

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

    /** 宿主面板动画收回后落胶囊（服务层 disengage 用；不做瞬时跳变） */
    fun collapseHostPanel(pillW: Int, pillH: Int) {
        try { vdGlass.collapseToPill(pillW, pillH) } catch (t: Throwable) {
            ErrorLog.err("VD", "宿主面板收回失败", t)
            try { vdGlass.showPill(pillW, pillH) } catch (_: Throwable) {}
        }
    }

    /** 宿主面板（VD 玻璃控件，展开动画） */
    fun showHostPanel(halfH: Int, inverted: Boolean) {
        try {
            halfHpx = halfH
            vdGlass.showPanel(halfH, inverted)
            ErrorLog.log("VD", "宿主面板显示（halfH=" + halfH + " inverted=" + inverted + "）")
        } catch (t: Throwable) { ErrorLog.err("VD", "宿主面板显示失败", t) }
    }

    fun hideHostUi() {
        try { vdGlass.hide() } catch (_: Throwable) {}
        removeHostIntercept()
    }

    /** UI 状态探针 */
    fun uiState(): String {
        return "glass[mode=" + vdGlass.mode + " vis=" + (vdGlass.visibility == View.VISIBLE) +
            " a=" + String.format("%.2f", vdGlass.alpha) + " " + vdGlass.width + "x" + vdGlass.height +
            " shown=" + vdGlass.isShown + "] mirror[" + (mirror.visibility == View.VISIBLE) + "]"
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
            // ARMED：下拉进行中 → 全程路由玻璃控件（手指可越过胶囊区域，跟手到底）
            if (svc.isArmed() && svc.isPulling()) {
                return vdGlass.dispatchTouchEvent(ev)
            }
            // ARMED：胶囊区触摸交玻璃控件（下拉展开手势）；解除后 600ms 冷却期不路由
            if (svc.isArmed() && !svc.isPillRouteBlocked()) {
                if (vdGlass.hitPill(ev.rawX, ev.rawY, 24f)) {
                    return vdGlass.dispatchTouchEvent(ev)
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
