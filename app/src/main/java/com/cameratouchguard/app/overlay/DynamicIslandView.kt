package com.cameratouchguard.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RuntimeShader
import com.cameratouchguard.app.ErrorLog
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import com.cameratouchguard.app.R

/**
 * "流体云"容器（自实现灵动岛）——两层子视图，几何完全同源（单一 progress 字段）：
 *
 *  1. body —— 胶囊(收起态) / 展开面板：
 *     - 帽区（顶部 1/3）：半透明着色（磨砂感），从 y=0 起画 => 顶部永远紧贴屏幕边框，
 *       即使设备禁用了跨窗口模糊也保证面板形态完整
 *     - 主体区（接缝以下 2/3）：完全不透明（"对接不透明滑块"）
 *  2. text —— 展开标题/副标题（主体上缘，不在模糊区）
 *
 * 磨砂玻璃（Twitter/X 顶栏式）由独立模糊窗口（BlurCapView + FLAG_BLUR_BEHIND）实现，
 * 位于本窗口之下、恰好覆盖帽区；本容器通过 onProgressChange 同步其淡入淡出。
 *
 * 动画：展开/收起 = 胶囊⇄面板形变，贝塞尔缓动；出现/消失 = 缩放 + 渐入渐出。
 */
class DynamicIslandView(context: Context) : FrameLayout(context), com.cameratouchguard.app.guard.PullTarget {

    private val body = BodyView(context)
    private val text = TextViewLayer(context)

    private var blurAmount = 0.72f
    private var bottomAnchored = false

    /** 展开进度：0=胶囊，1=全幅面板 */
    var progress = 0f
        private set

    private var animator: ValueAnimator? = null

    private val expandEase = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val collapseEase = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    private val breathAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener {
            body.breath = 0.5f + 0.5f * (it.animatedValue as Float)
            if (progress < 0.05f) body.invalidate()
        }
    }

    init {
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** 滑块"模糊程度"（0~1）：驱动顶部亚克力模糊强度、染色浓度与胶囊磨砂感 */
    fun setBlurAmount(v: Float) {
        blurAmount = v.coerceIn(0f, 1f)
        body.blurAmount = blurAmount
        invalidate()
    }

    fun setBottomAnchored(v: Boolean) {
        bottomAnchored = v
        body.bottomAnchored = v
        text.bottomAnchored = v
        invalidate()
    }

    /** 胶囊（磨砂）整体着色系数：胶囊态半透明让模糊透出；面板主体不透明=1 */
    fun setBodyAlphaScale(v: Float) {
        body.alphaScale = v.coerceIn(0.30f, 1f)
        invalidate()
    }

    /** 液态玻璃底图对：blurBmp=预烘焙"模糊渐变+染色"，rawBmp=原画面折射源（融合成一块玻璃） */
    fun setGlassBackdrop(blurBmp: android.graphics.Bitmap?, rawBmp: android.graphics.Bitmap?) {
        body.glassBackdrop = blurBmp
        body.rawGlass = rawBmp
        body.invalidate()
    }

    /** 底图是否已交付（面板+胶囊玻璃可用） */
    fun hasGlassBackdrop(): Boolean = body.glassBackdrop != null && body.rawGlass != null

    /** 合成器模糊模式：无底图但组合器在面板背后实时模糊 => 半透明拟态 */
    fun setCompositorMode(on: Boolean) {
        body.compositorMode = on
        body.invalidate()
    }

    /** 胶囊液态玻璃：全屏底图 + 胶囊窗口在屏幕中的原点（shader 按坐标采样） */
    fun setScreenGlass(bmp: android.graphics.Bitmap?, originX: Int, originY: Int, screenW: Int, screenH: Int) {
        body.screenGlass = bmp
        body.glassOriginX = originX
        body.glassOriginY = originY
        body.glassScreenW = screenW.coerceAtLeast(1)
        body.glassScreenH = screenH.coerceAtLeast(1)
        body.invalidate()
    }

    /** 胶囊圆角轮廓裁剪（配合 FLAG_BLUR_BEHIND：模糊区域跟随胶囊形状） */
    fun setRoundOutline(radiusPx: Int) {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx.toFloat())
            }
        }
        clipToOutline = true
    }

    /** 出现：放大缩小 + 渐入（attach 后起动画，避免首帧透出终态） */
    fun showFluid() {
        animate().cancel()
        alpha = 0f
        scaleX = 0.78f
        scaleY = 0.78f
        post {
            animate()
                .scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(220L)
                .setInterpolator(expandEase)
                .start()
        }
    }

    /** 消失：缩小 + 渐出 */
    fun hideFluid(onEnd: (() -> Unit)? = null) {
        animate().cancel()
        post {
            animate()
                .scaleX(0.78f).scaleY(0.78f).alpha(0f)
                .setDuration(200L)
                .setInterpolator(collapseEase)
                .withEndAction { onEnd?.invoke() }
                .start()
        }
    }

    fun onShownAsPill() {
        startBreath()
        invalidate()
    }

    /** 跟手拖动：直接设进度（无插值） */
    override fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgressInternal(p.coerceIn(0f, 1f))
    }

    override fun expand() {
        animateTo(1f, 320L, expandEase, null)
    }

    /** 收起形变（贝塞尔缓动），结束后回调 */
    override fun collapse(onEnd: (() -> Unit)?) {
        animateTo(0f, 280L, collapseEase, onEnd)
    }

    private fun animateTo(target: Float, duration: Long, ease: PathInterpolator, onEnd: (() -> Unit)?) {
        animator?.cancel()
        val from = progress
        val a = ValueAnimator.ofFloat(from, target).apply {
            this.duration = duration
            interpolator = ease
            addUpdateListener {
                setProgressInternal(it.animatedValue as Float)
            }
        }
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                onEnd?.invoke()
            }
        })
        animator = a
        a.start()
    }

    private fun setProgressInternal(p: Float) {
        progress = p.coerceIn(0f, 1f)
        body.setProgress(progress)
        text.setProgress(progress)
    }

    private fun startBreath() {
        if (!breathAnim.isRunning) breathAnim.start()
    }

    // ---------------- 公共几何 ----------------

    /**
     * 当前进度下的面板矩形（相对容器）。
     * p=0：胶囊（在自身窗口内垂直居中，不裁底）；p=1：全幅面板（紧贴窗口四边）。
     */
    internal fun panelRect(w: Int, h: Int, p: Float): RectF {
        val capsuleW = 230f * dp
        val capsuleH = 56f * dp
        val topMargin = 10f * dp
        val margin = ((h - capsuleH) / 2f).coerceIn(0f, topMargin)
        val capTop = if (bottomAnchored) h - capsuleH - margin else margin
        val capLeft = (w - capsuleW) / 2f
        val capRect = RectF(capLeft, capTop, capLeft + capsuleW, capTop + capsuleH)
        val panelRect = RectF(0f, 0f, w.toFloat(), h.toFloat())
        return RectF(
            lerp(capRect.left, panelRect.left, p),
            lerp(capRect.top, panelRect.top, p),
            lerp(capRect.right, panelRect.right, p),
            lerp(capRect.bottom, panelRect.bottom, p)
        )
    }

    private val dp get() = resources.displayMetrics.density

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    // ================= 主体（胶囊 / 帽区着色 / 不透明主体） =================

    internal inner class BodyView(ctx: Context) : View(ctx) {

        var blurAmount = 0.72f
        var bottomAnchored = false
        var alphaScale = 1f
        var breath = 0f

        /** 预烘焙模糊渐变+染色底图（不透明，垂直渐变由 shader 控制） */
        var glassBackdrop: android.graphics.Bitmap? = null

        /** 合成器模糊模式（无底图、组合器在窗口背后实时模糊） */
        var compositorMode = false

        /** 胶囊全屏底图（排除自身悬浮窗后的整屏采样源）+ 窗口原点/屏幕尺寸 */
        var screenGlass: android.graphics.Bitmap? = null
        var glassOriginX = 0
        var glassOriginY = 0
        var glassScreenW = 1
        var glassScreenH = 1

        /** 边缘折射源（原画面轻平滑） */
        var rawGlass: android.graphics.Bitmap? = null

        private var glassShader: RuntimeShader? = null

        private var glassLogged = false
        private var fallbackLogged = false

        /**
         * AGSL 融合液态玻璃（参考开源 Kyant0/AndroidLiquidGlass 的 SDF 折射方案）：
         * 整个面板是一条连续的玻璃——uBlur 为预烘焙"模糊渐变+染色"底图（顶部亚克力→底部无），
         * uRaw 为原画面（边缘折射源）；圆角矩形 SDF 距离场 -> 法线 -> 边缘向内折射采样
         * + RGB 色散 + Fresnel 边缘光 + 厚度暗环。
         * 垂直存在感在 shader 内做（uEdgeSideY/uPanelH）：顶部最实 -> 远端完全透明，中心无接缝。
         */
        private fun ensureGlassShader(): RuntimeShader? {
            glassShader?.let { return it }
            val agsl = """
uniform shader uBlur;
uniform shader uRaw;
uniform float2 uHalf;
uniform float2 uCenter;
uniform float4 uRadii;
uniform float uBand;
uniform float uOffset;
uniform float2 uTexOrigin;
uniform float2 uTexScale;
uniform float uEdgeSideY;
uniform float uPlateau;
uniform float uFade;
uniform float uPresence;
uniform float uEdgeA;

float sdBox(float2 c, float2 hSize, float4 rad) {
    float2 q = abs(c);
    float r = c.x > 0.0 ? (c.y > 0.0 ? rad.z : rad.y) : (c.y > 0.0 ? rad.w : rad.x);
    float2 d = q - (hSize - float2(r));
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0) - r;
}

half4 main(float2 fragCoord) {
    float2 c = fragCoord - uCenter;
    float eps = 1.5;
    float dx = sdBox(c + float2(eps, 0.0), uHalf, uRadii) - sdBox(c - float2(eps, 0.0), uHalf, uRadii);
    float dy = sdBox(c + float2(0.0, eps), uHalf, uRadii) - sdBox(c - float2(0.0, eps), uHalf, uRadii);
    float nlen = length(float2(dx, dy));
    float2 n = nlen > 0.0001 ? float2(dx, dy) / nlen : float2(0.0, 0.0);
    float u = clamp(1.0 - max(-sdBox(c, uHalf, uRadii), 0.0) / uBand, 0.0, 1.0);
    float w = pow(u, 3.0);
    float2 inward = -n * (uOffset * w);
    float2 uv = (fragCoord - uTexOrigin) * uTexScale;
    half4 base = uBlur.eval(uv + inward);
    half4 refr = uRaw.eval(uv + inward * 1.7);
    // 平台曲线（非线性）：完全不透明平台 uPlateau -> smoothstep 衰减带 uFade -> 完全透明
    float dist = abs(fragCoord.y - uEdgeSideY);
    float x = clamp((dist - uPlateau) / max(uFade, 1.0), 0.0, 1.0);
    float presence = 1.0 - x * x * (3.0 - 2.0 * x);
    float aFrost = presence * uPresence;
    float edge = w * uEdgeA;
    float mixK = clamp(edge + w * (1.0 - aFrost), 0.0, 1.0);
    half3 col = mix(base.rgb, refr.rgb, mixK);
    float fres = pow(u, 6.0);
    col = col * (1.0 - 0.08 * u * u) + half3(fres * 0.30);
    col = mix(col, half3(1.0), 0.02);
    float a = max(aFrost, edge * mix(0.30, 1.0, presence));
    return half4(col, a);
}
""".trimIndent()
            val sh = try {
                RuntimeShader(agsl)
            } catch (t: Throwable) {
                ErrorLog.err("Guard", "AGSL 液态玻璃着色器编译失败，回退拟态", t)
                null
            }
            glassShader = sh
            return sh
        }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        // 磨砂噪点纹理（惰性生成，固定种子保证纹理稳定）
        private var noiseShader: BitmapShader? = null
        private fun noise(): BitmapShader {
            var n = noiseShader
            if (n == null) {
                val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                val px = IntArray(96 * 96)
                val rnd = java.util.Random(7L)
                for (i in px.indices) {
                    px[i] = Color.argb(rnd.nextInt(16), 255, 255, 255)
                }
                bmp.setPixels(px, 0, 96, 0, 0, 96, 96)
                n = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                noiseShader = n
            }
            return n
        }

        fun setProgress(p: Float) = invalidate()

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = panelRect(w, h, progress)
            val dark = Color.argb(255, 24, 24, 28)
            val capH = r.height() / 3f

            if (progress < 0.5f) {
                // 胶囊（液态玻璃）：单一圆角胶囊，直接对全屏底图折射采样
                val radius = lerp(r.height() / 2f, 28f * dp, progress / 0.5f)
                val glow = (0.35f + 0.20f * breath) * alphaScale
                val sg = screenGlass
                val shPill = if (sg != null && !sg.isRecycled && canvas.isHardwareAccelerated) {
                    ensureGlassShader()
                } else {
                    null
                }
                if (sg != null && shPill != null) {
                    // 全屏底图映射：uv = (胶囊本地坐标 + 窗口原点) × (位图/全屏)
                    shPill.setFloatUniform("uTexOrigin", -glassOriginX.toFloat(), -glassOriginY.toFloat())
                    shPill.setFloatUniform("uTexScale", sg.width.toFloat() / glassScreenW.coerceAtLeast(1), sg.height.toFloat() / glassScreenH.coerceAtLeast(1))
                    shPill.setFloatUniform("uHalf", r.width() / 2f, r.height() / 2f)
                    shPill.setFloatUniform("uCenter", r.centerX(), r.centerY())
                    shPill.setFloatUniform("uRadii", radius, radius, radius, radius)
                    shPill.setFloatUniform("uBand", (0.6f * radius).coerceAtLeast(4f))
                    shPill.setFloatUniform("uOffset", 8f * dp)
                    // 胶囊整体均匀存在感：把"边缘参照"放到中心、把参照高度放大 10 倍
                    shPill.setFloatUniform("uEdgeSideY", r.centerY())
                    shPill.setFloatUniform("uPlateau", r.height() * 10f)
                    shPill.setFloatUniform("uFade", r.height() * 10f)
                    shPill.setFloatUniform("uPresence", 1.0f)
                    shPill.setFloatUniform("uEdgeA", 0.9f)
                    shPill.setInputShader("uBlur", BitmapShader(sg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                    shPill.setInputShader("uRaw", BitmapShader(sg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                    paint.shader = shPill
                    paint.color = Color.WHITE
                    canvas.drawRoundRect(r, radius, radius, paint)
                    paint.shader = null
                } else {
                    paint.shader = null
                    // 胶囊完全不透明（无底图回退同样不透明，只是没有真模糊内容）
                    paint.color = applyAlpha(dark, 1f)
                    canvas.drawRoundRect(r, radius, radius, paint)
                    // 磨砂颗粒（胶囊态，仅无底图回退）
                    paint.shader = noise()
                    paint.color = applyAlpha(Color.WHITE, 0.05f)
                    canvas.drawRoundRect(r, radius, radius, paint)
                    paint.shader = null
                }
                drawExitBar(canvas, r)
                if (glow > 0f) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f * dp
                    paint.color = applyAlpha(Color.argb(255, 120, 130, 150), glow * 0.5f)
                    canvas.drawRoundRect(r, radius, radius, paint)
                    paint.style = Paint.Style.FILL
                }
                return
            }

            // 展开态：一整块融合液态玻璃（顶部亚克力模糊 -> 向下渐变透明 + 边缘折射），无接缝
            val t = ((progress - 0.5f) / 0.5f).coerceIn(0f, 1f)
            val radiusFar = lerp(28f * dp, 34f * dp, t)   // 远端（靠屏幕中心一侧）圆角
            val radiusEdge = lerp(28f * dp, 0f, t)        // 屏幕边缘侧圆角 => 贴边框

            path.rewind()
            val radiiPanel = if (bottomAnchored) {
                floatArrayOf(radiusFar, radiusFar, radiusFar, radiusFar, radiusEdge, radiusEdge, radiusEdge, radiusEdge)
            } else {
                floatArrayOf(radiusEdge, radiusEdge, radiusEdge, radiusEdge, radiusFar, radiusFar, radiusFar, radiusFar)
            }
            path.addRoundRect(r, radiiPanel, Path.Direction.CW)
            val gb = glassBackdrop
            val rg = rawGlass
            val sh = if (gb != null && rg != null && !gb.isRecycled && !rg.isRecycled && canvas.isHardwareAccelerated) {
                ensureGlassShader()
            } else {
                null
            }
            if (gb != null && rg != null && sh != null) {
                sh.setFloatUniform("uHalf", r.width() / 2f, r.height() / 2f)
                sh.setFloatUniform("uCenter", r.centerX(), r.centerY())
                sh.setFloatUniform(
                    "uRadii",
                    if (bottomAnchored) radiusFar else radiusEdge,
                    if (bottomAnchored) radiusFar else radiusEdge,
                    if (bottomAnchored) radiusEdge else radiusFar,
                    if (bottomAnchored) radiusEdge else radiusFar
                )
                sh.setFloatUniform("uBand", (0.6f * radiusFar).coerceAtLeast(8f))
                sh.setFloatUniform("uOffset", 10f * dp)
                sh.setFloatUniform("uTexOrigin", r.left, r.top)
                sh.setFloatUniform("uTexScale", gb.width.toFloat() / r.width().coerceAtLeast(1f), gb.height.toFloat() / r.height().coerceAtLeast(1f))
                // 平台区高度=未展开胶囊高度(56dp)，衰减带同长（非线性 smoothstep）
                sh.setFloatUniform("uEdgeSideY", if (bottomAnchored) r.bottom else r.top)
                sh.setFloatUniform("uPlateau", 56f * dp)
                sh.setFloatUniform("uFade", 56f * dp)
                sh.setFloatUniform("uPresence", 1.0f)   // 顶部完全不透明
                sh.setFloatUniform("uEdgeA", 0.85f)
                sh.setInputShader("uBlur", BitmapShader(gb, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                sh.setInputShader("uRaw", BitmapShader(rg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                paint.shader = sh
                paint.color = Color.WHITE
                canvas.drawPath(path, paint)
                paint.shader = null
                if (!glassLogged) {
                    glassLogged = true
                    ErrorLog.log("Guard", "AGSL 液态玻璃绘制中（HW画布，底图 " + gb.width + "x" + gb.height + "）")
                }
            } else {
                if (!fallbackLogged) {
                    fallbackLogged = true
                    ErrorLog.log("Guard", "面板玻璃回退拟态：底图=" + (gb != null) + "/" + (rg != null) + " HW画布=" + canvas.isHardwareAccelerated)
                }
                val y0 = if (bottomAnchored) r.bottom else r.top
                val y1 = if (bottomAnchored) r.top else r.bottom
                if (gb != null && !gb.isRecycled && canvas.isHardwareAccelerated) {
                    // 底图可用但 AGSL 不可用：位图直绘——顶部完全不透明（重模糊玻璃）→ 向下渐变透明，
                    // 观感与 AGSL 一致，杜绝"半透明叠加可见"（此前回退是淡染色假玻璃）
                    try {
                        val bs = BitmapShader(gb, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                        val m = android.graphics.Matrix()
                        m.setScale(r.width() / gb.width.toFloat(), r.height() / gb.height.toFloat())
                        m.postTranslate(r.left, r.top)
                        bs.setLocalMatrix(m)
                        val fadeStart = if (bottomAnchored) r.bottom else r.top
                        val fadeEnd = fadeStart + 56f * dp * 2.2f
                        val sc = canvas.saveLayer(r.left, r.top, r.right, r.bottom, null)
                        paint.shader = bs
                        paint.color = Color.WHITE
                        canvas.drawPath(path, paint)
                        paint.shader = LinearGradient(
                            0f, fadeStart, 0f, fadeEnd,
                            intArrayOf(Color.WHITE, 0x00FFFFFF),
                            floatArrayOf(0f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
                        canvas.drawPath(path, paint)
                        paint.xfermode = null
                        paint.shader = null
                        canvas.restoreToCount(sc)
                        drawExitBar(canvas, r)
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 1f * dp
                        paint.color = applyAlpha(Color.WHITE, 0.10f)
                        canvas.drawPath(path, paint)
                        paint.style = Paint.Style.FILL
                        return
                    } catch (_: Throwable) {}
                }
                try {
                    if (compositorMode) {
                        // 组合器在窗口背后实时模糊（自排除自身内容）：染色衬托真模糊
                        paint.shader = LinearGradient(
                            0f, y0, 0f, y1,
                            intArrayOf(
                                applyAlpha(dark, 0.42f * blurAmount.coerceAtLeast(0.35f)),
                                applyAlpha(dark, 0.20f * blurAmount.coerceAtLeast(0.35f)),
                                applyAlpha(dark, 0f)
                            ),
                            floatArrayOf(0f, 0.5f, 0.85f),
                            Shader.TileMode.CLAMP
                        )
                    } else {
                        // v0.2.0 策略C（无投屏授权且非 Shizuku）：简单半透明黑色渐变——
                        // 模糊程度滑条此时语义=不透明程度（顶部 0.30~0.80 随滑条，向下渐隐）
                        val op = 0.30f + 0.50f * blurAmount
                        paint.shader = LinearGradient(
                            0f, y0, 0f, y1,
                            intArrayOf(
                                applyAlpha(Color.BLACK, op),
                                applyAlpha(Color.BLACK, op * 0.55f),
                                applyAlpha(Color.BLACK, 0f)
                            ),
                            floatArrayOf(0f, 0.5f, 0.85f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawPath(path, paint)
                } catch (t: Throwable) {
                    // v0.2.3.8：绘制异常降级纯色遮罩（此前此处抛错会直接崩掉悬浮窗进程）
                    paint.shader = null
                    paint.xfermode = null
                    paint.color = applyAlpha(Color.BLACK, 0.45f)
                    canvas.drawPath(path, paint)
                    if (!fallbackLogged) {
                        fallbackLogged = true
                        ErrorLog.err("Guard", "面板渐变绘制异常，已降级纯色遮罩", t)
                    }
                }
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f * dp
                paint.color = applyAlpha(Color.WHITE, 0.10f)
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
            }

            drawExitBar(canvas, r)
        }

        /** 上滑退出指示条：贴在流体云自身的底端边缘（手指从这里向上滑出） */
        private fun drawExitBar(canvas: Canvas, r: RectF) {
            val barW = 134f * dp
            val barH = 2.5f * dp
            val barCy = r.bottom - 7f * dp
            val barRect = RectF(r.centerX() - barW / 2f, barCy - barH / 2f, r.centerX() + barW / 2f, barCy + barH / 2f)
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = applyAlpha(Color.argb(255, 235, 238, 245), 0.62f)
            canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * dp
            paint.color = applyAlpha(Color.BLACK, 0.25f)
            canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, paint)
            paint.style = Paint.Style.FILL
        }

        private fun applyAlpha(color: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
            return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
        }
    }

    // ================= 文本层（主体上缘，不在模糊区） =================

    internal inner class TextViewLayer(ctx: Context) : View(ctx) {

        var bottomAnchored = false

        private val pillText = context.getString(R.string.island_pill_text)
        private val expandedTitle = context.getString(R.string.island_expanded_title)
        private val expandedSub = context.getString(R.string.island_expanded_sub)

        private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            textSize = 13f * dp
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF2FFFFFF.toInt()
            textSize = 16f * dp
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB3FFFFFF.toInt()
            textSize = 12f * dp
            typeface = Typeface.SANS_SERIF
            textAlign = Paint.Align.CENTER
        }

        fun setProgress(p: Float) = invalidate()

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = panelRect(w, h, progress)
            val cx = w / 2f

            if (progress < 0.05f) {
                val ty = r.centerY() - (pillTextPaint.textSize / 3f)
                canvas.drawText(pillText, cx, ty, pillTextPaint)
                return
            }

            // 展开标题/副标题：主体上缘（接缝外侧），随展开进度淡入
            val a = ((progress - 0.55f) / 0.35f).coerceIn(0f, 1f)
            if (a <= 0f) return
            // 文字放在完全不透明平台区内（平台区高度=未展开胶囊高度 56dp）
            val plateau = 56f * dp
            val titleY: Float
            val subY: Float
            if (bottomAnchored) {
                titleY = r.bottom - plateau * 0.66f
                subY = r.bottom - plateau * 0.30f
            } else {
                titleY = r.top + plateau * 0.40f
                subY = r.top + plateau * 0.74f
            }
            canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, (255f * a).toInt())
            canvas.drawText(expandedTitle, cx, titleY, titlePaint)
            canvas.drawText(expandedSub, cx, subY, subPaint)
            canvas.restore()
        }
    }
}
