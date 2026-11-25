package com.cameratouchguard.app

import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.cameratouchguard.app.guard.GuardService

/**
 * 设置页：灵敏度 / 悬浮窗透明度 / 传感条高度 / 白名单管理 / 检测模式状态。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var chipGroupWhitelist: ChipGroup
    private lateinit var tvMode: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        chipGroupWhitelist = findViewById(R.id.chipGroupWhitelist)
        tvMode = findViewById(R.id.tvMode)

        val tvSensitivity = findViewById<TextView>(R.id.tvSensitivity)
        val tvOpacity = findViewById<TextView>(R.id.tvOpacity)

        val sliderSensitivity = findViewById<Slider>(R.id.sliderSensitivity)
        val sliderOpacity = findViewById<Slider>(R.id.sliderOpacity)

        sliderSensitivity.value = prefs.sensitivity
        sliderOpacity.value = prefs.blurAmount

        sliderSensitivity.addOnChangeListener { _, v, fromUser ->
            prefs.sensitivity = v
            tvSensitivity.text = currentSensitivityText(v)
        }
        sliderOpacity.addOnChangeListener { _, v, _ ->
            prefs.blurAmount = v
            tvOpacity.text = currentOpacityText(v)
        }

        tvSensitivity.text = currentSensitivityText(prefs.sensitivity)
        tvOpacity.text = currentOpacityText(prefs.blurAmount)

        // 最大模糊半径输入框：IME 完成 / 失焦时校验并收敛（2~64dp，理论上限防崩溃）
        val etBlurRadius = findViewById<TextInputEditText>(R.id.etBlurRadius)
        val tvBlurRadius = findViewById<TextView>(R.id.tvBlurRadius)
        fun trimNum(v: Float): String =
            if (v == v.toInt().toFloat()) v.toInt().toString() else String.format("%.1f", v)
        fun applyBlurRadiusInput() {
            val v = etBlurRadius.text?.toString()?.toFloatOrNull()
            if (v == null) {
                etBlurRadius.setText(trimNum(prefs.blurRadiusDp))
                return
            }
            val clamped = v.coerceIn(2f, 64f)
            prefs.blurRadiusDp = clamped
            etBlurRadius.setText(trimNum(clamped))
            tvBlurRadius.text = getString(R.string.blur_radius_desc) +
                "\n当前：" + trimNum(clamped) + " dp" +
                (if (v != clamped) "（已从 " + trimNum(v) + " 收敛）" else "")
            Toast.makeText(this, "最大模糊半径：${trimNum(clamped)} dp", Toast.LENGTH_SHORT).show()
        }
        etBlurRadius.setText(trimNum(prefs.blurRadiusDp))
        tvBlurRadius.text = getString(R.string.blur_radius_desc) +
            "\n当前：" + trimNum(prefs.blurRadiusDp) + " dp"
        etBlurRadius.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyBlurRadiusInput()
                true
            } else {
                false
            }
        }
        etBlurRadius.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) applyBlurRadiusInput()
        }

        val switchInvert = findViewById<MaterialSwitch>(R.id.switchInvert)
        switchInvert.isChecked = prefs.inverted
        switchInvert.setOnCheckedChangeListener { _, checked ->
            prefs.inverted = checked
            GuardService.applyInvert()
        }

        val switchSensor = findViewById<MaterialSwitch>(R.id.switchSensor)
        switchSensor.isChecked = prefs.sensorAssist
        switchSensor.setOnCheckedChangeListener { _, checked ->
            prefs.sensorAssist = checked
            GuardService.applyInvert() // 触发窗口重排，传感器随开随关
        }

        // 传感器触发灵敏度滑块：0=仅极值（贴紧/全黑）；1=预留更大空间
        val tvSensorSens = findViewById<TextView>(R.id.tvSensorSens)
        val sliderSensorSens = findViewById<Slider>(R.id.sliderSensorSens)
        sliderSensorSens.value = prefs.sensorSensitivity
        tvSensorSens.text = currentSensorSensText(prefs.sensorSensitivity)
        sliderSensorSens.addOnChangeListener { _, v, _ ->
            prefs.sensorSensitivity = v
            tvSensorSens.text = currentSensorSensText(v)
        }
        sliderSensorSens.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                GuardService.applySensorSensitivity()
            }
        })

        findViewById<MaterialButton>(R.id.btnAddApp).setOnClickListener { showAppPicker() }
        // 实验室功能子菜单
        findViewById<View>(R.id.cardLab).setOnClickListener {
            startActivity(android.content.Intent(this, LabActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.btnRefreshMode).setOnClickListener {
            GuardService.refreshDetection()
            Toast.makeText(this, "已重新检测", Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnPrefMode).setOnClickListener { showModePicker() }
        findViewById<MaterialButton>(R.id.btnViewLogs).setOnClickListener { showLogsDialog() }
        findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener {
            ErrorLog.clear()
            Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
        }

        rebuildWhitelistChips()
    }

    override fun onResume() {
        super.onResume()
        tvMode.text = getString(R.string.mode_current, GuardBus.modeName)
        GuardBus.uiListener = { runOnUiThread { refreshMode() } }
    }

    override fun onPause() {
        if (GuardBus.uiListener != null) GuardBus.uiListener = null
        super.onPause()
    }

    private fun refreshMode() {
        tvMode.text = getString(R.string.mode_current, GuardBus.modeName)
    }

    private fun currentSensitivityText(v: Float): String =
        getString(R.string.sensitivity_desc) + "\n当前阈值：" + (v * 100).toInt() + "%"

    private fun currentSensorSensText(v: Float): String =
        getString(R.string.sensor_sens_desc) + "\n当前阈值：" + (v * 100).toInt() + "%"

    private fun currentOpacityText(v: Float): String =
        getString(R.string.opacity_desc) + "\n当前模糊程度：" + (v * 100).toInt() + "%"

    /** 首选检测模式：auto / Root / Shizuku / 无障碍 / 普通模式 */
    private fun showModePicker() {
        val names = arrayOf("自动（按优先级）", "Root", "Shizuku", "无障碍", "普通模式")
        val values = arrayOf("auto", "Root", "Shizuku", "无障碍", "普通模式")
        val cur = values.indexOf(prefs.preferredMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.mode_pick_title))
            .setSingleChoiceItems(names, cur) { d, which ->
                prefs.preferredMode = values[which]
                d.dismiss()
                GuardService.refreshDetection()
                Toast.makeText(this, "首选模式：${names[which]}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 查看运行日志（等宽字体 + 复制） */
    private fun showLogsDialog() {
        val logText = ErrorLog.dump().ifBlank { getString(R.string.logs_empty) }
        val tv = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(36, 24, 36, 24)
            setTextIsSelectable(true)
            setText(logText)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.sec_logs))
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制全部") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("guard_log", logText))
                Toast.makeText(this, R.string.logs_copied, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun rebuildWhitelistChips() {
        chipGroupWhitelist.removeAllViews()
        val set = prefs.whitelist
        if (set.isEmpty()) {
            val tv = TextView(this)
            tv.text = getString(R.string.whitelist_empty)
            chipGroupWhitelist.addView(tv)
            return
        }
        set.sorted().forEach { pkg ->
            val chip = Chip(this)
            chip.text = pkg
            chip.isCloseIconVisible = true
            chip.setOnCloseIconClickListener {
                val next = prefs.whitelist.toMutableSet()
                next.remove(pkg)
                prefs.saveWhitelist(next)
                rebuildWhitelistChips()
            }
            chipGroupWhitelist.addView(chip)
        }
    }

    // ---------------- 应用选择底部弹层 ----------------

    private data class AppInfo(
        val pkg: String,
        val label: String,
        val icon: Drawable
    )

    private inner class PickerAdapter(
        private val items: List<AppInfo>,
        private val selected: MutableSet<String>
    ) : RecyclerView.Adapter<PickerAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.ivAppIcon)
            val label: TextView = v.findViewById(R.id.tvAppLabel)
            val pkg: TextView = v.findViewById(R.id.tvAppPackage)
            val cb: MaterialCheckBox = v.findViewById(R.id.cbPick)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app, parent, false)
            return VH(v)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val item = items[position]
            h.icon.setImageDrawable(item.icon)
            h.label.text = item.label
            h.pkg.text = item.pkg
            h.cb.isChecked = item.pkg in selected
            h.itemView.setOnClickListener {
                if (item.pkg in selected) selected.remove(item.pkg) else selected.add(item.pkg)
                h.cb.isChecked = item.pkg in selected
            }
        }
    }

    private fun showAppPicker() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val selected = prefs.whitelist.toMutableSet()
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_app_picker, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvApps)
        val loading = view.findViewById<View>(R.id.loadingGroup)
        val btnConfirm = view.findViewById<MaterialButton>(R.id.btnConfirm)
        rv.layoutManager = LinearLayoutManager(this)

        // 对话框立即弹出（MD 圆形进度指示），应用列表在后台线程加载：
        // 应用较多时 queryIntentActivities + loadLabel/loadIcon 需要数秒，主线程同步加载会像"没反应"
        btnConfirm.setOnClickListener {
            prefs.saveWhitelist(selected)
            rebuildWhitelistChips()
            dialog.dismiss()
        }
        dialog.setContentView(view)
        dialog.show()

        Thread {
            val apps: List<AppInfo> = try {
                pm.queryIntentActivities(intent, 0)
                    .asSequence()
                    .mapNotNull { ri ->
                        val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                        if (pkg == packageName) return@mapNotNull null
                        AppInfo(
                            pkg,
                            ri.loadLabel(pm)?.toString() ?: pkg,
                            ri.loadIcon(pm)
                        )
                    }
                    .distinctBy { it.pkg }
                    .sortedBy { it.label }
                    .toList()
            } catch (t: Throwable) {
                emptyList()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                loading.visibility = View.GONE
                rv.visibility = View.VISIBLE
                btnConfirm.visibility = View.VISIBLE
                if (apps.isEmpty()) {
                    Toast.makeText(this, R.string.app_picker_empty, Toast.LENGTH_SHORT).show()
                } else {
                    rv.adapter = PickerAdapter(apps, selected)
                }
            }
        }.start()
    }
}
