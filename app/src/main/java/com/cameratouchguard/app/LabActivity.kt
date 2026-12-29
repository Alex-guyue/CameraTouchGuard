package com.cameratouchguard.app

import android.content.Intent
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cameratouchguard.app.guard.GuardService
import com.cameratouchguard.app.ErrorLog
import com.cameratouchguard.app.guard.ShellRunner
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 实验室功能（子菜单页）：承载高风险/实验性特性。
 *
 * 1) 实时模糊背景：MediaProjection 屏幕采集（需系统投屏授权，会话期间系统有投屏提示），
 *    防误触期间以低分辨率(1/6)持续采集底层画面，帽区模糊实时流转。
 *    所有检测模式可用（不依赖 Shizuku）；关闭即停止采集。
 *
 * v0.2.8o 列表组件重构：卡片 XML 仅保留空容器，所有子选项视图一律经 [addOption]
 * 统一加入（行结构/分隔线/字号/边距由单一来源生成）——杜绝手写 XML 重复块导致的
 * 孤儿选项与嵌套错位问题。
 */
class LabActivity : AppCompatActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            prefs.realtimeBlur = true
            sw.isChecked = true
            // 授权结果即时交给前台服务使用（Android 14+ 要求 FGS 先行再 getMediaProjection）
            startForegroundService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_PROJECTION)
                    .putExtra(GuardService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(GuardService.EXTRA_RESULT_DATA, data)
            )
        } else {
            prefs.realtimeBlur = false
            sw.isChecked = false
        }
    }

    private lateinit var sw: MaterialSwitch

    private val dpf get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * dpf).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lab)
        setTitle(R.string.lab_title)

        val labListBlur = findViewById<LinearLayout>(R.id.labListBlur)
        val labListVd = findViewById<LinearLayout>(R.id.labListVd)

        // ===== 卡片一：实时模糊背景 =====
        sw = addOption(labListBlur,
            getString(R.string.lab_realtime_blur),
            getString(R.string.lab_realtime_blur_desc),
            prefs.realtimeBlur, titleBig = true) { _, checked ->
            if (checked) {
                // v0.2.8o 关键修复：先落盘 true 再分流——此前仅在苏库/ROOT 分支落盘，
                // 若开关时刻服务未跑（通道=NONE）走授权流且授权未完成，开关会被落盘
                // 为 false（UI 显示开、实际关）→ 武装期永远不启动实时管线（用户实测
                // "重开开关也没用"+日志截图路径仍在跑的元凶）
                prefs.realtimeBlur = true
                // 苏库/ROOT 通道：shell screenrecord 裸流，零授权零弹窗（用户定案）；
                // 仅无通道时才走系统 MediaProjection 授权流
                if (ShellRunner.channel == ShellRunner.Channel.SHIZUKU ||
                    ShellRunner.channel == ShellRunner.Channel.ROOT) {
                    ErrorLog.log("Lab", "苏库通道实时模糊：shell 录屏管线，无需授权")
                    startService(Intent(this, GuardService::class.java)
                        .setAction(GuardService.ACTION_SHELL_LIVE).putExtra("enable", true))
                } else {
                    // 每次开启都需要一次投屏授权（MediaProjection 令牌一次性）
                    val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                }
            } else {
                prefs.realtimeBlur = false
                startService(Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_SHELL_LIVE).putExtra("enable", false))
                startService(Intent(this, GuardService::class.java).setAction(GuardService.ACTION_PROJECTION_STOP))
            }
        }

        // ===== 卡片二：虚拟屏相关 =====
        addOption(labListVd,
            getString(R.string.lab_vd_title),
            getString(R.string.lab_vd_desc),
            if (prefs.virtualDisplayTouched) prefs.virtualDisplayMode else ShellRunner.channel == ShellRunner.Channel.SHIZUKU,
            titleBig = true) { _, checked ->
            prefs.virtualDisplayMode = checked
            ErrorLog.log("Lab", "虚拟屏模式已" + (if (checked) "开启" else "关闭") + "（武装中即时生效）")
            startService(Intent(this, GuardService::class.java).setAction(GuardService.ACTION_VD_REFRESH))
        }

        addOption(labListVd,
            "镜像红蓝互换",
            "色彩异常时强制 R/B 通道对调；一般保持关闭（自动自检处理）",
            getSharedPreferences("vd_color", MODE_PRIVATE).getBoolean("vd_swap_manual", false)) { _, checked ->
            val sp = getSharedPreferences("vd_color", MODE_PRIVATE)
            sp.edit().putBoolean("vd_swap_manual", checked).commit()
            sp.edit().putBoolean("swap", checked).commit()
            ErrorLog.log("Lab", "镜像红蓝互换手动覆盖：" + (if (checked) "开（强制对调）" else "关（回到自动自检）"))
            GuardService.instance?.applyManualSwap(checked)
        }

        addOption(labListVd,
            "调试探针落盘（PNG）",
            "VD 采集探针图片存入相册 Pictures/CTG（默认关）",
            prefs.probeDump) { _, checked -> prefs.probeDump = checked }

        addOption(labListVd,
            "玻璃管线 A/B（开=开源库）",
            "关=内置 AGSL 链。切换后重启虚拟屏生效",
            prefs.libGlassOn) { _, checked -> prefs.libGlassOn = checked }

        addOption(labListVd,
            "采集软解（CPU 烘焙链）",
            "开=久经验证软解链（推荐）；关=GPU 直采实验链。重启虚拟屏生效",
            prefs.vdSoftDecode) { _, checked -> prefs.vdSoftDecode = checked }
    }

    // ===== v0.2.8o 统一选项行构建（单一来源，禁止再手写 XML 重复块） =====

    /** 追加一个"标题+描述+开关"选项行（容器内自动补分隔线），返回该开关便于外部改 isChecked */
    private fun addOption(
        container: LinearLayout,
        title: String,
        desc: String,
        checked: Boolean,
        titleBig: Boolean = false,
        onChecked: (MaterialSwitch, Boolean) -> Unit
    ): MaterialSwitch {
        if (container.childCount > 0) container.addView(makeDivider())

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (titleBig) 16f else 14f)
            typeface = if (titleBig) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else Typeface.SANS_SERIF
        })
        textCol.addView(TextView(this).apply {
            text = desc
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            // v0.2.8o 动态 Material 取色（此前硬编码白色，浅色主题下不可读）
            setTextColor(try {
                com.google.android.material.color.MaterialColors.getColor(
                    this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            } catch (_: Throwable) {
                val tv = TypedValue()
                theme.resolveAttribute(android.R.attr.textColorSecondary, tv, true)
                tv.data
            })
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        })
        row.addView(textCol)

        val swRow = MaterialSwitch(this).apply { isChecked = checked }
        row.addView(swRow)
        container.addView(row)

        swRow.setOnCheckedChangeListener { _, c -> onChecked(swRow, c) }
        return swRow
    }

    private fun makeDivider(): View = View(this).apply {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.listDivider, tv, true)
        if (tv.resourceId != 0) setBackgroundResource(tv.resourceId) else setBackgroundColor(0x1F888888)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    private val prefs by lazy { Prefs(this) }
}
