package com.cameratouchguard.app

import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Bundle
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
import com.google.android.material.slider.Slider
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
        val tvStrip = findViewById<TextView>(R.id.tvStrip)

        val sliderSensitivity = findViewById<Slider>(R.id.sliderSensitivity)
        val sliderOpacity = findViewById<Slider>(R.id.sliderOpacity)
        val sliderStrip = findViewById<Slider>(R.id.sliderStrip)

        sliderSensitivity.value = prefs.sensitivity
        sliderOpacity.value = prefs.opacity
        sliderStrip.value = prefs.stripHeightDp.toFloat()

        sliderSensitivity.addOnChangeListener { _, v, fromUser ->
            prefs.sensitivity = v
            tvSensitivity.text = currentSensitivityText(v)
        }
        sliderOpacity.addOnChangeListener { _, v, _ ->
            prefs.opacity = v
            tvOpacity.text = currentOpacityText(v)
        }
        sliderStrip.addOnChangeListener { _, v, _ ->
            prefs.stripHeightDp = v.toInt()
            tvStrip.text = currentStripText(v.toInt())
        }

        tvSensitivity.text = currentSensitivityText(prefs.sensitivity)
        tvOpacity.text = currentOpacityText(prefs.opacity)
        tvStrip.text = currentStripText(prefs.stripHeightDp)

        findViewById<MaterialButton>(R.id.btnAddApp).setOnClickListener { showAppPicker() }
        findViewById<MaterialButton>(R.id.btnRefreshMode).setOnClickListener {
            GuardService.refreshDetection()
            Toast.makeText(this, "已重新检测", Toast.LENGTH_SHORT).show()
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

    private fun currentOpacityText(v: Float): String =
        getString(R.string.opacity_desc) + "\n当前浓度：" + (v * 100).toInt() + "%"

    private fun currentStripText(dp: Int): String =
        getString(R.string.strip_height_desc) + "\n当前高度：" + dp + "dp"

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
        val apps: List<AppInfo> = pm.queryIntentActivities(intent, 0)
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

        val selected = prefs.whitelist.toMutableSet()
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_app_picker, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvApps)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = PickerAdapter(apps, selected)
        view.findViewById<MaterialButton>(R.id.btnConfirm).setOnClickListener {
            prefs.saveWhitelist(selected)
            rebuildWhitelistChips()
            dialog.dismiss()
        }
        dialog.setContentView(view)
        dialog.show()
    }
}
