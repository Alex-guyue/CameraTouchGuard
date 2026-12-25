package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import com.cameratouchguard.app.R
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.random.Random

/** 下拉跟手目标（玻璃面板控件与悬浮窗 DynamicIslandView 共用最小接口） */
interface PullTarget {
    fun setPullProgress(p: Float)
    fun expand()
    fun collapse(onEnd: (() -> Unit)? = null)
}

/**
 * 玻璃面板控件 v29（2026-12-19 视觉定稿移植，虚拟屏专用）。
 *
 * 单一管线，无废稿路径：
 *   CPU 渐进模糊底图(GuardService.bakeGlassBlur, GlassCore 渐进模糊场 r 26→0 线性)
 *   → GPU 单遍 AGSL v2：斯涅尔折射色散(IOR 0.85/1.0/1.15, 沿法线向内采样=同心构造成立)
 *     + 亮度补偿(×1.08+0.024, 修色散区发暗) + TIR 白亮边 + 双半径圆角 SDF 蒙版
 *   → alpha 恒 1（渐隐=模糊度本身，禁透明度 hack）。
 *
 * 可调 uniform：edgeBandPx(30) / lensDepthPx(140) / cornerRadiusPx / screenCornerPx(实测注入)。
 * 专用日志：adb logcat -s GlassPanel。
 */
class GlassPanelView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        private const val TAG = "GlassPanel"

        // v0.2.8o 描边线框开关：false=只保留着色器衍射/TIR 边缘（当前生效），true=恢复三重描边线框
        private const val EDGE_STROKE_ENABLED = false

        // AGSL v2：与 scripts/glass_liquid_lens_v2.agsl 同一物理模型（向内采样版）
        // v0.2.6 双层架构（用户定案）：uBlur=磨砂层（1/4采样烘焙，剖面26→0），uRaw=原样拷贝层
        // （每帧新鲜的镜像引用）。融合进色散管线：fm 按面板空间 k 计算（视图可能是胶囊，
        // 不能按自身高度），RGB 色散偏移各自采样两层混合结果 → 色散全高连续、无色带断崖
        private const val SHADER_AGSL = """
uniform shader uBlur;
uniform shader uRaw;
uniform float2 uSize;
uniform float uInv;
uniform float uScreenR;
uniform float uCornerR;
uniform float uBand;
uniform float uDepth;
uniform float uKB;
uniform float uKS;
uniform float uSwap;

float sdPanel(float2 p, float w, float h) {
    float2 q = uInv > 0.5 ? float2(p.x, h - 1.0 - p.y) : p;
    float2 hp = float2(w, h) * 0.5;
    float2 uv = q - hp;
    float rr = mix(uCornerR, uScreenR, (q.y + 1.0) / h);
    float2 cr = float2(rr);
    float2 dv = abs(uv) - (hp - cr);
    return length(max(dv, float2(0.0))) + min(max(dv.x, dv.y), 0.0) - rr;
}

// 原样层采样（含通道校色：GPU 路径位图未做字节序纠正，与镜像 ImageView colorFilter 同源）
half3 rawAt(float2 p) {
    half3 c = uRaw.eval(p).rgb;
    return uSwap > 0.5 ? half3(c.b, c.r, c.g) : c;
}

half4 main(float2 p) {
    float w = max(uSize.x, 1.0);
    float h = max(uSize.y, 1.0);
    float k = uKB + (p.y / h) * uKS;
    float d = sdPanel(p, w, h);
    float dist_in = max(-d, 0.0);
    float e = 1.0;
    float2 g = float2(
        sdPanel(p + float2(e, 0.0), w, h) - sdPanel(p - float2(e, 0.0), w, h),
        sdPanel(p + float2(0.0, e), w, h) - sdPanel(p - float2(0.0, e), w, h));
    float2 n = normalize(g + float2(1e-6));
    float t = clamp(1.0 - dist_in / max(uBand, 1.0), 0.0, 1.0);
    float thick = pow(t * t * (3.0 - 2.0 * t), 1.5);
    float2 base = n * (thick * uDepth * 0.35);
    float2 pr = clamp(p - base * 0.85, float2(0.0), uSize);
    float2 pg = clamp(p - base,        float2(0.0), uSize);
    float2 pb = clamp(p - base * 1.15, float2(0.0), uSize);
    // 双层融合：磨砂半径 6.9px→0px 段（面板 k 0.46→0.499）混入原样层（同帧源无时间差），
    // 模糊/清晰分界=BLUR_END(0.50)，其下全为原样层
    float fm = 1.0 - smoothstep(0.46, 0.499, k);
    half3 col = half3(mix(rawAt(pr).r, uBlur.eval(pr).r, fm),
                      mix(rawAt(pg).g, uBlur.eval(pg).g, fm),
                      mix(rawAt(pb).b, uBlur.eval(pb).b, fm));
    col = col * 1.08 + 0.024;
    half3 bg = mix(rawAt(p), uBlur.eval(p).rgb, fm);
    float edgeIn = clamp(dist_in / max(uBand, 1.0), 0.0, 1.0);
    half3 glass = mix(col, bg, edgeIn);
    float rim = exp(-pow(dist_in - 1.5, 2.0) / 4.0) * 0.55
              + exp(-pow(dist_in - 6.0, 2.0) / 40.0) * 0.28;
    glass = mix(glass, half3(1.0), rim);
    float corner = 1.0 - smoothstep(-1.5, 1.5, d);
    return half4(glass, corner);
}
"""
    }

    private val dp = context.resources.displayMetrics.density
    private val screenW = context.resources.displayMetrics.widthPixels
    private val screenH = context.resources.displayMetrics.heightPixels

    // ---- 可调参数（定稿默认，uniform 直通） ----
    var edgeBandPx = 30f
    var lensDepthPx = 140f
    var cornerRadiusPx = 34f * dp

    /** 手机物理屏幕圆角（px）。v0.2.8d 写死 108px；setScreenCornerPx 保留兼容但不再被调用 */
    // v0.2.8d 用户定案：写死本机估算值（原式 7/25.4*xdpi≈107.99981，取整 108），
    // 不再运行时估算/注入——动态值与面板内部圆角不同心（四角 1~3px 偏差）
    var screenCornerPx = 108f
        private set
    fun setScreenCornerPx(px: Float) {
        if (px <= 0) return
        screenCornerPx = px
        Log.i(TAG, "屏幕圆角注入=${px}px")
        glassView.invalidate()
    }

    // ---- 状态 ----
    var mode = 0; private set            // 0 隐藏 / 1 胶囊 / 2 面板
    var progress = 0f; private set
    private var pillW = (230 * dp).toInt()
    private var pillH = (56 * dp).toInt()
    private var halfH = 0
    private var inverted = false
    private var animator: ValueAnimator? = null

    // ---- 渐进模糊底图（GuardService 烘焙，全面板裁剪，清晰度渐变烘进位图） ----
    private var blurBmp: Bitmap? = null
    private var blurBaseH = 0
    private var blurArrive = 0
    fun setBlurFrame(b: Bitmap, baseH: Int) {
        blurBmp = b
        blurBaseH = baseH
        blurArrive++
        if (blurArrive == 1 || blurArrive % 300 == 0) {
            Log.i(TAG, "模糊底图到达#$blurArrive ${b.width}x${b.height} baseH=$baseH")
        }
        glassView.invalidate()
    }

    /** 原样拷贝层（每帧新鲜的镜像位图引用，零拷贝）：磨砂层之下铺底，
     *  着色器在磨砂半径趋零段混入——两层同帧同源，承担过渡带以下的清晰内容与色散 */
    @Volatile private var rawBmp: Bitmap? = null
    fun setRawFrame(b: Bitmap) {
        rawBmp = b
        glassView.invalidate()
    }

    /** 通道校色透传（GPU 路径硬件位图未经字节序纠正，着色器 rawAt 按 uSwap 翻转） */
    @Volatile private var rawSwap = false
    fun setSwap(on: Boolean) {
        rawSwap = on
        glassView.invalidate()
    }

    // ---- v0.2.8 提帧率：着色器/矩阵按位图引用缓存，绘制路径零分配 ----
    // 原先每帧 new 2 个 BitmapShader + 2 个 Matrix（120Hz 下 ~480 次分配/秒 + GPU shader 重绑）
    private var blurShader: android.graphics.BitmapShader? = null
    private var blurShaderKey: Bitmap? = null
    private var rawShader: android.graphics.BitmapShader? = null
    private var rawShaderKey: Bitmap? = null
    private val mxBlur = android.graphics.Matrix()
    private val mxRaw = android.graphics.Matrix()

    private val shader: RuntimeShader? = if (Build.VERSION.SDK_INT >= 33) {
        try {
            RuntimeShader(SHADER_AGSL.trimIndent()).also {
                Log.i(TAG, "AGSL v2 编译成功（斯涅尔色散+渐进模糊场+TIR亮边）")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "AGSL 编译失败→无玻璃直显", t)
            null
        }
    } else {
        Log.w(TAG, "API<33 无 AGSL")
        null
    }

    private val glassView = object : View(context) {
        private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).also {
            val cm = android.graphics.ColorMatrix()
            cm.setSaturation(1.2f)
            it.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
        }
        private val loc = IntArray(2)
        private var drawTick = 0L
        private var frameCount = 0L
        private var fpsLast = 0L
        // v0.2.8k 日志补盲：早退分支静默曾是 halfH=0 胶囊无模糊 bug 潜伏数周的根源——
        // 限频输出早退原因（每 500 次一条），确保渲染门控状态在 logcat 可见
        private var earlySkipN = 0L

        private fun logEarlySkip(reason: String) {
            earlySkipN++
            if (earlySkipN % 500 == 1L) {
                Log.w(TAG, "玻璃早退#$earlySkipN 原因=$reason halfH=$halfH blur=${blurBmp != null} raw=${rawBmp != null} mode=$mode")
            }
        }

        override fun onDraw(canvas: Canvas) {
            val t0 = SystemClock.elapsedRealtime()
            // v29 修复组件闪屏：跳帧节流在"什么都不画"的帧会露出底层锐利镜像，
            // 与玻璃帧交替=组件闪烁；v29 着色器开销低(~12次SDF+5次采样)，每帧全绘
            val gw = width; val gh = height
            if (gw <= 0 || gh <= 0) return
            if (gw != glassCurW || gh != glassCurH) {
                post { requestLayout() }
                // v0.2.8c 布局不变则系统不会主动重绘——必须排一帧动画重绘，否则模糊到位后
                // 停在早退分支，胶囊永不渲染（触摸才会触发下一次 invalidate 的根因之一）
                logEarlySkip("几何不匹配 gw=$gw glassCurW=$glassCurW gh=$gh glassCurH=$glassCurH")
                postInvalidateOnAnimation()
                return
            }
            val blur = blurBmp
            val raw = rawBmp
            val rs = shader
            if (blur == null || blur.isRecycled || blurBaseH <= 0 || rs == null) {
                // v0.2.8j 首帧行为：模糊底图未到达时画暗色磨砂底，不再透出锐利镜像
                //（玻璃视图已 clipToOutline，画布自动裁剪成胶囊/面板形体）
                if (raw != null && !raw.isRecycled && halfH > 0) {
                    canvas.drawColor(0x8C101318.toInt())
                }
                logEarlySkip(if (rs == null) "无AGSL着色器" else "模糊底图未到达")
                return
            }
            if (raw == null || raw.isRecycled || halfH <= 0) {
                logEarlySkip(if (halfH <= 0) "halfH=$halfH(未初始化!)" else "raw缺失")
                return
            }
            try {
                // uBlur：磨砂图（覆盖 screenY ∈ mapTop..mapTop+blurBaseH，宽=全屏）
                // BitmapShader 局部矩阵是"位图→画布"方向（采样取 M⁻¹）：
                // 底图像素 u ↔ 屏幕 (loc + p)·(bw/screenW) ⇒ M = scale(screenW/bw) · translate(-loc.x, mapTop-loc.y)
                // v0.2.5.3 曾误写正方向 scale(bw/screenW)：渲染被缩半挤在左上角（用户截图实证），本次修正
                getLocationOnScreen(loc)
                val bw = blur.width.toFloat(); val bh = blur.height.toFloat()
                val mapTop = if (inverted) screenH - blurBaseH else 0
                if (blurShaderKey !== blur) {
                    blurShader = android.graphics.BitmapShader(blur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    blurShaderKey = blur
                }
                val bsBlur = blurShader!!
                mxBlur.reset()
                mxBlur.setScale(screenW / bw, blurBaseH / bh)
                mxBlur.postTranslate(-loc[0].toFloat(), (mapTop - loc[1]).toFloat())
                bsBlur.setLocalMatrix(mxBlur)
                rs.setInputBuffer("uBlur", bsBlur)
                // uRaw：原样拷贝层=全屏镜像 1:1（每帧新鲜，零拷贝）；硬件位图引用每帧变化→shader 仅换引用
                if (rawShaderKey !== raw) {
                    rawShader = android.graphics.BitmapShader(raw, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    rawShaderKey = raw
                }
                val bsRaw = rawShader!!
                mxRaw.reset()
                mxRaw.setTranslate(-loc[0].toFloat(), -loc[1].toFloat())
                bsRaw.setLocalMatrix(mxRaw)
                rs.setInputBuffer("uRaw", bsRaw)
                // 过渡带用面板空间 k（视图可能是胶囊/子区域，不能按自身高度算，否则会误切）
                val panelTop = if (inverted) screenH - halfH else 0
                rs.setFloatUniform("uKB", (loc[1] - panelTop) / halfH.toFloat())
                rs.setFloatUniform("uKS", gh / halfH.toFloat())
                rs.setFloatUniform("uSwap", if (rawSwap) 1f else 0f)
                val gwv = gw.toFloat(); val ghv = gh.toFloat()
                rs.setFloatUniform("uSize", gwv, ghv)
                rs.setFloatUniform("uInv", if (inverted) 1f else 0f)
                // v0.2.8o 圆角取向修正（此前与裁剪路径接反=四角1~3px分层根因）：
                // sdPanel 在 q.y=0 端用 uCornerR（uInv 翻转后 q.y=0 恒为近屏端）→
                // 近屏端应喂屏幕物理圆角 glassCurTopR(108)，远端喂玻璃圆角 glassCurR(86)。
                // 回滚：两行还原为 (uScreenR=glassCurTopR, uCornerR=glassCurR)。
                rs.setFloatUniform("uScreenR", glassCurR)
                rs.setFloatUniform("uCornerR", glassCurTopR)
                rs.setFloatUniform("uBand", edgeBandPx)
                rs.setFloatUniform("uDepth", lensDepthPx)
                glassPaint.shader = rs
                canvas.drawRect(0f, 0f, gwv, ghv, glassPaint)
                val dt = SystemClock.elapsedRealtime() - t0
                if (dt > 16) Log.w(TAG, "玻璃 GPU 绘制耗时 ${dt}ms")
                frameCount++
                val now = SystemClock.elapsedRealtime()
                if (fpsLast == 0L) fpsLast = now
                else if (now - fpsLast >= 5000) {
                    Log.i(TAG, "帧率 " + (frameCount * 1000 / (now - fpsLast)) + "fps")
                    fpsLast = now; frameCount = 0
                }
            } catch (t: Throwable) {
                Log.e(TAG, "玻璃绘制失败", t)
            }
        }
    }

    private val overlayView = OverlayView(context)

    init {
        glassView.clipToOutline = true
        glassView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (glassCurW <= 0 || glassCurH <= 0) {
                    return outline.setRect(0, 0, view.width, view.height)
                }
                outline.setPath(buildOutline(0f, 0f, glassCurW.toFloat(), glassCurH.toFloat(),
                    glassCurR, glassCurTopR, progress < 0.5f))
            }
        }
        clipChildren = false
        addView(glassView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        addView(overlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        visibility = View.GONE
        Log.i(TAG, "GlassPanelView v29 初始化：band=$edgeBandPx depth=$lensDepthPx screenR=$screenCornerPx")
    }

    // ---- 模式 API（服务层调用，接口与 v28 完全一致） ----

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        mode = 1
        pillW = pw; pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        // v0.2.8k 关键修复（胶囊永无模糊的真凶）：halfH 只在 showPullPanel 里赋值，
        // 全新会话的胶囊 halfH=0 → onDraw 在 `halfH<=0` 早退，玻璃永远不绘制，
        // 胶囊区域露出锐利镜像；触摸触发下拉后 halfH 才被赋值 → "模糊要摸一下才出现"。
        // 胶囊也要有面板空间 k：默认半屏高度（与面板 showPullPanel 的值一致）。
        if (halfH <= 0) halfH = screenH / 2
        applyGeometry()
        visibility = View.VISIBLE
        alpha = 1f
        Log.i(TAG, "胶囊模式 ${pw}x$ph inverted=$inverted")
    }

    fun showPullPanel(halfHeight: Int, inv: Boolean) {
        animator?.cancel()
        mode = 2
        halfH = halfHeight
        inverted = inv
        progress = 0f
        applyGeometry()
        visibility = View.VISIBLE
        alpha = 1f
        Log.i(TAG, "面板几何 halfH=$halfHeight inverted=$inv")
    }

    fun showPanel(halfHeight: Int, inv: Boolean) {
        showPullPanel(halfHeight, inv)
        expand()
    }

    fun hide() {
        animator?.cancel()
        mode = 0
        visibility = View.GONE
        Log.i(TAG, "隐藏")
    }

    override fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgress(p.coerceIn(0f, 1f))
    }

    override fun expand() {
        animateTo(1f, 430L, null, android.view.animation.OvershootInterpolator(1.1f))
    }

    override fun collapse(onEnd: (() -> Unit)?) {
        animateTo(0f, 360L, onEnd, android.view.animation.OvershootInterpolator(1.35f))
    }

    fun collapseToPill(pw: Int, ph: Int) {
        collapse {
            if (mode != 0) showPill(pw, ph)
        }
    }

    private fun animateTo(target: Float, duration: Long, onEnd: (() -> Unit)? = null,
                          interp: android.animation.TimeInterpolator? = null) {
        animator?.cancel()
        val a = ValueAnimator.ofFloat(progress, target).apply {
            this.duration = duration
            this.interpolator = interp ?: android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { setProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var fired = false
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!fired) { fired = true; onEnd?.invoke() }
                }
            })
        }
        animator = a
        a.start()
    }

    private fun setProgress(p: Float) {
        progress = p
        applyGeometry()
    }

    private fun applyGeometry() {
        val p = progress
        val gw = ((pillW + (screenW - pillW) * p).toInt()).coerceAtMost(screenW)
        val gh = (pillH + (Math.max(halfH, pillH) - pillH) * p).toInt()
        // 分段半径：胶囊段(p<0.5)端帽=gh/2；展开段 morph 到玻璃圆角/屏幕物理圆角
        val gh05 = pillH + (Math.max(halfH, pillH) - pillH) * 0.5f
        val rMid = gh05 / 2f
        val rEff: Float
        val rTop: Float
        if (p < 0.5f) {
            rEff = gh / 2f
            rTop = rEff
        } else {
            val t = (p - 0.5f) * 2f
            rEff = rMid + (cornerRadiusPx - rMid) * t
            rTop = rMid + (screenCornerPx - rMid) * t
        }
        glassCurW = gw; glassCurH = gh; glassCurR = rEff; glassCurTopR = rTop
        glassView.invalidateOutline()
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = gh
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        val gGravity = Gravity.CENTER_HORIZONTAL or (if (inverted) Gravity.BOTTOM else Gravity.TOP)
        val glp = glassView.layoutParams
        if (glp == null || glp.width != gw || glp.height != gh) {
            glassView.layoutParams = LayoutParams(gw, gh, gGravity)
        }
        val olp = overlayView.layoutParams
        if (olp == null || olp.width != gw || olp.height != gh) {
            overlayView.layoutParams = LayoutParams(gw, gh, gGravity)
        }
        invalidate()
        overlayView.invalidate()
    }
    private var glassCurW = 0
    private var glassCurH = 0
    private var glassCurR = 0f
    private var glassCurTopR = 0f

    /** 触点是否落在胶囊形体内（±padDp 容差） */
    fun hitPill(x: Float, y: Float, padDp: Float): Boolean {
        val pad = padDp * dp
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val cx = loc[0] + width / 2f
        val y0 = loc[1].toFloat()
        val half = pillW / 2f + pad
        val bodyH = if (mode == 2) pillH.toFloat() else height.toFloat()
        return x >= cx - half && x <= cx + half && y >= y0 - pad && y <= y0 + bodyH + pad
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (mode == 2) return true
        return hitPill(e.rawX, e.rawY, 0f)
    }

    /** 轮廓路径：近屏端两角=屏幕物理圆角，远端两角=玻璃圆角；胶囊段全圆角 */
    private fun buildOutline(x0: Float, y0: Float, w: Float, h: Float, rBottom: Float, rTop: Float, capsule: Boolean): Path {
        val p = Path()
        val rect = RectF(x0, y0, x0 + w, y0 + h)
        if (capsule) {
            val r = rBottom.coerceIn(0f, Math.min(w, h) / 2f)
            p.addRoundRect(rect, r, r, Path.Direction.CW)
        } else {
            val halfMin = Math.min(w, h) / 2f
            val rt = rTop.coerceIn(0f, halfMin)
            val rb = rBottom.coerceIn(0f, halfMin)
            val radii = if (!inverted) {
                floatArrayOf(rt, rt, rt, rt, rb, rb, rb, rb)
            } else {
                floatArrayOf(rb, rb, rb, rb, rt, rt, rt, rt)
            }
            p.addRoundRect(rect, radii, Path.Direction.CW)
        }
        return p
    }

    /** 描边/噪点/文字/退出条（不参与模糊） */
    private inner class OverlayView(ctx: Context) : View(ctx) {
        private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 13 }
        private val edgeLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = 0x59FFFFFF
        }
        private val edgeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4f * dp; color = 0x1FFFFFFF
        }
        private val edgeDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.5f * dp; color = 0x1F000000
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; typeface = Typeface.SANS_SERIF; textSize = 14f * dp
            textAlign = Paint.Align.CENTER
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 20f * dp; textAlign = Paint.Align.CENTER
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt(); typeface = Typeface.SANS_SERIF
            textSize = 12f * dp; textAlign = Paint.Align.CENTER
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x48FFFFFF }
        private var noiseReady = false

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || mode == 0) return
            if (width != glassCurW || height != glassCurH) {
                post { requestLayout() }
                return
            }
            canvas.save()
            canvas.clipPath(buildOutline(0f, 0f, w, h, glassCurR, glassCurTopR, progress < 0.5f))
            if (!noiseReady) { noisePaint.shader = makeNoise(); noiseReady = true }
            canvas.drawRect(0f, 0f, w, h, noisePaint)
            // v0.2.8o 用户定案：暂禁描边线框（与色散边缘圆角不同心产生"分层"观感），
            // 只保留着色器的衍射/TIR 亮边。代码保留——EDGE_STROKE_ENABLED 改 true 即回滚。
            if (EDGE_STROKE_ENABLED) {
                val caps = progress < 0.5f
                val dG = edgeGlowPaint.strokeWidth * 0.5f
                canvas.drawPath(buildOutline(dG, dG, w - 2f * dG, h - 2f * dG,
                    Math.max(0f, glassCurR - dG), Math.max(0f, glassCurTopR - dG), caps), edgeGlowPaint)
                val dD = edgeDarkPaint.strokeWidth * 0.5f
                canvas.drawPath(buildOutline(dD, dD, w - 2f * dD, h - 2f * dD,
                    Math.max(0f, glassCurR - dD), Math.max(0f, glassCurTopR - dD), caps), edgeDarkPaint)
                val dL = edgeLightPaint.strokeWidth * 0.5f
                canvas.drawPath(buildOutline(dL, dL, w - 2f * dL, h - 2f * dL,
                    Math.max(0f, glassCurR - dL), Math.max(0f, glassCurTopR - dL), caps), edgeLightPaint)
            }
            if (mode == 1) {
                canvas.drawText(context.getString(R.string.island_pill_text), w / 2f, h - 7f * dp, pillPaint)
                canvas.restore()
                return
            }
            val a = ((progress - 0.35f) / 0.4f).coerceIn(0f, 1f)
            if (a > 0f) {
                val plateau = pillH.toFloat()
                val titleY: Float; val subY: Float
                if (!inverted) { titleY = plateau * 0.40f; subY = plateau * 0.74f }
                else { titleY = h - plateau * 0.40f; subY = h - plateau * 0.74f }
                canvas.saveLayerAlpha(0f, 0f, w, h, (255f * a).toInt())
                canvas.drawText(context.getString(R.string.island_expanded_title), w / 2f, titleY, titlePaint)
                canvas.drawText(context.getString(R.string.island_expanded_sub), w / 2f, subY, subPaint)
                canvas.restore()
            }
            val barW = 64f * dp; val barH = 4f * dp
            val barY = if (!inverted) h - 7f * dp else 7f * dp
            canvas.drawRoundRect(RectF(w / 2f - barW / 2f, barY - barH / 2f, w / 2f + barW / 2f, barY + barH / 2f),
                barH / 2f, barH / 2f, barPaint)
            canvas.restore()
        }

        private fun makeNoise(): Shader {
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val rnd = Random(7)
            for (y in 0 until 96) for (x in 0 until 96) {
                val v = 128 + rnd.nextInt(64) - 32
                bmp.setPixel(x, y, Color.argb(255, v, v, v))
            }
            return android.graphics.BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }
}
