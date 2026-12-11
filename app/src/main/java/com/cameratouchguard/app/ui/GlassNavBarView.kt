package com.cameratouchguard.app.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.animation.OvershootInterpolator
import com.cameratouchguard.app.R

/**
 * v0.2.2 液态玻璃底部导航栏（MD3 结构基底 + 玻璃外观 + 滑动药丸指示）。
 * 三个槽位（主页/权限/设置）+ 一枚在槽位间带回弹滑动的玻璃药丸。
 * 全部代码构建（本机 ROM 对 XML 属性映射有兼容缺陷，程序化最稳）。
 */
class GlassNavBarView(context: Context) : FrameLayout(context) {

    private val dp = resources.displayMetrics.density
    private val icons = listOf(
        R.drawable.ic_nav_home,
        R.drawable.ic_nav_perms,
        R.drawable.ic_nav_settings
    )
    private val labels = listOf("主页", "权限", "设置")

    private val slots = ArrayList<ViewGroup>(3)
    private val iconViews = ArrayList<ImageView>(3)
    private val labelViews = ArrayList<TextView>(3)
    private val indicator = View(context)
    private val pill = GradientDrawable()
    private var selected = -1
    private var primary = Color.BLACK
    private var container = 0
    private var inactive = Color.GRAY
    var onSelect: ((Int) -> Unit)? = null

    init {
        // 滑动药丸（MD3 active indicator 语义，玻璃高光观感）
        pill.cornerRadius = 17f * dp
        indicator.background = pill
        addView(
            indicator, FrameLayout.LayoutParams(
                (56f * dp).toInt(), (34f * dp).toInt(), Gravity.TOP
            )
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6f * dp).toInt(), 0, (8f * dp).toInt())
        }
        labels.forEachIndexed { i, label ->
            val slot = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val iv = ImageView(context).apply {
                setImageResource(icons[i])
                layoutParams = LinearLayout.LayoutParams((24f * dp).toInt(), (24f * dp).toInt())
            }
            val tv = TextView(context).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, (4f * dp).toInt(), 0, 0)
            }
            slot.addView(iv)
            slot.addView(tv)
            slot.setOnClickListener { select(i) }
            row.addView(slot)
            slots.add(slot)
            iconViews.add(iv)
            labelViews.add(tv)
        }
        addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        post { select(0, animate = false) }
    }

    /** 宿主注入动态取色（MaterialColors 读取，保持 Material You 跟随系统） */
    fun setColorScheme(primary: Int, container: Int, inactive: Int) {
        this.primary = primary
        this.container = container
        this.inactive = inactive
        if (selected >= 0) select(selected, animate = false)
    }

    fun select(index: Int, animate: Boolean = true) {
        selected = index
        iconViews.forEachIndexed { i, iv ->
            iv.setColorFilter(if (i == index) primary else inactive)
        }
        labelViews.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == index) primary else inactive)
        }
        pill.setColor(container)
        post {
            val slot = slots.getOrNull(index) ?: return@post
            val target = slot.left + slot.width / 2f - 28f * dp
            if (indicator.translationX == 0f && !animate) {
                indicator.translationX = target
                return@post
            }
            if (animate) {
                ObjectAnimator.ofFloat(indicator, "translationX", indicator.translationX, target).apply {
                    interpolator = OvershootInterpolator(0.9f)
                    duration = 300
                    start()
                }
            } else {
                indicator.translationX = target
            }
        }
    }
}
