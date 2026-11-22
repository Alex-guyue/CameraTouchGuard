package com.cameratouchguard.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.PathInterpolator
import com.cameratouchguard.app.R

/**
 * 自实现灵动岛效果：
 *  - 收起态：顶部居中胶囊（呼吸微光），纯提示、无任何点击事件
 *  - 展开态：胶囊平滑变形为覆盖整个上半屏的渐变面板
 *    （顶部近乎实色 -> 底部渐变到全透明），用于提示“已启用防误触”
 *  - 退出动画：反向变形收回胶囊
 */
class DynamicIslandView(context: Context) : View(context) {

    private val pillText = context.getString(R.string.island_pill_text)
    private val expandedTitle = context.getString(R.string.island_expanded_title)
    private val expandedSub = context.getString(R.string.island_expanded_sub)

    private val baseColor = Color.parseColor("#202124")

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (0xB8FFFFFF).toInt()
        typeface = Typeface.SANS_SERIF
        textAlign = Paint.Align.CENTER
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (0xE6FFFFFF).toInt()
        typeface = Typeface.SANS_SERIF
        textAlign = Paint.Align.CENTER
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6750A4")
        style = Paint.Style.FILL
    }

    private val rect = RectF()

    /** 0 = 胶囊，1 = 全展开半屏渐变面板 */
    private var progress = 0f
    private var expandAnim: ValueAnimator? = null
    private var breathAnim: ValueAnimator? = null
    private var breath = 1f

    /** 面板顶部实色区不透明度（设置页可调 0.30~0.95） */
    private var opacity = 0.72f

    /** 上下反转：胶囊/面板锚定到视图底部（屏蔽下半屏时使用） */
    private var bottomAnchored = false

    fun setBottomAnchored(b: Boolean) {
        bottomAnchored = b
        invalidate()
    }

    private var dp = 1f

    init {
        dp = resources.displayMetrics.density
        titlePaint.textSize = 17f * dp
        subPaint.textSize = 12f * dp
        pillTextPaint.textSize = 12.5f * dp
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setOpacity(v: Float) {
        opacity = v.coerceIn(0.30f, 0.95f)
        invalidate()
    }

    /** 展开为半屏渐变面板（启用拦截时调用） */
    fun expand() {
        stopBreath()
        animateTo(1f, 380L, PathInterpolator(0.2f, 0f, 0f, 1f))
    }

    /** 收回胶囊（手掌取消时调用，退出动画） */
    fun collapse() {
        animateTo(0f, 260L, PathInterpolator(0.4f, 0f, 1f, 1f))
    }

    private fun animateTo(target: Float, dur: Long, interpolator: android.view.animation.Interpolator) {
        expandAnim?.cancel()
        expandAnim = ValueAnimator.ofFloat(progress, target).apply {
            duration = dur
            interpolator.let { setInterpolator(it) }
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startBreath() {
        if (breathAnim != null) return
        breathAnim = ValueAnimator.ofFloat(0.82f, 1f).apply {
            duration = 1500
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                breath = it.animatedValue as Float
                if (progress < 0.02f) invalidate()
            }
            start()
        }
    }

    private fun stopBreath() {
        breathAnim?.cancel()
        breathAnim = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopBreath()
        expandAnim?.cancel()
    }

    /** 垂直镜像坐标：bottomAnchored 时把绘制位置翻转到视图底部 */
    private fun fy(y: Float, h: Float): Float = if (bottomAnchored) h - y else y

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        val pillW = 196f * dp
        val pillH = 40f * dp
        val pillTop = 12f * dp

        val p = progress.coerceIn(0f, 1f)
        // 宽高 & 顶边 & 圆角插值
        val curW = lerp(pillW, w, p)
        val curTop = lerp(pillTop, 0f, p)
        val curH = lerp(pillH, h, p)
        val topR = lerp(20f * dp, 0f, p)
        val bottomR = lerp(20f * dp, 30f * dp, p)

        val left = (w - curW) / 2f
        val bottom = curTop + curH
        val mapTop = fy(curTop, h)
        val mapBottom = fy(bottom, h)
        rect.set(left, minOf(mapTop, mapBottom), left + curW, maxOf(mapTop, mapBottom))

        // 渐变：靠屏幕边缘一端实色 -> 向屏幕中央渐变到全透明
        panelPaint.shader = LinearGradient(
            0f, mapTop, 0f, mapBottom,
            intArrayOf(
                applyAlpha(baseColor, opacity),
                applyAlpha(baseColor, opacity * 0.72f),
                applyAlpha(baseColor, 0f)
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        val path = Path().apply {
            // 反转时圆角端对调：小圆角(胶囊端)朝屏幕边缘，大圆角(淡出端)朝中央
            val edgeR = if (bottomAnchored) bottomR else topR
            val fadeR = if (bottomAnchored) topR else bottomR
            addRoundRect(
                rect,
                floatArrayOf(edgeR, edgeR, edgeR, edgeR, fadeR, fadeR, fadeR, fadeR),
                Path.Direction.CW
            )
        }
        val bodyAlpha = if (p < 0.02f) breath else 1f
        panelPaint.alpha = (255f * bodyAlpha).toInt()
        canvas.drawPath(path, panelPaint)

        if (p < 0.05f) {
            // 胶囊内容：品牌色小圆点 + 文字（与面板同步呼吸）
            val cy = curTop + pillH / 2f
            val textW = pillTextPaint.measureText(pillText)
            val dotX = (w - textW) / 2f - 10f * dp
            canvas.saveLayerAlpha(rect, (255f * bodyAlpha).toInt())
            canvas.drawCircle(dotX, fy(cy, h), 3.5f * dp, dotPaint)
            canvas.drawText(pillText, w / 2f + 6f * dp, fy(cy + 4.5f * dp, h), pillTextPaint)
            canvas.restore()
        } else {
            // 展开内容：标题 + 副标题（随展开进度淡入）
            val a = ((p - 0.6f) / 0.4f).coerceIn(0f, 1f)
            canvas.saveLayerAlpha(rect, (255f * a).toInt())
            val cx = w / 2f
            canvas.drawText(expandedTitle, cx, fy(curTop + 42f * dp, h), titlePaint)
            canvas.drawText(expandedSub, cx, fy(curTop + 64f * dp, h), subPaint)
            canvas.restore()
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun applyAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    fun onShownAsPill() {
        startBreath()
        invalidate()
    }
}
