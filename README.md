# 清屏 QingPing 0.9.1

一款完全本地运行的安卓广告拦截工具：通过无障碍服务自动关闭其他应用的开屏广告、常见广告 SDK 全屏页，并对误触跳转做自动返回兜底。所有拦截行为按应用统计，数据仅保存在本机，不联网、不上传。

## 功能

| 功能 | 说明 | 默认 |
| --- | --- | --- |
| 开屏广告自动跳过 | 识别「跳过 / Skip / 跳过 3」等控件，文本、内容描述、控件 id 多通道匹配。**识别即点**，不等待倒计时（等待会让广告播完） | 开 |
| 广告 SDK 全屏页关闭 | 按类名前缀识别穿山甲、优量汇、快手、AdMob 等约 20 家广告 SDK 的全屏页，先找关闭按钮，找不到才按返回键 | 开 |
| 误触跳转自动返回 | 广告把用户拉到应用商店等名单内应用时自动按返回键。名单制，用户可自由勾选 | 关 |
| 主界面总览 | 顶部渐变卡显示运行状态与今日/累计拦截数；下方近 7 天趋势柱状图、按应用排行（图标 + 次数 + 占比）；深浅色自动跟随系统 | — |
| 按应用统计 | 累计/今日/规则分布，JSON 文件本地持久化，支持复制导出、一键清空 | — |
| 识别诊断 | 开启后记录未命中时的界面控件快照（类名/文案/id/可点击性），主界面可查看并复制，用于排查"某个 App 没跳过" | 关 |
| 开机恢复与掉线提醒 | 服务由系统绑定，开机自动恢复；异常掉线时发通知提醒（BootReceiver 不主动启动服务） | — |

## 权限与系统限制（请先阅读）

### 需要的权限

1. **无障碍服务（核心，必须手动开启）**：用户必须在 系统设置 > 无障碍 中手动启用「清屏 · 广告拦截引擎」。应用无法给自己授予该权限，这是安卓的权限设计。服务在 `AndroidManifest.xml` 中用 `BIND_ACCESSIBILITY_SERVICE` 保护，行为声明在 `app/src/main/res/xml/accessibility_service_config.xml`：
   - 事件类型：`typeWindowStateChanged`、`typeWindowContentChanged`，`notificationTimeout=50`（毫秒）
   - 读取界面：`canRetrieveWindowContent="true"`
   - 手势点击兜底：`canPerformGestures="true"`
   - 标志位：`flagReportViewIds`、`flagRetrieveInteractiveWindows`、`flagIncludeNotImportantViews`、`flagRequestEnhancedWebAccessibility`
   - 反馈类型：`feedbackGeneric`
   在系统设置里关闭后，所有拦截立即停止，且应用不能自行重新开启。

2. **通知权限（`POST_NOTIFICATIONS`，Android 13+ 的运行时权限）**：主界面首次打开时请求。它只用于发「清屏服务未在运行」的提醒；拒绝授权不影响拦截，只是收不到掉线通知。Android 12 及以下没有这个运行时权限（通知默认可用，用户仍可在系统设置里关闭）。

3. **`QUERY_ALL_PACKAGES`（Android 11+）**：读取已安装应用的名称和图标，用于统计展示与跳转返回名单选择。数据只在本机使用。

4. **`RECEIVE_BOOT_COMPLETED`**：接收 `BOOT_COMPLETED` 与 `MY_PACKAGE_REPLACED` 广播，用于开机后的掉线检查与统计落盘；**不用于启动服务**。

### 系统设置项（不是权限，需要手动开）

在小米 / Redmi 的澎湃 OS 上，下面这些设置比"权限"更影响实际拦截效果：

- 应用信息 > 省电策略：**无限制**
- 自启动权限：**允许**
- 最近任务：**锁定**清屏卡片
- 神隐模式 / 省电优化：关闭对清屏的限制

项目没有声明 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，因此不会弹「忽略电池优化」的系统对话框，也无法自动把自己加进后台白名单；这些只能在厂商 ROM 的设置里手动配置。

## 后台保活与掉线提醒

- **服务由系统绑定，不由应用启动**：无障碍服务在系统设置里启用后由 `system_server` 绑定，开机完成后系统会自动重新绑定并拉起进程。应用主动 `startService` 既无效也不被允许，所以代码里没有"开机自启服务"的逻辑。
- **BootReceiver 只做兜底**：收到 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 后初始化配置与统计、把统计 flush 落盘；如果用户启用过服务（`serviceEverEnabled`）且系统设置里仍显示启用、但服务当前未绑定，则延迟 30 秒复查一次，仍未运行才发一条通知。它不会启动服务，也不会强行拉起进程。
- **NotificationHelper 发的是掉线提醒，不是前台常驻通知**：应用没有前台 Service，也不占用常驻通知栏。通知渠道名为「服务状态提醒」，点按跳到系统无障碍设置。Android 13+ 未授权通知时发送会静默失败（代码捕获 `SecurityException`），不影响拦截。
- **澎湃 OS / MIUI 需要用户放行**：省电策略「无限制」、自启动「允许」、最近任务锁定、关闭神隐模式限制。否则进程可能在息屏或后台一段时间后被系统清理。应用内「运行保障」卡片提供**电池优化豁免**入口（`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`），点一下就能调起系统豁免弹窗，不用自己在设置里翻。
- **硬限制**：在系统设置里「强行停止」，或部分 ROM 在最近任务里「结束进程」/深度清理后，系统会把无障碍服务关闭；此时只能由用户重新到无障碍设置手动开启，应用无法绕过。这是 Android 的权限设计，不是靠代码能修复的缺陷。

## 能力边界（无 Root 环境的硬限制）

### 能拦

- **标准控件实现的开屏广告跳过按钮**：文案（`text` / `contentDescription`，含「跳过 02」「1s 跳过广告」这类倒计时写法）或控件 id 命中，并且能找到可点击的祖先容器。
- **广告 SDK 全屏 Activity**：按类名前缀识别约 20 家 SDK，先找明确的关闭按钮，找不到才按返回键。
- **误触跳转**：广告把用户带到名单内的应用商店等落地页时自动返回（默认关闭，需用户自行勾选名单）。

### 拦不住 / 不处理

- **纯图片 / 视频开屏**：广告画面没有文本、没有 id、没有可交互节点时，无障碍拿不到任何可判定目标，无法定位"跳过"。
- **Flutter / Unity / 游戏引擎自绘界面**：广告层通常不向无障碍暴露控件节点（Flutter 需要应用主动开启语义树，Unity 的 Surface 渲染完全没有节点），看不到就点不到。部分 WebView 广告能暴露 DOM 节点，可以拦。
- **需要"坐标盲点"的场景**：本项目绝不盲点屏幕坐标。所有点击都必须落在通过文案 / id 校验的控件（或其可点击祖先）上，没有匹配节点就不点，宁可不拦也不误触。
- **通知栏、锁屏、桌面小组件里的广告**：服务忽略自身、`com.android.systemui`、`com.android.*` 和 `com.miui.home` 的窗口事件，并且只在应用窗口切到前台时工作；这些位置的广告不处理，也无法用返回键关闭。
- **信息流 / 横幅 / 激励视频广告**：只处理开屏和广告 SDK 全屏页。信息流里的"关闭广告"按钮形态不可信（常是整行大按钮），不点。
- **播放器内长驻的「跳过片头 / 跳过片尾」**：文案与开屏跳过高度相似，是误伤高风险场景。0.7 依赖文案与点击冷却，仍可能误触；0.8（开发中）已加开屏时段与黑名单约束，见 [CHANGELOG](CHANGELOG.md)。
- **点击成功 ≠ 广告关闭**：0.7 起开屏跳过只在「跳过控件从界面消失」后才计入统计，但这仍不代表广告资源停止加载或页面一定关闭；广告 SDK 全屏页与误触返回统计的是"动作已执行"。
- **服务可能被 ROM 杀掉**：见上一节，应用只能提醒，不能自行恢复。

## 签名一致性

本项目使用**固定签名密钥**：仓库根目录的 `qingping.jks`（别名 `qingping`，口令 `qingping`），`app/build.gradle.kts` 里 debug 与 release 都指向它。CI 每次构建产出的 APK 签名完全相同，可直接覆盖安装升级，不会出现 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。

证书指纹（SHA-256）：

```
68:CC:26:AC:72:54:20:17:0B:03:8C:56:3C:9E:CE:1B:
30:96:C1:13:2D:A7:5B:10:03:46:F1:C7:28:29:22:37
```

安装后可用 `apksigner verify --print-certs 你的.apk` 核对。CI 的 `Verify APK signature` 步骤每次构建都会打印该指纹。

> 该密钥是公开的个人调试签名，仅用于保证升级连续性，**不适合上架应用商店**。若将来发布正式版，请生成新密钥并更换 `signingConfigs`（届时签名变化，需先卸载旧版）。

## 安装与使用

1. 从 GitHub Actions 下载最新构建的 APK（见下方"云构建"），或本地 `./gradlew :app:assembleRelease`。
2. 打开清屏，点状态卡的「前往无障碍设置」，启用「清屏 · 广告拦截引擎」，再返回清屏；状态卡显示「拦截引擎运行中」即生效。
3. Android 13+ 首次打开会请求通知权限：允许即可（只用于掉线提醒，拒绝不影响拦截）。
4. 小米 / Redmi 澎湃 OS：按下一节设置省电策略与自启动，并在最近任务里锁定清屏。
5. 打开一个带开屏广告的 App 验证；回到清屏查看累计 / 今日 / 按应用统计，可导出到剪贴板或一键清空。
6. 某个 App 没跳过：打开「记录界面快照」，复现一次广告，回到清屏点「查看界面快照」并复制反馈。

### 小米 / Redmi 澎湃 OS 额外设置（推荐）

- 设置 > 应用管理 > 清屏 > 省电策略：**无限制**
- 自启动权限：**允许**
- 最近任务中**锁定**清屏卡片
- 神隐模式 / 省电优化中对清屏关闭限制

## 技术实现

- 零第三方依赖：纯 Kotlin + 平台 API。统计用 org.json + JSON 文件（`filesDir/stats.json`），配置用 SharedPreferences——刻意不用 Room/kapt/AndroidX，把云构建失败面降到最低。
- 无障碍服务订阅 `TYPE_WINDOW_STATE_CHANGED` + `TYPE_WINDOW_CONTENT_CHANGED`，事件回调内全程 try/catch，异常绝不外抛（否则系统可能禁用服务）。
- 跳过控件识别（0.7 重写）：跨窗口查找（不要求活动窗口包名与事件包名一致，广告 SDK 常在独立窗口渲染）、text 与 contentDescription 双通道、不因父容器不可见剪掉整棵子树、命中后按「有无屏幕坐标」而非 `isVisibleToUser` 判定可用。
- 点击策略三层递进：无障碍 `ACTION_CLICK`（含逐级可点击祖先）→ 300ms 后复查 → 无障碍手势点击控件中心 → 400ms 后再复查。**只有「跳过」控件真的从界面消失才计入统计**，失败不做长冷却（250ms 短退避），因为开屏广告总共只有 3~5 秒。
- 窗口切换后按 120/350/700/1200/2000ms 递增重扫五次，覆盖开屏页延迟渲染；遍历上限 1200 节点。
- 误触跳转返回带 5s 冷却，且仅对用户显式勾选的名单包名生效，默认名单只含各家应用商店。
- 版本说明：以上描述对应 0.7。0.8（开发中）改为「开屏会话」状态机，并加入文案长度/黑名单、按钮形态与开屏时段约束，详见 [CHANGELOG](CHANGELOG.md)。

## 云构建

仓库内置 `.github/workflows/build-apk.yml`：push 后自动用 JDK 17 + Gradle 8.9 + AGP 8.7.3 构建 **debug APK**（与 release 使用同一固定签名），产物 `QingPing-debug-apk` 在 Actions 页面 Artifacts 下载。源码即仓库根（无 ZIP 套 ZIP），`gradle -p .` 直构；CI 还会用 `apksigner verify --print-certs` 打印证书指纹。

## 目录

```
app/src/main/java/com/qingping/
  AdAccessibilityService.kt   核心：无障碍拦截引擎
  RuleEngine.kt               静态规则（文本/id/SDK 前缀/默认名单）
  StatsStore.kt               JSON 文件统计 + 界面快照诊断
  AppPrefs.kt                 配置（开关/名单）
  MainActivity.kt             主界面（状态卡/统计卡/规则卡）
  Ui.kt                       纯代码 Material 组件库（零 XML）
  AppPickerActivity.kt        跳转返回名单编辑
  NotificationHelper.kt       掉线提醒通知（非前台常驻）
  BootReceiver.kt             开机/升级兜底检查
  QingPingApp.kt              Application 入口（初始化配置与统计）
```

## License

MIT
