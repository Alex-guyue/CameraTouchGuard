# 相机防误触 (CameraTouchGuard)

[![License: PolyForm Noncommercial 1.0.0](https://img.shields.io/badge/License-PolyForm_NC_1.0.0-blue.svg)](LICENSE)
[![Commercial Use: Requires Author's Permission](https://img.shields.io/badge/Commercial_Use-Requires_Permission-red.svg)](LICENSE)
[![Authorized Commercial: AGPL-3.0 Open Source Required](https://img.shields.io/badge/Authorized_Commercial-AGPL--3.0_Required-green.svg)](LICENSE)
[![CI](https://github.com/Alex-guyue/CameraTouchGuard/actions/workflows/build.yml/badge.svg)](https://github.com/Alex-guyue/CameraTouchGuard/actions/workflows/build.yml)

手掌盖住上半屏时自动屏蔽触摸、防止相机误触的 Android 应用。**仅面向 Android 16（API 36）**，使用 Material 3 设计语言，界面默认中文。

![logo](app/src/main/res/drawable/ic_app_logo.xml)

## 功能

- 主界面极简：一个大开关（启动/关闭）+ 状态 + 权限入口。
- **前台检测策略链**（自动降级）：`Root → Shizuku → 无障碍 → 普通模式(使用记录)`，设置页可查看当前生效模式并手动重新探测。
- **手掌检测**：屏幕顶部布置一条“触摸传感条”悬浮窗（高度可调 24–120dp）。利用 `MotionEvent.size / touchMajor / 多指数量` 评分判定手掌，阈值即“灵敏度滑块”（0.05–0.60，默认 0.22）。
- **触发后**：拦截上半屏所有触摸（单点/多点），并展开自实现的**灵动岛动画**——胶囊平滑变形为覆盖上半屏的渐变半透明面板（上实下虚），透明度可调（30%–95%）。
- **未触发时**：传感条内的手指操作自动通过手势回放透传（Root/Shizuku 用 `input tap/swipe`，无障碍用 `dispatchGesture`），不影响相机顶部按钮使用。
- **手掌离开 / 触摸面积瞬间变小**：立即取消防误触，灵动岛播放退出动画收回胶囊。
- 提示悬浮窗为纯展示层（`FLAG_NOT_TOUCHABLE`），没有任何点击事件；下层应用功能不受影响。
- 默认白名单：`com.meizu.media.camera`（魅族相机），设置页可增删任意应用。

## 安装与授权

1. 安装 APK（CI 产出的 debug/release 均已签名，可直接安装）。
2. 首次启动按提示授予：
   - **悬浮窗权限**（必需）
   - **Shizuku 授权**（推荐；需先安装并启动 [Shizuku](https://shizuku.rikka.app/)，Android 16 上通常通过无线调试激活）
   - 或 **Root**（Magisk 授权弹窗）
   - 或 **无障碍服务**（“相机防误触 - 前台识别”）
   - 或 **使用情况访问权限**（普通模式，实时性略差）
3. 打开主界面开关，进入相机验证：手掌盖过屏幕顶部 → 灵动岛展开、上半屏触摸被屏蔽；移开手掌 → 自动恢复。

> 各模式体验差异：Root/Shizuku/无障碍模式下传感条内的手指操作会被回放透传；普通模式（仅有使用记录权限）下传感条区域的手指操作会被直接吞掉，此时建议调低传感条高度。

## 无环境编译（GitHub Actions）

1. 把本项目推送到任意 GitHub 仓库（含 `.github/workflows/build.yml`）。
2. 打开仓库 **Actions → Build APK → Run workflow**（push 到 main/master 也会自动触发）。
3. 运行结束后在本次运行的 **Artifacts** 下载 `CameraTouchGuard-APK`，内含 debug 与 release 两个 APK（均使用 debug 签名，可直接安装）。

## 本地编译

```bash
# 首次：生成 wrapper（本仓库为减小体积未内置 wrapper jar）
gradle wrapper --gradle-version 8.13
# 构建
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/
```

要求：JDK 17、Android SDK Platform 36。Android Studio 打开工程同步后亦可直接构建。

## 技术说明

- `compileSdk/targetSdk/minSdk = 36`；前台服务使用 `specialUse` 类型（`PROPERTY_SPECIAL_USE_FGS_SUBTYPE = palm_touch_guard`）。
- 悬浮窗三件套（均在白名单应用前台时才挂载，离开白名单即卸载）：
  - 拦截窗：上半屏高，平时 `FLAG_NOT_TOUCHABLE`（全透传），触发时移除该标志开始吞掉触摸；
  - 传感条：顶部窄条，负责手掌判定与手指回放；
  - 灵动岛窗：`FLAG_NOT_TOUCHABLE`，纯视觉层，胶囊↔面板路径插值动画（MD3 emphasized 曲线）。
- 前台检测：Root/Shizuku 走 `dumpsys`（900ms 轮询 + 增量回调），无障碍走窗口变化事件，普通模式走 `UsageStatsManager`（800ms 轮询）。

## 目录速览

```
app/src/main/java/com/cameratouchguard/app/
├── MainActivity.kt            # 主界面（启动/关闭）
├── SettingsActivity.kt        # 设置（灵敏度/透明度/传感条高度/白名单）
├── Prefs.kt / GuardBus.kt     # 配置与跨组件状态
├── guard/
│   ├── GuardService.kt        # 核心状态机 + 悬浮窗编排
│   ├── PalmDetector.kt        # 手掌评分判定
│   ├── ForegroundManager.kt   # 策略链管理（自动降级）
│   ├── RootForegroundDetector.kt / ShizukuForegroundDetector.kt
│   ├── AccessibilityForegroundDetector.kt / UsageStatsForegroundDetector.kt
│   ├── ForegroundParser.kt / ShellRunner.kt
│   └── ForegroundAccessibilityService.kt
└── overlay/DynamicIslandView.kt  # 灵动岛动画
```

## 许可 License

本项目采用双许可模式（详见 [LICENSE](LICENSE)）：

- **非商业使用**：PolyForm Noncommercial 1.0.0 —— 自由使用、修改、分发；
- **商业使用**：须经作者书面授权，且授权后的商用版本必须以 **AGPL-3.0** 开源（含服务端源码），保留原版权声明。
