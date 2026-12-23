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

    lateinit var vdGlass: GlassPanelView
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
        // ===== VD 玻璃面板 v29（CPU 渐进模糊场 + AGSL 斯涅尔色散，视觉定稿 2026-12-19）=====
        vdGlass = GlassPanelView(this).also {
            it.visibility = View.GONE
            it.elevation = 8 * resources.displayMetrics.density
            root.addView(it, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 0,
                Gravity.TOP))
        }
        setContentView(root)
        instance = this
        // v0.2.8d 用户定案：屏幕圆角不再运行时估算/注入（三级探测曾输出"来源=none→估算值"，
        // 动态值与面板内部圆角不同心 1~3px）——直接写死估算值 108px，见 GlassPanelView.screenCornerPx
        android.util.Log.i("GlassPanel", "屏幕圆角=写死108px（用户定案，不做运行时估算）")
        registerBackExit()
    }

    /** v0.2.8i 关键修复：targetSdk>=33 且系统走预测性返回时 onBackPressed 永不触发——
     *  返回键退出虚拟屏的逻辑必须注册 OnBackInvokedCallback（API 33+），双通道兜底 */
    private var backExitHandled = false
    private fun handleUserBackExit() {
        if (backExitHandled) return
        backExitHandled = true
        try { if (GuardService.instance != null) GuardService.instance?.onUserExitVd() } catch (_: Throwable) {}
        try { finish() } catch (_: Throwable) {}
    }

    private var backCb: android.window.OnBackInvokedCallback? = null

    private fun registerBackExit() {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            try {
                // v0.2.8j 预测性返回动画：OnBackAnimationCallback 拿到手势进度，
                // 活动被系统收缩的同时叠一层"松手归还相机到主屏"提示（透明度跟随进度）
                val cb = object : android.window.OnBackInvokedCallback,
                    android.window.OnBackAnimationCallback {
                    override fun onBackStarted(backEvent: android.window.BackEvent) {
                        setBackHintProgress(0f)
                    }
                    override fun onBackProgressed(backEvent: android.window.BackEvent) {
                        setBackHintProgress(backEvent.progress)
                    }
                    override fun onBackInvoked() { handleUserBackExit() }
                    override fun onBackCancelled() { setBackHintProgress(-1f) }
                }
                backCb = cb
                onBackInvokedDispatcher?.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
                // v0.2.8k 日志补盲：注册结果必须可见——否则"回调没armed"这种静默故障无法排查
                android.util.Log.i("GlassPanel", "预测性返回回调已注册(API34+动画进度)")
            } catch (t: Throwable) {
                android.util.Log.w("GlassPanel", "预测性返回注册失败: " + t.message)
            }
        } else if (android.os.Build.VERSION.SDK_INT == 33) {
            try {
                val cb = android.window.OnBackInvokedCallback { handleUserBackExit() }
                backCb = cb
                onBackInvokedDispatcher?.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
                android.util.Log.i("GlassPanel", "返回回调已注册(API33 无动画进度)")
            } catch (_: Throwable) {}
        }
    }

    /** 返回手势提示层（图标+文案，明示"继续滑动=相机归还主屏"） */
    private var backHint: android.view.View? = null

    private fun ensureBackHint() {
        if (backHint != null) return
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(28 * dp.toInt(), 24 * dp.toInt(), 28 * dp.toInt(), 24 * dp.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xCC14161A.toInt())
                cornerRadius = 22 * dp
            }
            addView(android.widget.ImageView(this@VDGuardActivity).apply {
                setImageResource(android.R.drawable.ic_menu_camera)
                colorFilter = android.graphics.PorterDuffColorFilter(
                    0xFFFFFFFF.toInt(), android.graphics.PorterDuff.Mode.SRC_ATOP)
                val lp = android.widget.LinearLayout.LayoutParams(56 * dp.toInt(), 56 * dp.toInt())
                lp.gravity = android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = lp
            })
            addView(android.widget.TextView(this@VDGuardActivity).apply {
                text = "松手 · 相机归还主屏"
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = 12 * dp.toInt()
                layoutParams = lp
            })
            addView(android.widget.TextView(this@VDGuardActivity).apply {
                text = "继续滑动完成返回"
                setTextColor(0xB3FFFFFF.toInt())
                textSize = 12f
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = 4 * dp.toInt()
                layoutParams = lp
            })
        }
        val layer = android.widget.FrameLayout(this).apply {
            isClickable = false
            isFocusable = false
            visibility = android.view.View.GONE
            addView(box, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER))
        }
        backHint = layer
        rootLayout.addView(layer, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        layer.elevation = 40 * dp
    }

    /** p∈0..1 跟随手势；-1=取消隐藏 */
    private fun setBackHintProgress(p: Float) {
        try {
            if (p < 0f) { backHint?.visibility = android.view.View.GONE; return }
            ensureBackHint()
            val v = backHint ?: return
            v.alpha = (0.25f + 0.75f * p).coerceIn(0f, 1f)
            v.scaleX = 0.86f + 0.14f * p
            v.scaleY = 0.86f + 0.14f * p
            v.visibility = android.view.View.VISIBLE
        } catch (_: Throwable) {}
    }

    private fun unregisterBackExit() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val cb = backCb
            backCb = null
            try { cb?.let { onBackInvokedDispatcher?.unregisterOnBackInvokedCallback(it) } } catch (_: Throwable) {}
        }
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

    /** v0.2.7 GPU 路径：硬件位图不经 uiBuf 软件拷贝，通道校色改由镜像 ImageView colorFilter 承担 */
    fun setMirrorSwizzle(on: Boolean) {
        try {
            mirror.colorFilter = if (on) android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix(floatArrayOf(
                    0f, 0f, 1f, 0f, 0f,
                    1f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f))
            ) else null
        } catch (_: Throwable) {}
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

    /** v0.2.8c 用户主动退出（返回手势/返回键；拉入后台多任务不算）：
     *  先杀虚拟屏内应用（防"退出很久之后闪入相机"）+ 拆会话，再转 APP 主界面 */
    override fun onBackPressed() {
        try {
            if (GuardService.instance != null) GuardService.instance?.onUserExitVd()
        } catch (_: Throwable) {}
        super.onBackPressed()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        unregisterBackExit()
        super.onDestroy()
    }

    fun finishVd() {
        finish()
    }
}
