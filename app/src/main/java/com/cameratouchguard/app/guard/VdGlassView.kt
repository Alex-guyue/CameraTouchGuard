package com.cameratouchguard.app.guard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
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

/** 下拉跟手目标（VD 玻璃控件与悬浮窗 DynamicIslandView 共用最小接口） */
interface PullTarget {
    fun setPullProgress(p: Float)
    fun expand()
    fun collapse(onEnd: (() -> Unit)? = null)
}

/**
 * VD 模式专用液态玻璃控件（与悬浮窗系统完全独立的第二套实现）。
 *
 * 模糊 = 原生 GPU 高斯模糊 RenderEffect.createBlurEffect（API 31+，全帧率实时）；
 * 渐变 = 硬件层 + DST_IN 垂直遮罩（顶部完全不透明 → plateau×2.2 处渐变到全透明）；
 * 内容 = 与镜像同一 Bitmap 引用（零拷贝，每帧直达，无任何节流/采样）。
 *
 * 结构：
 *   VdGlassView（轮廓形变胶囊↔面板，clipToOutline）
 *     ├─ glassWrap（LAYER_TYPE_HARDWARE 离屏层：模糊内容 + DST_IN 渐变擦除）
 *     │    └─ paneImageView（全屏对齐镜像，RenderEffect 模糊）
 *     └─ textLayer（文字/退出条，不参与模糊）
 */
class VdGlassView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        const val MODE_HIDDEN = 0
        const val MODE_PILL = 1
        const val MODE_PANEL = 2
    }

    private val dp = context.resources.displayMetrics.density
    private val screenH = context.resources.displayMetrics.heightPixels
    private val screenW = context.resources.displayMetrics.widthPixels

    private val glassWrap = object : FrameLayout(context) {
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDrawForeground(canvas: Canvas) {
            super.onDrawForeground(canvas)
            // 渐变遮罩：仅在面板（或拉起中）画——顶部不透明 → 向下渐变透明
            if (mode == MODE_HIDDEN || mode == MODE_PILL) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val plateau = pillH.toFloat().coerceAtMost(h * 0.6f)
            val fadeLen = plateau * 2.2f
            val sc = canvas.saveLayer(0f, 0f, w, h, null)
            maskPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            maskPaint.shader = if (!inverted) {
                LinearGradient(0f, 0f, 0f, fadeLen,
                    intArrayOf(Color.WHITE, 0xB3FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, plateau / fadeLen.coerceAtLeast(1f), 1f),
                    Shader.TileMode.CLAMP)
            } else {
                LinearGradient(0f, h, 0f, h - fadeLen,
                    intArrayOf(Color.WHITE, 0xB3FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, plateau / fadeLen.coerceAtLeast(1f), 1f),
                    Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, w, h, maskPaint)
            maskPaint.xfermode = null
            maskPaint.shader = null
            canvas.restoreToCount(sc)
        }
    }
    private val pane = ImageView(context)
    private val textLayer = TextLayer(context)

    var mode = MODE_HIDDEN
        private set
    var progress = 0f
        private set
    private var pillW = (230 * dp).toInt()
    private var pillH = (56 * dp).toInt()
    private var inverted = false
    private var animator: ValueAnimator? = null
    private var blurPx = 48f * dp

    private val morphPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val p = outlinePath()
                if (p != null) outline.setPath(p) else outline.setRect(0, 0, view.width, view.height)
            }
        }
        pane.scaleType = ImageView.ScaleType.FIT_CENTER
        if (Build.VERSION.SDK_INT >= 31) {
            pane.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
        }
        glassWrap.addView(pane, LayoutParams(LayoutParams.MATCH_PARENT, screenH))
        addView(glassWrap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(textLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.GONE
    }

    /** 每帧实时帧直达（与镜像同源位图，零拷贝零节流） */
    fun setLiveFrame(b: Bitmap) {
        pane.setImageBitmap(b)
    }

    fun showPill(pw: Int, ph: Int) {
        animator?.cancel()
        mode = MODE_PILL
        pillW = pw
        pillH = ph
        inverted = GuardService.instance?.isInverted() ?: false
        progress = 0f
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = ph
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        alignPane()
        setBlurRadius(28f * dp)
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
        (layoutParams as? LayoutParams)?.let {
            it.width = LayoutParams.MATCH_PARENT
            it.height = halfH
            it.gravity = if (inverted) Gravity.BOTTOM else Gravity.TOP
            layoutParams = it
        }
        alignPane()
        setBlurRadius(48f * dp)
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

    /** 触点是否落在胶囊形体内（±padDp 容差） */
    fun hitPill(x: Float, y: Float, padDp: Float): Boolean {
        val pad = padDp * dp
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val cx = loc[0] + width / 2f
        val y0 = loc[1].toFloat()
        val half = pillW / 2f + pad
        return x >= cx - half && x <= cx + half && y >= y0 - pad && y <= y0 + height + pad
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        // 胶囊模式：只有胶囊形体区域消费触摸（其余透传给镜像转发链路）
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
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    onEnd?.invoke()
                }
            })
        }
        animator = a
        a.start()
    }

    private fun setBlurRadius(px: Float) {
        if (Math.abs(px - blurPx) < 1f) return
        blurPx = px
        if (Build.VERSION.SDK_INT >= 31) {
            pane.setRenderEffect(RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP))
        }
    }

    private fun alignPane() {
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

    /** 文字层：胶囊文本 / 面板标题副标题 / 退出条（不参与模糊） */
    private inner class TextLayer(ctx: Context) : View(ctx) {
        var progress = 0f
            set(v) { field = v; invalidate() }

        private val pillText = context.getString(R.string.island_pill_text)
        private val title = context.getString(R.string.island_expanded_title)
        private val sub = context.getString(R.string.island_expanded_sub)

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

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || mode == MODE_HIDDEN) return
            if (mode == MODE_PILL) {
                val cx = w / 2f
                canvas.drawText(pillText, cx, h / 2f - pillPaint.textSize / 3f, pillPaint)
                return
            }
            // 面板：标题/副标题随进度淡入（顶部平台区内），退出条在远端边缘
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
            // 退出条：面板远端边缘中线小横条
            val barW = 64f * dp
            val barH = 4f * dp
            val barY = if (!inverted) h - 7f * dp else 7f * dp
            morphPaint.color = applyAlpha(Color.WHITE, 0.28f)
            canvas.drawRoundRect(
                android.graphics.RectF(w / 2f - barW / 2f, barY - barH / 2f, w / 2f + barW / 2f, barY + barH / 2f),
                barH / 2f, barH / 2f, morphPaint
            )
        }

        private fun applyAlpha(color: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
            return (a shl 24) or (color and 0x00FFFFFF)
        }
    }
}
