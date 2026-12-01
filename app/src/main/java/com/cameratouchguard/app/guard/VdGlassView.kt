package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.cameratouchguard.app.R
import kotlin.random.Random

/**
 * 下拉跟手目标（VD 玻璃控件与悬浮窗 DynamicIslandView 共用最小接口）
 */
interface PullTarget {
    fun setPullProgress(p: Float)
    fun expand()
    fun collapse(onEnd: (() -> Unit)? = null)
}

/**
 * VD 模式专用液态玻璃控件（与悬浮窗系统完全独立的第二套实现）。
 *
 * 模糊层 = RenderEffect.createBlurEffect（原生 GPU 高斯，实测定版观感）；
 * 渐变 = 上层锐利镜像 pane 经 AGSL RuntimeShaderEffect 逐像素调 alpha（API 33+）：
 *        面板顶部 sharp=0（纯重模糊玻璃帽）→ 0.22h~0.6h smoothstep 渐显 → 底部 sharp=1
 *        （锐利画面完全盖住模糊层=视觉全透明），不依赖 DST_IN/层合成，设备无关。
 * 结构：
 *   VdGlassView（轮廓形变胶囊↔面板，clipToOutline）
 *     ├─ paneBlur（GPU 高斯模糊，全 alpha）
 *     ├─ paneSharp（锐利镜像 + AGSL 渐变 alpha，盖在模糊上=渐变清晰）
 *     └─ textLayer（染色/噪点/轮廓光/文字/退出条，不参与模糊）
 */
class VdGlassView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        const val MODE_HIDDEN = 0
        const val MODE_PILL = 1
        const val MODE_PANEL = 2

        /** 黑底 AGSL：纯黑 pane × 反向渐变（顶部 0~0.30h 不透明黑帽 → 0.90h 全透明）。
         *  独立底层：alpha 仅由自身渐变决定，不受整体透明参数影响。
         *  与锐利层同步渐变：黑渐隐+锐利渐显=渐变清晰；黑底保证顶部帽绝对不透明（设备无关兜底）。 */
        private const val BLACK_AGSL =
            "uniform shader uContent;\n" +
            "uniform float uOffsetPx;\n" +
            "uniform float uHeightPx;\n" +
            "uniform float uInverted;\n" +
            "uniform float uEnabled;\n" +
            "half4 main(float2 p) {\n" +
            "    half4 c = uContent.eval(p);\n" +
            "    if (uEnabled < 0.5) { return half4(c.rgb, 0.0); }\n" +
            "    float k = (p.y - uOffsetPx) / max(uHeightPx, 1.0);\n" +
            "    k = clamp(k, 0.0, 1.0);\n" +
            "    if (uInverted > 0.5) { k = 1.0 - k; }\n" +
            "    float a = 1.0 - smoothstep(0.30, 0.90, k);\n" +
            "    return half4(c.rgb, c.a * a);\n" +
            "}"

        /** 渐变透明 AGSL：uContent=pane 内容（锐利镜像），按面板纵向位置输出 alpha。
         *  k=0（面板顶/锚定边）→ sharp=0（模糊主导）；smoothstep 0.22→0.60 渐显；k=1 → sharp=1（全清晰）。 */
        private const val FADE_AGSL =
            "uniform shader uContent;\n" +
            "uniform float uOffsetPx;\n" +
            "uniform float uHeightPx;\n" +
            "uniform float uInverted;\n" +
            "uniform float uEnabled;\n" +
            "half4 main(float2 p) {\n" +
            "    half4 c = uContent.eval(p);\n" +
            "    if (uEnabled < 0.5) { return half4(c.rgb, 0.0); }\n" +
            "    float k = (p.y - uOffsetPx) / max(uHeightPx, 1.0);\n" +
            "    k = clamp(k, 0.0, 1.0);\n" +
            "    if (uInverted > 0.5) { k = 1.0 - k; }\n" +
            "    float a = smoothstep(0.30, 0.90, k);\n" +
            "    return half4(c.rgb, c.a * a);\n" +
            "}"
    }

    private val dp = context.resources.displayMetrics.density
    private val screenH = context.resources.displayMetrics.heightPixels

    private val blurWrap = FrameLayout(context)
    private val paneBlur = ImageView(context)
    private val paneSharp = ImageView(context)
    private val textLayer = TextLayer(context)

    private var fadeShader: RuntimeShader? = null
    private var blackShader: RuntimeShader? = null
    private val blackPane = BlackDrawInner(context)

    var mode = MODE_HIDDEN
        private set
    var progress = 0f
        private set
    private var pillW = (230 * dp).toInt()
    private var pillH = (56 * dp).toInt()
    private var inverted = false
    private var animator: ValueAnimator? = null

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val p = outlinePath()
                if (p != null) outline.setPath(p) else outline.setRect(0, 0, view.width, view.height)
            }
        }
        paneBlur.scaleType = ImageView.ScaleType.FIT_CENTER
        paneSharp.scaleType = ImageView.ScaleType.FIT_CENTER
        if (Build.VERSION.SDK_INT >= 31) {
            paneBlur.setRenderEffect(
                RenderEffect.createBlurEffect(34f * dp, 34f * dp, Shader.TileMode.CLAMP)
            )
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val sh = RuntimeShader(FADE_AGSL)
                sh.setFloatUniform("uOffsetPx", 0f)
                sh.setFloatUniform("uHeightPx", screenH.toFloat())
                sh.setFloatUniform("uInverted", 0f)
                sh.setFloatUniform("uEnabled", 0f)
                fadeShader = sh
                paneSharp.setRenderEffect(
                    RenderEffect.createRuntimeShaderEffect(sh, "uContent")
                )
            } catch (_: Throwable) {
                fadeShader = null
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val bsh = RuntimeShader(BLACK_AGSL)
                bsh.setFloatUniform("uOffsetPx", 0f)
                bsh.setFloatUniform("uHeightPx", screenH.toFloat())
                bsh.setFloatUniform("uInverted", 0f)
                bsh.setFloatUniform("uEnabled", 0f)
                blackShader = bsh
                // 直接子视图 + RuntimeShaderEffect（与 paneSharp 同路径，v22/v23 已验证生效）
                blackPane.setRenderEffect(
                    RenderEffect.createRuntimeShaderEffect(bsh, "uContent")
                )
            } catch (_: Throwable) {
                blackShader = null
            }
        }
        if (blackShader == null) blackPane.visibility = View.GONE  // 着色器不可用→无黑底（退化 v23）
        // 关键：模糊 pane 必须在 LAYER_TYPE_HARDWARE 包裹层内——本机 RenderEffect 对直接子视图不生效（v22 教训）
        blurWrap.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        blurWrap.clipChildren = false
        blurWrap.clipToPadding = false
        blurWrap.addView(paneBlur, LayoutParams(LayoutParams.MATCH_PARENT, screenH,
            if (inverted) Gravity.BOTTOM else Gravity.TOP))
        // 层序（底→顶）：黑底 → 模糊 → 锐利渐变 → 文字/边框
        addView(blackPane, LayoutParams(LayoutParams.MATCH_PARENT, screenH,
            if (inverted) Gravity.BOTTOM else Gravity.TOP))
        addView(blurWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(paneSharp, LayoutParams(LayoutParams.MATCH_PARENT, screenH))
        addView(textLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.GONE
    }

    /** 实时帧直达（与镜像同源位图引用，零拷贝零节流；模糊与锐利层同帧同步） */
    fun setGlassFrame(b: Bitmap) {
        paneBlur.setImageBitmap(b)
        paneSharp.setImageBitmap(b)
    }

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        mode = MODE_PILL
        pillW = pw
        pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        applyGeometry(ph)
        setFade(enabled = false, heightPx = ph.toFloat())
        visibility = View.VISIBLE
        alpha = 1f
        textLayer.progress = 0f
        invalidateOutline()
    }

    /** 拉起中：面板几何、进度 0、不展开（跟手） */
    fun showPullPanel(halfH: Int, inv: Boolean) {
        animator?.cancel()
        mode = MODE_PANEL
        inverted = inv
        progress = 0f
        applyGeometry(halfH)
        setFade(enabled = true, heightPx = halfH.toFloat())
        visibility = View.VISIBLE
        alpha = 1f
        textLayer.progress = 0f
        invalidateOutline()
    }

    fun showPanel(halfH: Int, inv: Boolean) {
        showPullPanel(halfH, inv)
        expand()
    }

    fun hide() {
        animator?.cancel()
        mode = MODE_HIDDEN
        visibility = View.GONE
    }

    override fun setPullProgress(p: Float) {
        animator?.cancel()
        progress = p.coerceIn(0f, 1f)
        textLayer.progress = progress
        invalidateOutline()
    }

    override fun expand() {
        animateTo(1f, 320L)
    }

    override fun collapse(onEnd: (() -> Unit)?) {
        animateTo(0f, 280L, onEnd)
    }

    /** 收回动画完成后直接落到胶囊模式（服务层 disengage 用） */
    fun collapseToPill(pw: Int, ph: Int) {
        collapse {
            if (mode != MODE_HIDDEN) showPill(pw, ph)
        }
    }

    /** 触点是否落在胶囊形体内（±padDp 容差） */
    fun hitPill(x: Float, y: Float, padDp: Float): Boolean {
        val pad = padDp * dp
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val cx = loc[0] + width / 2f
        val y0 = loc[1].toFloat()
        val half = pillW / 2f + pad
        // 面板模式下容器=halfH 全高，但胶囊形体只有 pillH 高——按形体判定
        val bodyH = if (mode == MODE_PANEL) pillH.toFloat() else height.toFloat()
        return x >= cx - half && x <= cx + half && y >= y0 - pad && y <= y0 + bodyH + pad
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (mode == MODE_PANEL) return true
        return hitPill(e.rawX, e.rawY, 0f)
    }

    /** 黑底 pane：onDraw 画纯黑作为 AGSL 的 uContent 输入，alpha 完全由 BLACK_AGSL 渐变决定（独立底层） */
    private inner class BlackDrawInner(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.BLACK)
        }
    }

    private fun animateTo(target: Float, duration: Long, onEnd: (() -> Unit)? = null) {
        animator?.cancel()
        val from = progress
        val a = ValueAnimator.ofFloat(from, target).apply {
            this.duration = duration
            addUpdateListener {
                progress = it.animatedValue as Float
                textLayer.progress = progress
                invalidateOutline()
            }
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

    /** 渐变 uniform 同步：uOffsetPx=面板锚定边在 pane 坐标系的位置 */
    private fun setFade(enabled: Boolean, heightPx: Float) {
        val offset = if (inverted) (screenH - heightPx).toFloat() else 0f
        val inv = if (inverted) 1f else 0f
        val en = if (enabled) 1f else 0f
        try {
            fadeShader?.let { sh ->
                sh.setFloatUniform("uOffsetPx", offset)
                sh.setFloatUniform("uHeightPx", heightPx)
                sh.setFloatUniform("uInverted", inv)
                sh.setFloatUniform("uEnabled", en)
            }
        } catch (_: Throwable) {}
        try {
            blackShader?.let { sh ->
                sh.setFloatUniform("uOffsetPx", offset)
                sh.setFloatUniform("uHeightPx", heightPx)
                sh.setFloatUniform("uInverted", inv)
                sh.setFloatUniform("uEnabled", en)
            }
        } catch (_: Throwable) {}
    }

    private fun applyGeometry(h: Int) {
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = h
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        alignPane(paneBlur)
        alignPane(paneSharp)
    }

    private fun alignPane(pane: ImageView) {
        (pane.layoutParams as? LayoutParams)?.let {
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            pane.layoutParams = it
        }
        (paneBlur.layoutParams as? LayoutParams)?.let {
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            paneBlur.layoutParams = it
        }
        (blackPane.layoutParams as? LayoutParams)?.let {
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            blackPane.layoutParams = it
        }
    }

    /** 轮廓形变：胶囊（居中 pillW×pillH）↔ 面板（全宽×容器高） */
    private fun outlinePath(): Path? {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return null
        val path = Path()
        if (mode == MODE_PILL || progress < 0.5f) {
            val t = if (mode == MODE_PANEL) progress else 0f
            val curW = lerp(pillW.toFloat(), w, t)
            val left = (w - curW) / 2f
            val visH = lerp(pillH.toFloat(), h, t)
            val bottom = if (inverted) h else visH
            val top = if (inverted) h - visH else 0f
            val r = lerp(visH / 2f, 34f * dp, t)
            path.addRoundRect(android.graphics.RectF(left, top, left + curW, bottom), r, r, Path.Direction.CW)
        } else {
            val rNear = 0f
            val rFar = 34f * dp
            val rect = android.graphics.RectF(0f, 0f, w, h)
            val radii = if (!inverted) {
                floatArrayOf(rNear, rNear, rNear, rNear, rFar, rFar, rFar, rFar)
            } else {
                floatArrayOf(rFar, rFar, rFar, rFar, rNear, rNear, rNear, rNear)
            }
            path.addRoundRect(rect, radii, Path.Direction.CW)
        }
        return path
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun noise(): Shader {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val rnd = Random(7)
        for (y in 0 until 96) for (x in 0 until 96) {
            val v = 128 + rnd.nextInt(64) - 32
            bmp.setPixel(x, y, Color.argb(255, v, v, v))
        }
        return BitmapShaderHolder(bmp)
    }

    private class BitmapShaderHolder(bmp: Bitmap) :
        android.graphics.BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)

    /** 文字层：亚克力染色 + 噪点 + 轮廓光 + 文字/退出条（全部不参与模糊） */
    private inner class TextLayer(ctx: Context) : View(ctx) {
        var progress = 0f
            set(v) { field = v; invalidate() }

        private val pillText = context.getString(R.string.island_pill_text)
        private val title = context.getString(R.string.island_expanded_title)
        private val sub = context.getString(R.string.island_expanded_sub)

        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 13 }
        private val edgeLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * dp
            color = 0x59FFFFFF
        }
        private val edgeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f * dp
            color = 0x1FFFFFFF
        }
        private val edgeDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * dp
            color = 0x1F000000
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.SANS_SERIF
            textSize = 14f * dp
            textAlign = Paint.Align.CENTER
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 20f * dp
            textAlign = Paint.Align.CENTER
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            typeface = Typeface.SANS_SERIF
            textSize = 12f * dp
            textAlign = Paint.Align.CENTER
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x48FFFFFF }
        private var noiseReady = false

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || mode == MODE_HIDDEN) return

            // 1) 亚克力染色：顶部浓 → 向下淡 → 底部归零（胶囊：均匀轻染）
            val tintColors: IntArray
            val tintPos: FloatArray
            if (mode == MODE_PILL) {
                tintColors = intArrayOf(0x4018181C, 0x4018181C)
                tintPos = floatArrayOf(0f, 1f)
            } else {
                tintColors = intArrayOf(0x6618181C, 0x2E18181C, 0x0018181C)
                tintPos = floatArrayOf(0f, 0.5f, 0.85f)
            }
            tintPaint.shader = if (!inverted) {
                LinearGradient(0f, 0f, 0f, h, tintColors, tintPos, Shader.TileMode.CLAMP)
            } else {
                LinearGradient(0f, h, 0f, 0f, tintColors, tintPos, Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, w, h, tintPaint)
            tintPaint.shader = null

            // 2) 磨砂噪点（固定纹理，稳定颗粒感）
            if (!noiseReady) { noisePaint.shader = noise(); noiseReady = true }
            canvas.drawRect(0f, 0f, w, h, noisePaint)

            // 3) 轮廓光：外圈白高光 + 内圈暗影（玻璃厚度感）
            outlinePath()?.let { p ->
                canvas.save()
                canvas.translate(0.75f * dp, 0.75f * dp)
                canvas.drawPath(p, edgeDarkPaint)
                canvas.restore()
                canvas.drawPath(p, edgeGlowPaint)
                canvas.drawPath(p, edgeLightPaint)
            }

            // 4) 文字与退出条
            if (mode == MODE_PILL) {
                canvas.drawText(pillText, w / 2f, h / 2f - pillPaint.textSize / 3f, pillPaint)
                return
            }
            val a = ((progress - 0.35f) / 0.4f).coerceIn(0f, 1f)
            if (a > 0f) {
                val plateau = pillH.toFloat()
                val titleY: Float
                val subY: Float
                if (!inverted) {
                    titleY = plateau * 0.40f
                    subY = plateau * 0.74f
                } else {
                    titleY = h - plateau * 0.40f
                    subY = h - plateau * 0.74f
                }
                canvas.saveLayerAlpha(0f, 0f, w, h, (255f * a).toInt())
                canvas.drawText(title, w / 2f, titleY, titlePaint)
                canvas.drawText(sub, w / 2f, subY, subPaint)
                canvas.restore()
            }
            val barW = 64f * dp
            val barH = 4f * dp
            val barY = if (!inverted) h - 7f * dp else 7f * dp
            canvas.drawRoundRect(
                android.graphics.RectF(w / 2f - barW / 2f, barY - barH / 2f, w / 2f + barW / 2f, barY + barH / 2f),
                barH / 2f, barH / 2f, barPaint
            )
        }
    }
}
