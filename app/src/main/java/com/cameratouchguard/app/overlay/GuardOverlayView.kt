package com.cameratouchguard.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.cameratouchguard.app.guard.PullTarget

/**
 * v0.3.0 悬浮窗重构（用户定案）：删除全部玻璃/AGSL/底图管线样式代码，只保留核心形态。
 *
 * 层级（单窗口形变，胶囊↔面板同一实例）：
 *   [body 黑底绘制(最底)] + [blurSlot 实时模糊占位(ImageView，无流=黑)] + [文案层(最顶)]
 *
 * 核心原则：
 *   - 无流/效果缺失 = 整体黑（blurSlot 黑底占位，无任何回退路径）
 *   - 文案避开摄像头挖孔：胶囊窗口 y 下移至挖孔之下（topGap），面板文案起始同 topGap 之下
 *   - 不透明度暂不接线；模糊仅占位（blurSlot），将来由实时模糊管线喂帧
 */
class GuardOverlayView(context: Context) : FrameLayout(context), PullTarget {

    companion object {
        private const val DARK = 0xFF18181C.toInt()
    }

    /** 屏幕顶部安全间隙（状态栏+摄像头挖孔区，px）：胶囊与面板文案都避开此区 */
    var topGapPx: Float = 0f
        set(value) { field = value; layoutByProgress(); invalidate() }

    /** 面板高度（px）：由 GuardService 按半屏设定 */
    var panelHeightPx: Int = 0
        set(value) { field = value; layoutByProgress(); invalidate() }

    private var bottomAnchored = false
    private var blurAmount = 0.72f  // 预留：暂不接线

    /** 展开进度：0=胶囊，1=全幅面板 */
    var progress = 0f
        private set

    private var animator: ValueAnimator? = null
    private val expandEase = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val collapseEase = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private val dp = resources.displayMetrics.density

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** 实时模糊占位：无流=黑；有流=GuardService 经 setLiveFrame 喂帧；
     *  圆角裁剪跟随形变半径（无裁剪时直角背景会盖住 body 圆角 → 视觉直角） */
    val blurSlot: ImageView = ImageView(context).apply {
        setBackgroundColor(DARK)
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height,
                    lerp(view.height / 2f, 34f * resources.displayMetrics.density,
                        (parent as? GuardOverlayView)?.progress ?: 0f))
            }
        }
    }

    private val body = BodyView(context)

    private val pillText = TextView(context).apply {
        text = "防误触"
        setTextColor(0xE6FFFFFF.toInt())
        textSize = 13f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
    }

    private val titleText = TextView(context).apply {
        text = "已启用防误触"
        setTextColor(0xF2FFFFFF.toInt())
        textSize = 16f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        visibility = INVISIBLE
    }

    private val subText = TextView(context).apply {
        text = "手掌已屏蔽上半屏触摸"
        setTextColor(0xB3FFFFFF.toInt())
        textSize = 12f
        visibility = INVISIBLE
    }

    init {
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(blurSlot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(pillText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(titleText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(subText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    /** 模糊度滑块值（暂不接线，保留设置接口） */
    fun setBlurAmount(v: Float) {
        blurAmount = v.coerceIn(0f, 1f)
    }

    fun setBottomAnchored(v: Boolean) {
        bottomAnchored = v
        layoutByProgress()
        invalidate()
    }

    /** 实时帧喂入（占位实现：直接显示原始画面；将来替换为模糊烘焙输出）。
     *  黑底恒定打底：帧走 foreground——帧内容异常/透明区域也显示为黑，绝不透出窗口底下内容 */
    fun setLiveFrame(bmp: android.graphics.Bitmap?) {
        if (bmp == null || bmp.isRecycled) {
            clearLiveFrame()
        } else {
            blurSlot.setForeground(BitmapDrawable(resources, bmp))
        }
    }

    /** 无流/停止：恢复整体黑 */
    fun clearLiveFrame() {
        blurSlot.setForeground(null)
        blurSlot.setBackgroundColor(DARK)
    }

    // ===== 形变（PullTarget）=====

    override fun setPullProgress(p: Float) {
        animator?.cancel()
        setProgressInternal(p.coerceIn(0f, 1f))
    }

    override fun expand() = animateTo(1f, 320L, expandEase)

    override fun collapse(onEnd: (() -> Unit)?) = animateTo(0f, 280L, collapseEase, onEnd)

    fun setProgressDirect(p: Float) = setProgressInternal(p.coerceIn(0f, 1f))

    private fun animateTo(target: Float, dur: Long, ease: PathInterpolator, onEnd: (() -> Unit)? = null) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = dur
            interpolator = ease
            addUpdateListener { setProgressInternal(it.animatedValue as Float) }
            if (onEnd != null) {
                addListener(object : android.animation.Animator.AnimatorListener {
                    override fun onAnimationEnd(a: android.animation.Animator) = onEnd()
                    override fun onAnimationStart(a: android.animation.Animator) {}
                    override fun onAnimationCancel(a: android.animation.Animator) {}
                    override fun onAnimationRepeat(a: android.animation.Animator) {}
                })
            }
            start()
        }
    }

    private fun setProgressInternal(p: Float) {
        progress = p
        layoutByProgress()
        // v0.3.3 精准重绘：body 自绘形变主体，直接 invalidate body 确保每帧上屏
        body.invalidate()
        blurSlot.invalidateOutline()
        invalidate()
    }

    /** 形状矩形：胶囊(230×56dp，挖孔下)↔面板(全宽×panelHeight，贴锚定边) */
    private fun shapeRect(w: Float, h: Float, p: Float): RectF {
        val capW = 230f * dp
        val capH = 56f * dp
        val capLeft = (w - capW) / 2f
        val capTop = if (bottomAnchored) 8f * dp else topGapPx
        val panelTop = if (bottomAnchored) h - panelHeightPx.toFloat() else 0f
        return RectF(
            lerp(capLeft, 0f, p),
            lerp(capTop, panelTop, p),
            lerp(capLeft + capW, w, p),
            lerp(capTop + capH, panelTop + panelHeightPx.toFloat(), p)
        )
    }

    private fun layoutByProgress() {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val r = shapeRect(w.toFloat(), h.toFloat(), progress)
        val slp = blurSlot.layoutParams as LayoutParams
        val nl = r.left.toInt(); val nt = r.top.toInt()
        val nw = r.width().toInt(); val nh = r.height().toInt()
        // v0.3.3 布局变化检测：尺寸没变就不重设 layoutParams——触摸洪流中每帧
        // requestLayout 会触发 measure/layout 风暴，吞掉渲染帧（跟手动画缺失嫌疑）
        if (slp.leftMargin != nl || slp.topMargin != nt || slp.width != nw || slp.height != nh) {
            slp.leftMargin = nl; slp.topMargin = nt; slp.width = nw; slp.height = nh
            blurSlot.layoutParams = slp
        }
        blurSlot.invalidateOutline()

        val textInCapsule = progress < 0.5f
        pillText.visibility = if (textInCapsule) VISIBLE else INVISIBLE
        titleText.visibility = if (!textInCapsule && progress > 0.55f) VISIBLE else INVISIBLE
        subText.visibility = if (!textInCapsule && progress > 0.55f) VISIBLE else INVISIBLE
        if (textInCapsule) {
            pillText.x = r.left + (r.width() - pillText.measuredWidth) / 2f
            pillText.y = r.top + (r.height() - pillText.measuredHeight) / 2f
        } else {
            // 文案起始=挖孔下方（topGap 之下 12dp）；inverted=贴锚定边对称位置
            val baseY = if (bottomAnchored) r.bottom - topGapPx - 44f * dp else r.top + topGapPx + 12f * dp
            titleText.x = (w - titleText.measuredWidth) / 2f
            titleText.y = baseY
            subText.x = (w - subText.measuredWidth) / 2f
            subText.y = baseY + 30f * dp
        }
    }

    /** 黑底+退出条绘制层（最底层；blurSlot 叠于其上=黑/实时帧；文案最顶） */
    private inner class BodyView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        private var firstDrawLogged = false

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w == 0 || h == 0) return
            val r = shapeRect(w.toFloat(), h.toFloat(), progress)
            if (!firstDrawLogged) {
                firstDrawLogged = true
                android.util.Log.i("Guard", "占位视图首帧绘制: w=" + w + " h=" + h +
                    " progress=" + progress + " 黑底色=" + Integer.toHexString(DARK) +
                    " rect=" + r.toString())
            }
            val radius = lerp(r.height() / 2f, 34f * dp, progress)
            paint.style = Paint.Style.FILL
            paint.color = DARK
            canvas.drawRoundRect(r, radius, radius, paint)
            drawExitBar(canvas, r)
        }

        /** 上滑退出指示条：贴在形态底端边缘 */
        private fun drawExitBar(canvas: Canvas, r: RectF) {
            val barW = 134f * dp
            val barH = 2.5f * dp
            val barCy = r.bottom - 7f * dp
            val barRect = RectF(r.centerX() - barW / 2f, barCy - barH / 2f, r.centerX() + barW / 2f, barCy + barH / 2f)
            paint.style = Paint.Style.FILL
            paint.color = 0x9EEBEEF5.toInt()
            canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, paint)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        layoutByProgress()
    }
}
