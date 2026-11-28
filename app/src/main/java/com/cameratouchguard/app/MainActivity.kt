package com.cameratouchguard.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.cameratouchguard.app.guard.GuardService
import com.cameratouchguard.app.guard.ShellRunner
import rikka.shizuku.Shizuku

/**
 * 主界面：仅显示启动/关闭 + 状态 + 权限入口。
 */
class MainActivity : AppCompatActivity(), Shizuku.OnRequestPermissionResultListener {

    private lateinit var prefs: Prefs
    private lateinit var swGuard: MaterialSwitch
    private lateinit var tvStatus: TextView

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshUi() }

    private val uiListener: () -> Unit = { runOnUiThread { refreshUi() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        swGuard = findViewById(R.id.swGuard)
        tvStatus = findViewById(R.id.tvStatus)
        val ivLogo = findViewById<ImageView>(R.id.ivLogo)
        val btnVdLaunch = findViewById<MaterialButton>(R.id.btnVdLaunch)
        val btnSettings = findViewById<MaterialButton>(R.id.btnSettings)
        val btnPerms = findViewById<MaterialButton>(R.id.btnPerms)
        val chipOverlay = findViewById<Chip>(R.id.chipOverlay)
        val chipShizuku = findViewById<Chip>(R.id.chipShizuku)
        val chipA11y = findViewById<Chip>(R.id.chipA11y)
        val chipUsage = findViewById<Chip>(R.id.chipUsage)

        ivLogo.setImageResource(R.mipmap.ic_launcher)

        swGuard.setOnCheckedChangeListener { _, checked ->
            prefs.guardEnabled = checked
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show()
                    swGuard.isChecked = false
                    prefs.guardEnabled = false
                    openOverlaySettings()
                } else {
                    requestNotificationPermission()
                    val svc = Intent(this, GuardService::class.java)
                        .setAction(GuardService.ACTION_START)
                    startForegroundService(svc)
                }
            } else {
                stopService(Intent(this, GuardService::class.java))
            }
        }

        // 虚拟屏直启按钮：仅在虚拟屏模式开启时出现（未显式设置过：Shizuku 默认开启）
        val vdOn = if (prefs.virtualDisplayTouched) prefs.virtualDisplayMode
        else ShellRunner.channel == ShellRunner.Channel.SHIZUKU
        btnVdLaunch.visibility = if (vdOn) android.view.View.VISIBLE else android.view.View.GONE
        btnVdLaunch.setOnClickListener {
            // 关键：从【前台】直接启动透传宿主（前台启动任何 ROM 都不拦），
            // 服务侧建屏完成后自动接管这个已存在的 Activity
            try {
                startActivity(
                    android.content.Intent(this, com.cameratouchguard.app.guard.VDGuardActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (_: Throwable) {}
            startForegroundService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_VD_LAUNCH)
            )
        }
                btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        btnPerms.setOnClickListener { showPermissionDialog() }
        chipOverlay.setOnClickListener { openOverlaySettings() }
        chipShizuku.setOnClickListener { requestShizuku() }
        chipA11y.setOnClickListener { openA11ySettings() }
        chipUsage.setOnClickListener { openUsageAccessSettings() }

        Shizuku.addRequestPermissionResultListener(this)
    }

    override fun onResume() {
        super.onResume()
        GuardBus.uiListener = uiListener
        refreshUi()
    }

    override fun onPause() {
        if (GuardBus.uiListener === uiListener) GuardBus.uiListener = null
        super.onPause()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(this)
        super.onDestroy()
    }

    private fun refreshUi() {
        val running = GuardBus.serviceRunning
        swGuard.isChecked = running || prefs.guardEnabled
        tvStatus.text = when {
            !running -> getString(R.string.main_status_idle)
            GuardBus.guardState == GuardBus.STATE_ENGAGED -> getString(R.string.state_engaged)
            GuardBus.guardState == GuardBus.STATE_ARMED -> getString(R.string.state_armed)
            else -> getString(R.string.state_armed_off_list) + " · 模式：" + GuardBus.modeName
        }
        setChipState(findViewById(R.id.chipOverlay), Settings.canDrawOverlays(this))
        setChipState(findViewById(R.id.chipShizuku), shizukuGranted())
        setChipState(findViewById(R.id.chipA11y), GuardBus.a11yConnected)
        setChipState(findViewById(R.id.chipUsage), usageAccessGranted())
    }

    private fun setChipState(chip: Chip, ok: Boolean) {
        chip.text = if (ok) chip.text.toString().trimEnd('✓', ' ', '✗') + " ✓"
        else chip.text.toString().trimEnd('✓', ' ', '✗') + " ✗"
        chip.alpha = if (ok) 1f else 0.62f
    }

    private fun shizukuGranted(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    private fun usageAccessGranted(): Boolean = try {
        val ops = getSystemService(APP_OPS_SERVICE) as android.app.AppOpsManager
        ops.unsafeCheckOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), packageName
        ) == android.app.AppOpsManager.MODE_ALLOWED
    } catch (t: Throwable) {
        false
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "请先安装并启动 Shizuku", Toast.LENGTH_LONG).show()
                packageManager.getLaunchIntentForPackage("moe.shizuku.manager")?.let { startActivity(it) }
                return
            }
            if (shizukuGranted()) {
                Toast.makeText(this, "Shizuku 已授权", Toast.LENGTH_SHORT).show()
            } else {
                Shizuku.requestPermission(1001)
            }
        } catch (t: Throwable) {
            Toast.makeText(this, "Shizuku 不可用：${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
        if (requestCode == 1001) {
            Toast.makeText(
                this,
                if (grantResult == PackageManager.PERMISSION_GRANTED) "Shizuku 已授权"
                else "Shizuku 授权被拒绝",
                Toast.LENGTH_SHORT
            ).show()
            refreshUi()
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun openA11ySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        } catch (t: Throwable) {
        }
    }

    private fun showPermissionDialog() {
        val items = arrayOf(
            "悬浮窗权限（必需）",
            "Shizuku 授权（推荐）",
            "无障碍服务（降级）",
            "使用情况访问（普通模式）"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("权限与检测模式")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openOverlaySettings()
                    1 -> requestShizuku()
                    2 -> openA11ySettings()
                    3 -> openUsageAccessSettings()
                }
            }
            .show()
    }
}
