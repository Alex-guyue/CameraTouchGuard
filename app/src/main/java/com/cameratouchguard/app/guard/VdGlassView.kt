package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.cameratouchguard.app.R
import kotlin.math.abs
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
 * VD 模式专用液态玻璃控件（与悬浮窗系统完全独立的第二套实现，定版样式复刻）。
 *
 * 渐变模糊（GPU）：双层 RenderEffect 高斯——重模糊层（顶部主导，0.55h 渐隐）+
 * 轻模糊层（基线铺垫，0.9h 渐隐）→ 顶部重磨砂、向下逐渐清晰；
 * 液态玻璃质感：亚克力染色（顶浓下淡）+ 轮廓光（外白内暗双描边）+ 磨砂噪点；
 * 底部全透明（所有层 alpha 渐变归零 → 露出锐利镜像 = 逐渐清晰）。
 * 实时帧每帧直达（与镜像同一 Bitmap 引用，零拷贝零节流，全帧率）。
 *
 * 结构：
 *   VdGlassView（轮廓形变胶囊↔面板，clipToOutline）
 *     ├─ glassLightWrap（HW 层：轻模糊 + DST_IN 基线渐变）
 *     ├─ glassHeavyWrap（HW 层：重模糊 + DST_IN 顶部渐变）
 *     └─ textLayer（染色/噪点/轮廓光/文字/退出条，不参与模糊）
 */
class VdGlassView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        const val MODE_HIDDEN = 0
        const val MODE_PILL = 1
        const val MODE_PANEL = 2
    }

    private val dp = context.resources.displayMetrics.density
    private val screenH = context.resources.displayMetrics.heightPixels

    private fun glassWrap(): FrameLayout = object : FrameLayout(context) {
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDrawForeground(canvas: Canvas) {
            super.onDrawForeground(canvas)
            if (mode == MODE_HIDDEN || mode == MODE_PILL) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val colors: IntArray
            val positions: FloatArray
            val y0: Float
            val y1: Float
            if (this === glassHeavyWrap) {
                colors = intArrayOf(Color.WHITE, Color.WHITE, 0x8CFFFFFF.toInt(), 0x00FFFFFF)
                positions = floatArrayOf(0f, 0.26f, 0.38f, 0.5f)
            } else {
                colors = intArrayOf(0x00FFFFFF, 0xB3FFFFFF.toInt(), 0xB3FFFFFF.toInt(), 0x00FFFFFF)
                positions = floatArrayOf(0.22f, 0.42f, 0.62f, 0.88f)
            }
            if (!inverted) { y0 = 0f; y1 = h } else { y0 = h; y1 = 0f }
            // 关键：直接在 HW 层 canvas 上 DST_IN——saveLayer 会创建空离屏层，DST_IN 擦空层完全无效
            maskPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            maskPaint.shader = LinearGradient(0f, y0, 0f, y1, colors, positions, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, maskPaint)
            maskPaint.xfermode = null
            maskPaint.shader = null
        }
    }

    private val glassLightWrap = glassWrap()
    private val glassHeavyWrap = glassWrap()
    private val paneLight = ImageView(context)
    private val paneHeavy = ImageView(context)
    private val textLayer = TextLayer(context)

    var mode = MODE_HIDDEN
        private set
    var progress = 0f
        private set
    private var pillW = (230 * dp).toInt()
    private var pillH = (56 * dp).toInt()
    private var inverted = false
    private var animator: ValueAnimator? = null
    private var heavyBlurPx = 34f * dp
    private var lightBlurPx = 8f * dp

    private var noiseShader: BitmapShader? = null

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val p = outlinePath()
                if (p != null) outline.setPath(p) else outline.setRect(0, 0, view.width, view.height)
            }
        }
        paneLight.scaleType = ImageView.ScaleType.FIT_CENTER
        paneHeavy.scaleType = ImageView.ScaleType.FIT_CENTER
        if (Build.VERSION.SDK_INT >= 31) {
            paneLight.setRenderEffect(RenderEffect.createBlurEffect(lightBlurPx, lightBlurPx, Shader.TileMode.CLAMP))
            paneHeavy.setRenderEffect(RenderEffect.createBlurEffect(heavyBlurPx, heavyBlurPx, Shader.TileMode.CLAMP))
        }
        glassLightWrap.addView(paneLight, LayoutParams(LayoutParams.MATCH_PARENT, screenH))
        glassHeavyWrap.addView(paneHeavy, LayoutParams(LayoutParams.MATCH_PARENT, screenH))
        addView(glassLightWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(glassHeavyWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(textLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.GONE
    }

    /** 每帧实时帧直达（与镜像同源位图引用，零拷贝零节流） */
    fun setLiveFrame(b: Bitmap) {
        paneLight.setImageBitmap(b)
        paneHeavy.setImageBitmap(b)
    }

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        mode = MODE_PILL
        pillW = pw
        pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        applyGeometry(ph)
        setBlur(22f * dp, 7f * dp)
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
        setBlur(34f * dp, 8f * dp)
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
        // 面板模式下容器=halfH 全高，但胶囊形体只有 pillH 高——按形体判定，防止解除瞬间误命中
        val bodyH = if (mode == MODE_PANEL) pillH.toFloat() else height.toFloat()
        return x >= cx - half && x <= cx + half && y >= y0 - pad && y <= y0 + bodyH + pad
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (mode == MODE_PANEL) return true
        return hitPill(e.rawX, e.rawY, 0f)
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
                private var done = false
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!done) { done = true; onEnd?.invoke() }
                }
            })
        }
        animator = a
        a.start()
    }

    private fun setBlur(heavyPx: Float, lightPx: Float) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (abs(heavyPx - heavyBlurPx) > 1f || abs(lightPx - lightBlurPx) > 1f) {
                heavyBlurPx = heavyPx
                lightBlurPx = lightPx
                paneHeavy.setRenderEffect(RenderEffect.createBlurEffect(heavyPx, heavyPx, Shader.TileMode.CLAMP))
                paneLight.setRenderEffect(RenderEffect.createBlurEffect(lightPx, lightPx, Shader.TileMode.CLAMP))
            }
        }
    }

    private fun applyGeometry(h: Int) {
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = h
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        alignPane(paneLight)
        alignPane(paneHeavy)
    }

    private fun alignPane(pane: ImageView) {
        (pane.layoutParams as? LayoutParams)?.let {
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            pane.layoutParams = it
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

    private fun noise(): BitmapShader {
        var n = noiseShader
        if (n == null) {
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val rnd = Random(7)
            for (y in 0 until 96) for (x in 0 until 96) {
                val v = 128 + rnd.nextInt(64) - 32
                bmp.setPixel(x, y, Color.argb(255, v, v, v))
            }
            n = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            noiseShader = n
        }
        return n
    }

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
            strokeWidth = 1.5f * dp
            color = 0x46FFFFFF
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
            noisePaint.shader = noise()
            canvas.drawRect(0f, 0f, w, h, noisePaint)
            noisePaint.shader = null

            // 3) 轮廓光：外圈白高光 + 内圈暗影（玻璃厚度感）
            outlinePath()?.let { p ->
                canvas.save()
                canvas.translate(0.75f * dp, 0.75f * dp)
                canvas.drawPath(p, edgeDarkPaint)
                canvas.restore()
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
