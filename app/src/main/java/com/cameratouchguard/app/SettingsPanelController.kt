package com.cameratouchguard.app

import android.content.Intent
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.cameratouchguard.app.guard.GuardService

/**
 * v0.2.0：设置面板控制器——设置 UI 与逻辑的唯一实现。
 * 同时被 SettingsActivity（独立页）与 MainActivity 设置分页嵌入使用，杜绝两处维护。
 */
class SettingsPanelController(private val activity: AppCompatActivity, root: View) {

    private val prefs = Prefs(activity)
    private val chipGroupWhitelist: ChipGroup = root.findViewById(R.id.chipGroupWhitelist)
    private val tvMode: TextView = root.findViewById(R.id.tvMode)

    init {
        val tvSensitivity = root.findViewById<TextView>(R.id.tvSensitivity)
        val tvOpacity = root.findViewById<TextView>(R.id.tvOpacity)
        val sliderSensitivity = root.findViewById<Slider>(R.id.sliderSensitivity)
        val sliderOpacity = root.findViewById<Slider>(R.id.sliderOpacity)

        sliderSensitivity.value = prefs.sensitivity
        sliderSensitivity.addOnChangeListener { _, v, _ ->
            prefs.sensitivity = v
            tvSensitivity.text = currentSensitivityText(v)
        }
        tvSensitivity.text = currentSensitivityText(prefs.sensitivity)

        // 滑块语义自适应（v28.21 起）：shell 绑定中=虚拟屏实时模糊强度（blurRadiusDp）；
        // 条件不满足=保持不透明度语义（blurAmount，悬浮窗路径消费）
        val shellOk = try { com.cameratouchguard.app.guard.ShellRunner.remoteService() != null } catch (_: Throwable) { false }
        fun trimNumS(v: Float): String =
            if (v == v.toInt().toFloat()) v.toInt().toString() else String.format("%.1f", v)
        fun blurStrengthText(): String =
            "虚拟屏实时模糊强度\n当前：" + trimNumS(prefs.blurRadiusDp) + " dp（滑块范围 2~64）"
        if (shellOk) {
            sliderOpacity.value = Math.round(((prefs.blurRadiusDp - 2f) / 62f).coerceIn(0f, 1f) * 100f) / 100f
            tvOpacity.text = blurStrengthText()
        } else {
            sliderOpacity.value = prefs.blurAmount
            tvOpacity.text = currentOpacityText(prefs.blurAmount)
        }
        sliderOpacity.addOnChangeListener { _, v, _ ->
            if (shellOk) {
                prefs.blurRadiusDp = 2f + 62f * v
                tvOpacity.text = blurStrengthText()
            } else {
                prefs.blurAmount = v
                tvOpacity.text = currentOpacityText(v)
            }
        }

        val switchInvert = root.findViewById<MaterialSwitch>(R.id.switchInvert)
        switchInvert.isChecked = prefs.inverted
        switchInvert.setOnCheckedChangeListener { _, checked ->
            prefs.inverted = checked
            GuardService.applyInvert()
        }

        // v0.2.4.3：调试探针落盘开关（默认关）
        val switchProbeDump = root.findViewById<MaterialSwitch>(R.id.switchProbeDump)
        switchProbeDump.isChecked = prefs.probeDump
        switchProbeDump.setOnCheckedChangeListener { _, checked -> prefs.probeDump = checked }

        val switchSensor = root.findViewById<MaterialSwitch>(R.id.switchSensor)
        switchSensor.isChecked = prefs.sensorAssist
        switchSensor.setOnCheckedChangeListener { _, checked ->
            prefs.sensorAssist = checked
            GuardService.applyInvert()
        }

        val tvSensorSens = root.findViewById<TextView>(R.id.tvSensorSens)
        val sliderSensorSens = root.findViewById<Slider>(R.id.sliderSensorSens)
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

        root.findViewById<MaterialButton>(R.id.btnAddApp).setOnClickListener { showAppPicker() }
        root.findViewById<View>(R.id.cardLab).setOnClickListener {
            activity.startActivity(Intent(activity, LabActivity::class.java))
        }
        root.findViewById<MaterialButton>(R.id.btnRefreshMode).setOnClickListener {
            GuardService.refreshDetection()
            Toast.makeText(activity, "已重新检测", Toast.LENGTH_SHORT).show()
        }
        root.findViewById<MaterialButton>(R.id.btnPrefMode).setOnClickListener { showModePicker() }
        root.findViewById<MaterialButton>(R.id.btnViewLogs).setOnClickListener { showLogsDialog() }
        root.findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener {
            ErrorLog.clear()
            Toast.makeText(activity, "日志已清空", Toast.LENGTH_SHORT).show()
        }

        rebuildWhitelistChips()
    }

    /** 宿主在 GuardBus.uiListener 里调用（监听器由宿主统一持有，避免多方注册互相覆盖） */
    fun refreshMode() {
        tvMode.text = activity.getString(R.string.mode_current, GuardBus.modeName)
    }

    private fun currentSensitivityText(v: Float): String =
        activity.getString(R.string.sensitivity_desc) + "\n当前阈值：" + (v * 100).toInt() + "%"

    private fun currentSensorSensText(v: Float): String =
        activity.getString(R.string.sensor_sens_desc) + "\n当前阈值：" + (v * 100).toInt() + "%"

    private fun currentOpacityText(v: Float): String =
        activity.getString(R.string.opacity_desc) + "\n当前模糊程度：" + (v * 100).toInt() + "%"

    /** 首选检测模式：auto / Root / Shizuku / 无障碍 / 普通模式 */
    private fun showModePicker() {
        val names = arrayOf("自动（按优先级）", "Root", "Shizuku", "无障碍", "普通模式")
        val values = arrayOf("auto", "Root", "Shizuku", "无障碍", "普通模式")
        val cur = values.indexOf(prefs.preferredMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.mode_pick_title))
            .setSingleChoiceItems(names, cur) { d, which ->
                prefs.preferredMode = values[which]
                d.dismiss()
                GuardService.refreshDetection()
                Toast.makeText(activity, "首选模式：${names[which]}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 查看运行日志（等宽字体 + 复制） */
    private fun showLogsDialog() {
        // v0.2.3.10：内存环只含本次会话——进程死亡会清零；追加持久文件尾部（跨会话，崩溃前历史）
        val fileTail = try {
            val f = java.io.File(activity.filesDir, "guard_log.txt")
            if (f.exists()) f.readText().takeLast(8000) else ""
        } catch (_: Throwable) { "" }
        val logText = (ErrorLog.dump().ifBlank { activity.getString(R.string.logs_empty) } +
            if (fileTail.isNotBlank()) "\n\n---- 持久文件日志尾部（跨会话，含崩溃前历史）----\n" + fileTail else "")
        val tv = TextView(activity).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(36, 24, 36, 24)
            setTextIsSelectable(true)
            setText(logText)
        }
        val scroll = android.widget.ScrollView(activity).apply { addView(tv) }
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.sec_logs))
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制全部") { _, _ ->
                val cm = activity.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("guard_log", logText))
                Toast.makeText(activity, R.string.logs_copied, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun rebuildWhitelistChips() {
        chipGroupWhitelist.removeAllViews()
        val set = prefs.whitelist
        if (set.isEmpty()) {
            val tv = TextView(activity)
            tv.text = activity.getString(R.string.whitelist_empty)
            chipGroupWhitelist.addView(tv)
            return
        }
        set.sorted().forEach { pkg ->
            val chip = Chip(activity)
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

    private data class AppInfo(val pkg: String, val label: String, val icon: Drawable)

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
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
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
        val pm = activity.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val selected = prefs.whitelist.toMutableSet()
        val dialog = BottomSheetDialog(activity)
        val view = activity.layoutInflater.inflate(R.layout.sheet_app_picker, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvApps)
        val loading = view.findViewById<View>(R.id.loadingGroup)
        val btnConfirm = view.findViewById<MaterialButton>(R.id.btnConfirm)
        rv.layoutManager = LinearLayoutManager(activity)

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
                        if (pkg == activity.packageName) return@mapNotNull null
                        AppInfo(pkg, ri.loadLabel(pm)?.toString() ?: pkg, ri.loadIcon(pm))
                    }
                    .distinctBy { it.pkg }
                    .sortedBy { it.label }
                    .toList()
            } catch (t: Throwable) {
                emptyList()
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@runOnUiThread
                loading.visibility = View.GONE
                rv.visibility = View.VISIBLE
                btnConfirm.visibility = View.VISIBLE
                if (apps.isEmpty()) {
                    Toast.makeText(activity, R.string.app_picker_empty, Toast.LENGTH_SHORT).show()
                } else {
                    rv.adapter = PickerAdapter(apps, selected)
                }
            }
        }.start()
    }
}
