package com.cameratouchguard.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import com.cameratouchguard.app.R

/**
 * "流体云"悬浮窗（自实现灵动岛），容器内三层子视图：
 *
 *  1. body —— 主体：胶囊(收起态) / 展开面板"不透明段"（与模糊帽对接的实色区）
 *  2. cap  —— 模糊帽：展开面板朝屏幕边缘一侧的 1/3 区域，
 *             RenderEffect 渐变模糊 + 沿展开方向渐变透明（远端不透明，靠屏中一侧淡出），
 *             与不透明主体在"接缝"处平滑对接
 *  3. text —— 文本层：置于模糊帽之上，避免文字被模糊
 *
 * 动画规格：
 *  - 展开/收起 = 胶囊 ⇄ 面板的形变（进度插值），贝塞尔曲线缓动
 *    （展开 PathInterpolator(0.2f, 0f, 0f, 1f)，收起 (0.4f, 0f, 0.2f, 1f)）
 *  - 容器出现/消失 = 放大缩小 + 渐入渐出（流体云范式）
 *  - 手动下拉手势：setPullProgress(p) 直接设进度（不做插值），动画严格跟手
 */
class DynamicIslandView(context: Context) : FrameLayout(context) {

    private val pillText = context.getString(R.string.island_pill_text)
    private val expandedTitle = context.getString(R.string.island_expanded_title)
    private val expandedSub = context.getString(R.string.island_expanded_sub)

    private val dp = resources.displayMetrics.density
    private val body = BodyView(context)
    private val cap = CapView(context)
    private val text = TextViewLayer(context)

    /** 贝塞尔缓动：展开用快起缓收，收起用对称缓动 */
    private val expandEase = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val collapseEase = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    private var progress = 0f
    private var animator: ValueAnimator? = null
    private var opacity = 0.72f
    private var bottomAnchored = false

    /** 展开进度变化回调（由 body/cap/text 同步消费） */
    private fun setProgressInternal(p: Float, animateScale: Boolean) {
        progress = p.coerceIn(0f, 1f)
        body.setProgress(progress)
        cap.setProgress(progress)
        text.setProgress(progress)
        if (!animateScale) invalidateChildren()
    }

    /** 手动下拉：跳过插值，直接跟手 */
    fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgressInternal(p, animateScale = false)
    }

    /** 胶囊 ⇄ 面板 展开动画 */
    fun expand(onEnd: (() -> Unit)? = null) {
        animateTo(1f, 320L, expandEase, onEnd)
    }

    /** 面板 ⇄ 胶囊 收起动画（同样的形变形式，方向相反） */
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
                setProgressInternal(it.animatedValue as Float, animateScale = false)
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

    /** 流体云出现：放大缩小 + 渐入 */
    fun showFluid() {
        animate().cancel()
        alpha = 0f
        scaleX = 0.78f
        scaleY = 0.78f
        // attach 并完成首次布局后再起动画，避免首帧直接透出终态（无渐入）
        post {
            animate()
                .scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(220L)
                .setInterpolator(expandEase)
                .start()
        }
    }

    /** 流体云消失：缩小 + 渐出（结束时可回调移除窗口） */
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

    fun setOpacity(v: Float) {
        opacity = v
        body.opacity = v
        cap.opacity = v
        invalidateChildren()
    }

    fun setBottomAnchored(v: Boolean) {
        bottomAnchored = v
        body.bottomAnchored = v
        cap.bottomAnchored = v
        text.bottomAnchored = v
        invalidateChildren()
    }

    /** 待命胶囊态（呼吸微光） */
    fun onShownAsPill() {
        body.startBreath()
        invalidateChildren()
    }

    private fun invalidateChildren() {
        body.invalidate(); cap.invalidate(); text.invalidate()
    }

    init {
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(cap, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // 模糊帽：RenderEffect 渐变模糊（增强）；部分 ROM 不支持时静默降级，
        // 视觉由 CapView 自绘的渐变+光晕兜底，不会因此失去"云"形态
        try {
            cap.setRenderEffect(
                RenderEffect.createBlurEffect(18f * dp, 18f * dp, Shader.TileMode.CLAMP)
            )
        } catch (_: Throwable) {
        }
    }

    // ---------------- 公共几何计算 ----------------

    /**
     * 计算当前进度下的面板矩形（相对容器）。
     * p=0：胶囊矩形；p=1：整屏宽面板矩形。
     */
    internal fun panelRect(w: Int, h: Int, p: Float): RectF {
        val capsuleW = 230f * dp
        val capsuleH = 56f * dp
        val topMargin = 10f * dp
        // 胶囊窗口高度正好等于胶囊高：边距取 0（不裁底）；面板窗口则留 10dp 边距
        val margin = ((h - capsuleH) / 2f).coerceIn(0f, topMargin)
        val capTop = if (bottomAnchored) h - capsuleH - margin else margin
        val capLeft = (w - capsuleW) / 2f
        // 收起矩形（胶囊）
        val capRect = RectF(capLeft, capTop, capLeft + capsuleW, capTop + capsuleH)
        // 展开矩形（面板：全宽、占容器全高，朝屏幕边缘对齐）
        val panelRect = RectF(0f, 0f, w.toFloat(), h.toFloat())
        // 插值
        return RectF(
            lerp(capRect.left, panelRect.left, p),
            lerp(capRect.top, panelRect.top, p),
            lerp(capRect.right, panelRect.right, p),
            lerp(capRect.bottom, panelRect.bottom, p)
        )
    }

    internal fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    // ================= 主体（胶囊 + 不透明面板段） =================

    internal inner class BodyView(ctx: Context) : View(ctx) {
        var opacity = 0.72f
        var bottomAnchored = false

        private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * resources.displayMetrics.density
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private var breath = 0f
        private val breathAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                breath = it.animatedValue as Float
                if (progress < 0.05f) invalidate()
            }
        }

        fun startBreath() {
            if (!breathAnim.isRunning) breathAnim.start()
        }

        fun setProgress(p: Float) {
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = panelRect(w, h, progress)
            val radius = lerp(r.height() / 2f, 34f * dp, progress)
            val a = opacity

            if (progress < 0.05f) {
                // 收起态胶囊：呼吸微光
                val base = (a * 255f).toInt()
                val alpha = (base * (0.88f + 0.12f * breath)).toInt()
                pillPaint.color = applyAlpha(Color.argb(255, 24, 24, 28), alpha / 255f)
                canvas.drawRoundRect(r, radius, radius, pillPaint)
                val ty = r.centerY() - (textPaint.fontMetrics.ascent + textPaint.fontMetrics.descent) / 2f
                canvas.drawText(pillText, r.centerX(), ty, textPaint)
                return
            }

            // 展开态：不透明主体 = 面板中"模糊帽以下"的部分
            // 模糊帽占面板高度的 1/3，主体从接缝往下到面板远端
            val capFraction = 1f / 3f
            val seamY = when {
                bottomAnchored -> r.bottom - r.height() * capFraction   // 底部模式：帽在底部 1/3
                else -> r.top + r.height() * capFraction                 // 顶部模式：帽在上部 1/3
            }
            val bodyTop = if (bottomAnchored) r.top else seamY
            val bodyBottom = if (bottomAnchored) seamY else r.bottom
            if (bodyBottom > bodyTop + 1f) {
                val bodyRect = RectF(r.left, bodyTop, r.right, bodyBottom)
                // 主体：接缝处完全实色（对接模糊帽），向面板远端柔和
                panelPaint.color = applyAlpha(Color.argb(255, 24, 24, 28), a)
                canvas.drawRoundRect(bodyRect, radius, radius, panelPaint)
            }
        }
    }

    // ================= 模糊帽（面板朝屏幕边缘 1/3，渐变透明对接主体） =================

    internal inner class CapView(ctx: Context) : View(ctx) {
        var opacity = 0.72f
        var bottomAnchored = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setProgress(p: Float) = invalidate()

        override fun onDraw(canvas: Canvas) {
            if (progress < 0.12f) return
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = panelRect(w, h, progress)
            val radius = lerp(r.height() / 2f, 34f * dp, progress)
            // 帽区透明度随展开进度渐入（收起时无帽）
            val capAlpha = ((progress - 0.12f) / 0.5f).coerceIn(0f, 1f) * opacity
            // 帽区矩形：面板朝屏幕边缘一侧的 1/3，向接缝方向多延伸 12dp 以便与主体柔和交叠
            val capFraction = 1f / 3f
            val blend = 12f * dp
            val capTop: Float
            val capBottom: Float
            if (bottomAnchored) {
                capBottom = r.bottom + blend
                capTop = r.bottom - r.height() * capFraction
            } else {
                capTop = r.top - blend
                capBottom = r.top + r.height() * capFraction
            }
            val capRect = RectF(r.left, capTop, r.right, capBottom)
            // 模拟模糊光晕：向屏幕边缘方向逐层扩大的半透明圆角矩形（RenderEffect 不可用时兜底"云感"）
            val haloAlphas = floatArrayOf(0.16f, 0.30f, 0.45f)
            val haloGrow = floatArrayOf(18f * dp, 12f * dp, 6f * dp)
            for (i in haloAlphas.indices) {
                val hr = RectF(
                    capRect.left - haloGrow[i],
                    if (bottomAnchored) capRect.top - haloGrow[i] * 0.4f else capRect.top - haloGrow[i],
                    capRect.right + haloGrow[i],
                    if (bottomAnchored) capRect.bottom + haloGrow[i] else capRect.bottom + haloGrow[i] * 0.4f
                )
                paint.shader = null
                paint.color = applyAlpha(
                    Color.argb(255, 24, 24, 28),
                    capAlpha * haloAlphas[i]
                )
                canvas.drawRoundRect(hr, radius, radius, paint)
            }
            // 主体渐变：屏幕边缘侧接近实色，接缝侧渐变到透明（"边缘逐渐透明，对接不透明滑块"）
            val y0 = if (bottomAnchored) capRect.bottom else capRect.top
            val y1 = if (bottomAnchored) capRect.top else capRect.bottom
            paint.shader = LinearGradient(
                0f, y0, 0f, y1,
                applyAlpha(Color.argb(255, 24, 24, 28), capAlpha),
                applyAlpha(Color.argb(255, 24, 24, 28), 0f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(capRect, radius, radius, paint)
        }
    }

    // ================= 文本层（模糊帽之上，保证文字清晰） =================

    internal inner class TextViewLayer(ctx: Context) : View(ctx) {
        var bottomAnchored = false
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f * resources.displayMetrics.density
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB3FFFFFF.toInt()
            textSize = 12f * resources.displayMetrics.density
            textAlign = Paint.Align.CENTER
        }

        fun setProgress(p: Float) = invalidate()

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = panelRect(w, h, progress)
            val cx = r.centerX()
            if (progress < 0.05f) {
                // 收起态文本由 body 绘制（胶囊内）
                return
            }
            // 展开标题/副标题：置于接缝下方（不透明主体上缘），随展开进度淡入
            val a = ((progress - 0.55f) / 0.35f).coerceIn(0f, 1f)
            if (a <= 0f) return
            val capFraction = 1f / 3f
            val textTop = if (bottomAnchored) {
                r.bottom - r.height() * capFraction - 30f * dp
            } else {
                r.top + r.height() * capFraction + 22f * dp
            }
            val dy1 = if (bottomAnchored) -0f else 16f * dp
            val dy2 = if (bottomAnchored) 20f * dp else 38f * dp
            canvas.saveLayerAlpha(r.left, r.top, r.right, r.bottom, (255f * a).toInt())
            canvas.drawText(expandedTitle, cx, textTop + dy1, titlePaint)
            canvas.drawText(expandedSub, cx, textTop + dy2, subPaint)
            canvas.restore()
        }
    }

    private fun applyAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}
