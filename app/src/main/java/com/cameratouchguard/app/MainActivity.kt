package com.cameratouchguard.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.cameratouchguard.app.guard.GuardService
import com.cameratouchguard.app.guard.ShellRunner
import rikka.shizuku.Shizuku

/**
 * v0.2.0 主界面：主页 / 权限 / 设置 三分页。
 * 主页右下角：主 FAB=防误触启停（视觉=工作状态）；副 FAB=虚拟屏启动相机
 * （仅在虚拟屏策略可用时出现，可见性随每次界面刷新实时评估）。
 */
class MainActivity : AppCompatActivity(), Shizuku.OnRequestPermissionResultListener {

    private lateinit var prefs: Prefs
    private lateinit var tvStatus: TextView
    private lateinit var fabMain: FloatingActionButton
    private lateinit var fabVd: FloatingActionButton

    /** v0.2.3.9：Shizuku 曾就绪标志（进程内持久，不随服务停止重置） */
    private var shizukuReady = false
    private lateinit var pageHome: View
    private lateinit var pagePerms: View
    private lateinit var pageSettings: View
    private var settingsPanel: SettingsPanelController? = null
    private var currentPage = 0

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshUi() }

    private val uiListener: () -> Unit = { runOnUiThread { refreshUi(); settingsPanel?.refreshMode() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v0.2.1-diag：布局 inflate 失败不再闪退——原因直接显示成文本屏（用户可截图回报）
        try {
            setContentView(R.layout.activity_main)
        } catch (t: Throwable) {
            showInflateDiag(t)
            return
        }
        prefs = Prefs(this)

        // v0.2.3.3：edge-to-edge 顶部让位——标题不再顶格贴状态栏
        val rootView = findViewById<View>(R.id.mainRoot)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val topPad = bars.top + (12f * resources.displayMetrics.density).toInt()
            v.setPadding(v.paddingLeft, topPad, v.paddingRight, v.paddingBottom)
            // v0.2.3.4：导航栏抬离手势条（bottomMargin=导航条 inset+6dp 呼吸）
            val nav = findViewById<View>(R.id.glassNav)
            (nav.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = bars.bottom + (6f * resources.displayMetrics.density).toInt()
                nav.layoutParams = lp
            }
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }

        // v0.2.3.7：Shizuku 通道主动探测（粘性监听 + 启动探测）——
        // 此前通道只在服务启动时解析，守护未启动时 VD 按钮永远隐藏
        try {
            Shizuku.addBinderReceivedListenerSticky {
                Thread {
                    if (ShellRunner.probeShizuku()) {
                        ShellRunner.channel = ShellRunner.Channel.SHIZUKU
                        shizukuReady = true
                        runOnUiThread { refreshUi() }
                    }
                }.start()
            }
        } catch (t: Throwable) {
            ErrorLog.err("Main", "Shizuku 粘性监听失败", t)
        }
        Thread {
            if (ShellRunner.probeShizuku()) {
                ShellRunner.channel = ShellRunner.Channel.SHIZUKU
                shizukuReady = true
                runOnUiThread { refreshUi() }
                // v0.2.3.10：异常死亡自动取证（零外设）——上次服务运行标志残留=被杀/崩溃
                if (prefs.serviceWasRunning) {
                    try {
                        ErrorLog.warn("Forensics", "检测到上次会话异常结束（服务运行标志残留）——自动取证")
                        ErrorLog.captureSystemLog("上次会话异常结束", ShellRunner::exec)
                        val ts = ShellRunner.exec("ls -t /data/tombstones 2>/dev/null | head -3")
                        val newest = ts.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""
                        if (newest.isNotEmpty() && newest != prefs.lastTombstone) {
                            prefs.lastTombstone = newest
                            val head = ShellRunner.exec("head -c 4000 /data/tombstones/" + newest.substringAfterLast('/'))
                            ErrorLog.err("Forensics", "发现新 tombstone（native 崩溃证据）: $newest\n" + head, null)
                        }
                        val anr = ShellRunner.exec("ls -t /data/anr 2>/dev/null | head -3")
                        if (anr.isNotBlank()) {
                            ErrorLog.warn("Forensics", "/data/anr 目录内容：\n" + anr.take(300))
                        }
                        prefs.serviceWasRunning = false
                    } catch (t: Throwable) {
                        ErrorLog.err("Forensics", "取证流程异常", t)
                    }
                }
            }
        }.start()

        tvStatus = findViewById(R.id.tvStatus)
        fabMain = findViewById(R.id.fabMain)
        fabVd = findViewById(R.id.fabVd)
        pageHome = findViewById(R.id.pageHome)
        pagePerms = findViewById(R.id.pagePerms)
        pageSettings = findViewById(R.id.pageSettings)
        // v0.2.0：设置面板程序化填充（弃用 include——布局覆盖在部分 ROM 解析异常致启动闪退）
        try {
            val panelView = layoutInflater.inflate(R.layout.settings_content, null)
            (pageSettings as android.view.ViewGroup).addView(
                panelView,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            settingsPanel = SettingsPanelController(this, pageSettings)
        } catch (t: Throwable) {
            // v0.2.2：失败原因屏显在设置分页内（不再静默空白）——用户可直接截图回报
            android.util.Log.e("CrashDiag", "设置面板填充失败（设置分页停用，主界面继续）", t)
            ErrorLog.err("CrashDiag", "设置面板填充失败", t)
            val tv = TextView(this)
            tv.text = "设置面板加载失败\n\n" + t.javaClass.name + "\n" + (t.message ?: "-") +
                "\n\n请运行 logcat -d -s CrashDiag:E 把完整日志发给开发者"
            tv.textSize = 12f
            tv.setPadding(40, 40, 40, 40)
            (pageSettings as android.view.ViewGroup).addView(tv)
        }

        // v0.2.3：开源液态玻璃库导航栏（LiquidGlassTabBar：真实玻璃滴折射指示，
        // 切换带液态拉伸、原生支持手指拖拽吸附；onTabSelected → showPage）
        val tabBar = findViewById<com.cameratouchguard.app.ui.AccentGlassTabBar>(R.id.glassNav)
        tabBar.enableDynamicBackground = true
        // v0.2.3.5：选中=强调色，未选中=全不透明 onSurfaceVariant 中性灰（明确"未选中"而非"禁用"）
        tabBar.setColorScheme(
            com.google.android.material.color.MaterialColors.getColor(
                tabBar, com.google.android.material.R.attr.colorPrimary
            ),
            com.google.android.material.color.MaterialColors.getColor(
                tabBar, com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        )
        tabBar.setTabs(
            listOf(
                com.example.liquidglass.LiquidGlassTabBar.TabItem(
                    "主页", androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_nav_home)
                ),
                com.example.liquidglass.LiquidGlassTabBar.TabItem(
                    "权限", androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_nav_perms)
                ),
                com.example.liquidglass.LiquidGlassTabBar.TabItem(
                    "设置", androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_nav_settings)
                )
            )
        )
        tabBar.onTabSelected = { index ->
            showPage(index)
            // 库 updateTabStyles 在回调前已重刷——此处后置强制恢复自定义配色
            tabBar.refreshColors()
        }
        tabBar.post { tabBar.refreshColors() }

        // 主 FAB=启停（工作状态）；副 FAB=虚拟屏启动（可用时出现）
        // v0.2.3：卡片顶部开关已移除，FAB 为唯一总开关
        fabMain.setOnClickListener { toggleGuard() }
        fabVd.setOnClickListener {
            try {
                startActivity(
                    Intent(this, com.cameratouchguard.app.guard.VDGuardActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (_: Throwable) {}
            startForegroundService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_VD_LAUNCH)
            )
        }

        // 主页胶囊 + 权限页详情卡：同源跳转
        val chipOverlay = findViewById<Chip>(R.id.chipOverlay)
        val chipShizuku = findViewById<Chip>(R.id.chipShizuku)
        val chipA11y = findViewById<Chip>(R.id.chipA11y)
        val chipUsage = findViewById<Chip>(R.id.chipUsage)
        findViewById<View>(R.id.cardPermOverlay).setOnClickListener { openOverlaySettings() }
        findViewById<View>(R.id.cardPermShizuku).setOnClickListener { requestShizuku() }
        findViewById<View>(R.id.cardPermA11y).setOnClickListener { openA11ySettings() }
        findViewById<View>(R.id.cardPermUsage).setOnClickListener { openUsageAccessSettings() }
        chipOverlay.setOnClickListener { openOverlaySettings() }
        chipShizuku.setOnClickListener { requestShizuku() }
        chipA11y.setOnClickListener { openA11ySettings() }
        chipUsage.setOnClickListener { openUsageAccessSettings() }

        Shizuku.addRequestPermissionResultListener(this)
    }

    /** v0.2.1-diag：inflate 失败时显示根因+分块试探结论（同时写 logcat tag=CrashDiag 与 ErrorLog） */
    private fun showInflateDiag(t: Throwable) {
        val sb = StringBuilder()
        sb.appendLine("=== 主界面布局诊断 v0.2.1 ===")
        sb.appendLine("根因: ").appendLine(t.toString())
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 6) {
            sb.appendLine("[层$depth] ").appendLine(c.javaClass.name).appendLine(c.message ?: "-")
            c.stackTrace.take(5).forEach { sb.appendLine("    at $it") }
            c = c.cause
            depth++
        }
        val probes = listOf(
            "settings_content" to R.layout.settings_content,
            "activity_settings" to R.layout.activity_settings
        )
        for ((n, id) in probes) {
            try {
                layoutInflater.inflate(id, android.widget.FrameLayout(this), false)
                sb.appendLine("单独inflate[$n]: OK")
            } catch (e: Throwable) {
                sb.appendLine("单独inflate[$n]: 失败 -> ${e.message}")
            }
        }
        try {
            android.util.Log.e("CrashDiag", sb.toString())
            ErrorLog.err("CrashDiag", "主界面inflate诊断", t)
        } catch (_: Throwable) {}
        val tv = TextView(this)
        tv.text = sb.toString()
        tv.textSize = 10f
        tv.setPadding(20, 20, 20, 20)
        setContentView(tv)
    }

    /** v0.2.3：防误触总开关（FAB 唯一入口）：启动带悬浮窗权限校验，停止即撤窗 */
    private fun toggleGuard() {
        val turnOn = !GuardBus.serviceRunning && !prefs.guardEnabled
        if (turnOn) {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show()
                openOverlaySettings()
                return
            }
            prefs.guardEnabled = true
            requestNotificationPermission()
            startForegroundService(
                Intent(this, GuardService::class.java)
                    .setAction(GuardService.ACTION_START)
            )
        } else {
            prefs.guardEnabled = false
            stopService(Intent(this, GuardService::class.java))
        }
        refreshUi()
    }

    private fun showPage(index: Int) {
        currentPage = index
        pageHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        pagePerms.visibility = if (index == 1) View.VISIBLE else View.GONE
        pageSettings.visibility = if (index == 2) View.VISIBLE else View.GONE
        // 副按钮仅主页显示（底部栏占位后仍保持在栏上方）
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        GuardBus.uiListener = uiListener
        settingsPanel?.refreshMode()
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
        // v0.2.4.6：VD 按钮常驻根修——首次场景"应用先开、后去授权"：启动探测失败后无人重探，
        // shizukuReady 永不为 true → 按钮全靠 channel 撑着 → 停服务(channel=NONE)即消失。
        // 每次刷新时未就绪则异步复探（binder+权限双在即点亮，成功后永久常驻不再复探）。
        if (!shizukuReady) {
            Thread {
                if (ShellRunner.probeShizuku()) {
                    ShellRunner.channel = ShellRunner.Channel.SHIZUKU
                    shizukuReady = true
                    runOnUiThread { refreshUi() }
                }
            }.start()
        }
        val running = GuardBus.serviceRunning
        tvStatus.text = when {
            !running -> getString(R.string.main_status_idle)
            GuardBus.guardState == GuardBus.STATE_ENGAGED -> getString(R.string.state_engaged)
            GuardBus.guardState == GuardBus.STATE_ARMED -> getString(R.string.state_armed)
            else -> getString(R.string.state_armed_off_list) + " · 模式：" + GuardBus.modeName
        }
        // 主页胶囊指示 + 权限页详情状态双处刷新
        val overlayOk = Settings.canDrawOverlays(this)
        val shizukuOk = shizukuGranted()
        val a11yOk = GuardBus.a11yConnected
        val usageOk = usageAccessGranted()
        setChipState(findViewById(R.id.chipOverlay), overlayOk)
        setChipState(findViewById(R.id.chipShizuku), shizukuOk)
        setChipState(findViewById(R.id.chipA11y), a11yOk)
        setChipState(findViewById(R.id.chipUsage), usageOk)
        findViewById<TextView>(R.id.tvPermStatusOverlay).text = if (overlayOk) "已授予 ✓" else "未授予 ✗"
        findViewById<TextView>(R.id.tvPermStatusShizuku).text = if (shizukuOk) "已授予 ✓" else "未授予 ✗"
        findViewById<TextView>(R.id.tvPermStatusA11y).text = if (a11yOk) "已连接 ✓" else "未连接 ✗"
        findViewById<TextView>(R.id.tvPermStatusUsage).text = if (usageOk) "已授予 ✓" else "未授予 ✗"

        // v0.2.0：FAB 工作状态 + 副按钮可见性实时评估（修复：虚拟屏策略变为可用后按钮不及时出现——
        // 旧实现仅在 onCreate 判定一次，Shizuku 后连接时按钮永远不出现）
        // v0.2.8o：VD 按钮 = 通道可用 && 虚拟屏模式开关开启（用户定案：实验室关闭虚拟屏
        // 模式后按钮应消失；此前只看通道可用性，开关语义丢失）。未触摸过开关时沿用默认
        // （苏库通道=开），与 captureBackdrop 的默认语义一致。
        val vdSwitchOn = if (prefs.virtualDisplayTouched) prefs.virtualDisplayMode
        else ShellRunner.channel == ShellRunner.Channel.SHIZUKU
        val vdOn = (shizukuReady || ShellRunner.channel == ShellRunner.Channel.SHIZUKU) && vdSwitchOn
        fabMain.setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
        val tint = com.google.android.material.color.MaterialColors.getColor(
            fabMain,
            if (running) com.google.android.material.R.attr.colorTertiaryContainer
            else com.google.android.material.R.attr.colorPrimaryContainer
        )
        fabMain.backgroundTintList = android.content.res.ColorStateList.valueOf(tint)
        fabVd.visibility = if (vdOn && currentPage == 0) View.VISIBLE else View.GONE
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
}
