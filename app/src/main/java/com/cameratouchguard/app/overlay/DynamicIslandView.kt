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
class DynamicIslandView(context: Context) : FrameLayout(context) {

    private val body = BodyView(context)
    private val text = TextViewLayer(context)

    private var opacity = 0.72f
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

    fun setOpacity(v: Float) {
        opacity = v.coerceIn(0.30f, 0.95f)
        body.opacity = opacity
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

    /**
     * 帽区底层快照（Shizuku screencap + 降采样模糊）：
     * 垫在帽区着色/噪点之下 => 真磨砂（模糊的是真实底层画面）。
     * 未提供（非 Shizuku 模式/抓取失败）时帽区自动回退为纯磨砂拟态。
     */
    fun setCapBackdrop(bmp: android.graphics.Bitmap?) {
        body.capBackdrop = bmp
        postInvalidateOnAnimation()
        body.invalidate()
    }

    /** 主体液态玻璃折射源（全面板底层画面） */
    fun setBodyBackdrop(bmp: android.graphics.Bitmap?) {
        body.bodyBackdrop = bmp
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
    fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgressInternal(p.coerceIn(0f, 1f))
    }

    fun expand() {
        animateTo(1f, 320L, expandEase, null)
    }

    /** 收起形变（贝塞尔缓动），结束后回调 */
    fun collapse(onEnd: (() -> Unit)? = null) {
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

        var opacity = 0.72f
        var bottomAnchored = false
        var alphaScale = 1f
        var breath = 0f

        /** 帽区底层模糊快照（预裁剪为帽区尺寸） */
        var capBackdrop: android.graphics.Bitmap? = null

        /** 主体液态玻璃折射源（全面板底层画面，1/6 归一化，轻平滑保细节） */
        var bodyBackdrop: android.graphics.Bitmap? = null

        private var glassShader: RuntimeShader? = null

        /**
         * AGSL 液态玻璃（参考开源 Kyant0/AndroidLiquidGlass 的 SDF 折射方案）：
         * 圆角矩形 SDF 距离场 -> 数值梯度=表面法线 -> 边缘带内沿法线向内采样（折射放大）
         * + RGB 色散（三通道偏移量不同）+ Fresnel 边缘光 + 厚度暗环。
         * 透明感全部由 shader 控制：主体基底绝对透明，玻璃存在感来自折射/聚光/边缘响应。
         */
        private fun ensureGlassShader(): RuntimeShader {
            glassShader?.let { return it }
            val agsl = """
uniform shader uBackdrop;
uniform float2 uHalf;
uniform float2 uCenter;
uniform float4 uRadii;
uniform float uBand;
uniform float uOffset;
uniform float2 uTexOrigin;
uniform float2 uTexScale;
uniform float uAlpha;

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
    half3 col;
    col.r = uBackdrop.eval(uv + inward).r;
    col.g = uBackdrop.eval(uv + inward * 0.82).g;
    col.b = uBackdrop.eval(uv + inward * 0.66).b;
    float fres = pow(u, 6.0);
    col = col * (1.0 - 0.10 * u * u) + half3(fres * 0.35);
    col = mix(col, half3(1.0), 0.03);
    return half4(col, uAlpha);
}
""".trimIndent()
            val sh = RuntimeShader(agsl)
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
                // 胶囊（呼吸微光）：单一圆角矩形
                val radius = lerp(r.height() / 2f, 28f * dp, progress / 0.5f)
                val glow = (0.35f + 0.20f * breath) * opacity * alphaScale
                paint.shader = null
                paint.color = applyAlpha(dark, (opacity * alphaScale).coerceAtMost(1f))
                canvas.drawRoundRect(r, radius, radius, paint)
                // 磨砂颗粒（胶囊态）
                paint.shader = noise()
                paint.color = applyAlpha(Color.WHITE, 0.05f)
                canvas.drawRoundRect(r, radius, radius, paint)
                paint.shader = null
                if (glow > 0f) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f * dp
                    paint.color = applyAlpha(Color.argb(255, 120, 130, 150), glow * 0.5f)
                    canvas.drawRoundRect(r, radius, radius, paint)
                    paint.style = Paint.Style.FILL
                }
                return
            }

            // 展开态：帽区（半透明着色）+ 主体区（完全不透明），几何同源平滑过渡
            val t = ((progress - 0.5f) / 0.5f).coerceIn(0f, 1f)
            val seamY = lerp(r.centerY(), r.top + capH, t)
            val radiusFar = lerp(28f * dp, 34f * dp, t)   // 远端（靠屏幕中心一侧）圆角
            val radiusEdge = lerp(28f * dp, 0f, t)        // 屏幕边缘侧圆角 => 贴边框

            val edgeTop = if (bottomAnchored) r.bottom else r.top
            val capTint = lerp(opacity * alphaScale, 0.40f * opacity, t) // 帽区着色渐弱（透出磨砂）

            // 帽区矩形（含接缝过渡带）
            val capRectTop = if (bottomAnchored) seamY else r.top
            val capRectBottom = if (bottomAnchored) r.bottom else seamY
            // 主体区矩形
            val bodyRectTop = if (bottomAnchored) r.top else seamY
            val bodyRectBottom = if (bottomAnchored) seamY else r.bottom

            // 帽区：屏幕边缘侧圆角 -> 0（紧贴边框），全部磨砂拟态画在云内部
            val capPath = Path()
            val radiiCap = if (bottomAnchored) {
                floatArrayOf(0f, 0f, 0f, 0f, radiusEdge, radiusEdge, radiusEdge, radiusEdge)
            } else {
                floatArrayOf(radiusEdge, radiusEdge, radiusEdge, radiusEdge, 0f, 0f, 0f, 0f)
            }
            capPath.addRoundRect(
                RectF(r.left, capRectTop, r.right, capRectBottom),
                radiiCap, Path.Direction.CW
            )
            // 0) 底层模糊快照（Shizuku 抓取的底层画面，已预模糊、预裁剪为帽区尺寸）
            capBackdrop?.let { bmp ->
                if (!bmp.isRecycled) {
                    canvas.drawBitmap(bmp, null, RectF(r.left, capRectTop, r.right, capRectBottom), paint)
                }
            }
            // 1) 多段渐变罩：边缘侧较深 -> 接缝侧全透明（垫快照时降低着色，让模糊画面透出）
            paint.shader = LinearGradient(
                0f,
                if (bottomAnchored) capRectBottom else capRectTop,
                0f,
                if (bottomAnchored) capRectTop else capRectBottom,
                intArrayOf(
                    applyAlpha(dark, if (capBackdrop != null) capTint * 0.45f else capTint),
                    applyAlpha(dark, if (capBackdrop != null) capTint * 0.28f else capTint * 0.62f),
                    applyAlpha(dark, 0f)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(capPath, paint)
            // 2) 磨砂颗粒
            paint.shader = noise()
            paint.color = applyAlpha(Color.WHITE, 0.06f)
            canvas.drawPath(capPath, paint)
            // 3) 玻璃高光边缘线（屏幕边缘侧 1.5dp 亮线）
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * dp
            paint.color = applyAlpha(Color.WHITE, 0.12f)
            canvas.drawPath(capPath, paint)
            paint.style = Paint.Style.FILL
            paint.shader = null

            // 主体区：液态玻璃（基底绝对透明；有底层画面=AGSL 边缘折射，无画面=纯透明只留轮廓光）
            if (bodyRectBottom > bodyRectTop + 1f) {
                path.rewind()
                val radiiBody = if (bottomAnchored) {
                    floatArrayOf(radiusFar, radiusFar, radiusFar, radiusFar, 0f, 0f, 0f, 0f)
                } else {
                    floatArrayOf(0f, 0f, 0f, 0f, radiusFar, radiusFar, radiusFar, radiusFar)
                }
                val bodyRect = RectF(r.left, bodyRectTop, r.right, bodyRectBottom)
                path.addRoundRect(bodyRect, radiiBody, Path.Direction.CW)
                val bb = bodyBackdrop
                if (bb != null && !bb.isRecycled && canvas.isHardwareAccelerated) {
                    val sh = ensureGlassShader()
                    sh.setFloatUniform("uHalf", bodyRect.width() / 2f, bodyRect.height() / 2f)
                    sh.setFloatUniform("uCenter", bodyRect.centerX(), bodyRect.centerY())
                    sh.setFloatUniform(
                        "uRadii",
                        if (bottomAnchored) radiusFar else 0f,
                        if (bottomAnchored) radiusFar else 0f,
                        if (bottomAnchored) 0f else radiusFar,
                        if (bottomAnchored) 0f else radiusFar
                    )
                    sh.setFloatUniform("uBand", (0.6f * radiusFar).coerceAtLeast(8f))
                    sh.setFloatUniform("uOffset", 10f * dp)
                    sh.setFloatUniform("uTexOrigin", r.left, r.top)
                    sh.setFloatUniform("uTexScale", bb.width.toFloat() / r.width().coerceAtLeast(1f), bb.height.toFloat() / r.height().coerceAtLeast(1f))
                    sh.setFloatUniform("uAlpha", 0.90f)
                    sh.setInputShader("uBackdrop", BitmapShader(bb, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                    paint.shader = sh
                    paint.color = Color.WHITE
                    canvas.drawPath(path, paint)
                    paint.shader = null
                } else {
                    // 无底层画面来源：绝对透明，仅边缘高光示意玻璃轮廓
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1f * dp
                    paint.color = applyAlpha(Color.WHITE, 0.10f)
                    canvas.drawPath(path, paint)
                    paint.style = Paint.Style.FILL
                }
                // 接缝亮线（玻璃上缘）
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f * dp
                paint.color = applyAlpha(Color.WHITE, 0.14f)
                canvas.drawLine(r.left, bodyRectTop, r.right, bodyRectTop, paint)
                paint.style = Paint.Style.FILL
            }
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
            val capH = r.height() / 3f
            val textTop = if (bottomAnchored) {
                r.bottom - capH - 30f * dp
            } else {
                r.top + capH + 22f * dp
            }
            val dy1 = if (bottomAnchored) 0f else 16f * dp
            val dy2 = if (bottomAnchored) 20f * dp else 38f * dp
            canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, (255f * a).toInt())
            canvas.drawText(expandedTitle, cx, textTop + dy1, titlePaint)
            canvas.drawText(expandedSub, cx, textTop + dy2, subPaint)
            canvas.restore()
        }
    }
}
