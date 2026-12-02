package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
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
 * VD 模式专用液态玻璃控件（v27：清晰层零成本直显 + 帽区小图合成）。
 *
 * 三个普通控件，无任何滤镜/着色器/离屏层依赖：
 *   paneBase  —— ImageView 直接显示整帧实时画面（与镜像同一位图引用、同显示路径，从未失效）。
 *                底部"完全透明"由此天然达成：帽区以下根本没有玻璃，就是画面本身。
 *   paneCap   —— ImageView 显示"玻璃帽"位图（服务层后台小图合成：模糊+黑幕布+向下渐隐全烘焙，
 *                半分辨率输出，显示端放大）。覆盖面板顶部 90%（胶囊模式=胶囊矩形）。
 *   textLayer —— 文字/退出条/噪点/轮廓光（不参与模糊）。
 */
class VdGlassView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        const val MODE_HIDDEN = 0
        const val MODE_PILL = 1
        const val MODE_PANEL = 2
    }

    private val dp = context.resources.displayMetrics.density
    private val screenH = context.resources.displayMetrics.heightPixels

    private val paneBase = ImageView(context)
    private val paneCap = ImageView(context)
    private val textLayer = TextLayer(context)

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
        paneBase.scaleType = ImageView.ScaleType.FIT_CENTER
        paneCap.scaleType = ImageView.ScaleType.FIT_XY
        addView(paneBase, LayoutParams(LayoutParams.MATCH_PARENT, screenH,
            if (inverted) Gravity.BOTTOM else Gravity.TOP))
        addView(paneCap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            if (inverted) Gravity.BOTTOM else Gravity.TOP))
        addView(textLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.GONE
    }

    /** 整帧直显（与镜像同一位图引用，零拷贝零节流） */
    fun setBaseFrame(b: Bitmap) {
        paneBase.setImageBitmap(b)
    }

    /** 玻璃帽位图直显（服务层后台小图合成） */
    fun setCapFrame(b: Bitmap) {
        paneCap.setImageBitmap(b)
    }

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        mode = MODE_PILL
        pillW = pw
        pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        applyGeometry(ph)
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

    private fun applyGeometry(h: Int) {
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = h
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        (paneBase.layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = screenH
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            paneBase.layoutParams = it
        }
        (paneCap.layoutParams as? LayoutParams)?.let {
            if (mode == MODE_PILL) {
                it.width = LayoutParams.MATCH_PARENT
                it.height = LayoutParams.MATCH_PARENT
            } else {
                // 帽区覆盖面板顶部 90%（胶囊模式由上面分支处理）
                it.width = LayoutParams.MATCH_PARENT
                it.height = (h * 0.90f).toInt()
            }
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            paneCap.layoutParams = it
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
        return android.graphics.BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    /** 文字层：噪点 + 轮廓光 + 文字/退出条（不参与模糊；染色已烘焙在帽位图里） */
    private inner class TextLayer(ctx: Context) : View(ctx) {
        var progress = 0f
            set(v) { field = v; invalidate() }

        private val pillText = context.getString(R.string.island_pill_text)
        private val title = context.getString(R.string.island_expanded_title)
        private val sub = context.getString(R.string.island_expanded_sub)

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

            // 磨砂噪点（固定纹理，稳定颗粒感）
            if (!noiseReady) { noisePaint.shader = noise(); noiseReady = true }
            canvas.drawRect(0f, 0f, w, h, noisePaint)

            // 轮廓光：外圈白高光 + 柔光晕 + 内圈暗影（玻璃厚度感）
            outlinePath()?.let { p ->
                canvas.save()
                canvas.translate(0.75f * dp, 0.75f * dp)
                canvas.drawPath(p, edgeDarkPaint)
                canvas.restore()
                canvas.drawPath(p, edgeGlowPaint)
                canvas.drawPath(p, edgeLightPaint)
            }

            // 文字与退出条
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
