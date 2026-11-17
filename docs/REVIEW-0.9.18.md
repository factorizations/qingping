# 清屏 0.9.18 代码审查报告

审查对象：`versionCode 26` / `versionName 0.9.18`，全部 33 个源文件与文档。
审查方式：通读源码 + 交叉核对调用点 + 与 `docs/RULES.md`、`CHANGELOG.md`、单测逐条对照。
**本文档只记录问题与建议，未修改任何代码。**

---

## 总体判断

工程质量明显高于同类个人项目：注释写清了每个决定的**原因**，规则抽成纯函数且有 21 条回归用例，性能优化基本都量化过才动手。

但它有一个贯穿全项目的特征：**注释描述的是「当时想做的」，代码留下的是「实际上做成的」**，两者在十几处已经分叉。对一个高度依赖注释来传承决策的项目，这种失真的代价比别处更大——下一轮改代码的人（包括未来的自己）会照着注释调参，然后踩空。

问题按严重程度分四级。**第 1~7 条是会真实影响功能的**，其中 1、2、3 属于「改几行就能恢复设计意图」的死逻辑。

---

## 一、严重（真实功能缺陷 / 数据丢失）

### 1. 「跳过成功后 8 秒不重开」的守卫是死逻辑，从未生效

`AdAccessibilityService.kt:477-484`

```kotlin
private fun endSession(reason: String) {
    val s = session ?: return
    session = null
    if (reason == "success") lastSkippedPkg = s.pkg   // L482
    ...
}
```

全文件 `endSession(` 的调用点只有：

| 行号 | reason |
| --- | --- |
| L266 | `lock` |
| L275 | `self` |
| L294 | `exempt` |
| L305 | `switch` |
| L350 | `warm-start` |
| L383 | `ad-activity` |
| L446 | `timeout` |

**没有任何一处传 `"success"`。** 因为 `verify()`（L881-896）成功后是故意「只置 `done`、不销毁会话」的（为了覆盖分段播放的开屏广告）。

后果：
- `lastSkippedPkg` 恒为 `""`；
- L362 的 `(lastSkippedPkg != pkg || ...)` 恒为真，`SKIP_REOPEN_GUARD_MS = 8000`（L94）被整体短路；
- 设计上的「跳过成功后 8 秒让位给用户」，实际只剩 `REOPEN_COOLDOWN_MS = 3000`（L92）这 3 秒。

刚跳完开屏的应用会在 3 秒后被重新开会话、再扫满 10 秒——多耗电，也多一次误拦机会。

**建议**：在 `verify()` 成功后补一个标记（如 `s.succeeded = true`），让超时收尾时以 `"success"` 结束；或直接在 L482 改用 `if (s.done) lastSkippedPkg = s.pkg`。

---

### 2. `isIgnoredPkg` 用 `com.android.` 前缀，与它上方 6 行的注释直接矛盾

`AdAccessibilityService.kt:279-281` 的注释：

> 系统弹层（权限框、安装器、系统 Dialog）：既不算前台切换，也不打断会话。
> 这里必须是精确名单，不能用 `com.android.` 前缀——那样会把 Chrome 也算进来。

而实际实现（`AdAccessibilityService.kt:1129-1132`）：

```kotlin
private fun isIgnoredPkg(pkg: String): Boolean {
    return pkg == packageName || pkg == "com.android.systemui" ||
        pkg.startsWith("com.android.") || pkg == "com.miui.home"
}
```

`com.android.chrome`、`com.android.vending`（Play 商店）、`com.android.mms` 等全部命中，在 L325、L348、L361 三处直接 `return`，**连会话都不开**。

注释点名要防的那个 case 就是没防住。注意 `isTransientWindow`（L1106-1112）才是那份「精确名单」，两者被写成了两个函数、用了两套策略，`isIgnoredPkg` 里的 `com.android.` 前缀是多余且有害的。

**建议**：删掉 `pkg.startsWith("com.android.")`，只保留 systemui / launcher。

---

### 3. 屏幕尺寸只在服务连接时取一次，转屏后所有比例判定全部错位

`AdAccessibilityService.kt:202-204`

```kotlin
val dm = resources.displayMetrics
screenW = dm.widthPixels.toFloat()
screenH = dm.heightPixels.toFloat()
```

`screenW` / `screenH` 此后**没有任何更新路径**（全文件仅 L193/194 声明、L202-204 赋值、L223 打日志）。而 `AccessibilityService` 是长驻的，用户横屏看视频、横屏玩游戏之后：

| 调用点 | 影响 |
| --- | --- |
| `isPlausibleButton`（L765、L791） | 55%×12% 约束按竖屏算 → 横屏下正常跳过按钮被判「形态不合格」 |
| `ancestorSizeOk`（L961） | 85%×35% 同理 → 该点的可点击祖先被拒 |
| `inTopRight`（L1073） | `r.left > screenW*0.5` 错位 → 走 close 通道的 × 全部失效 |
| `tryBlindTap`（L641-642） | 92%/5.5% 会点到屏幕中部 |

**这一条影响的是每一个比例判定，横屏用户等于整体失效。**

**建议**：注册 `Configuration` 变化回调，或每次 `scanNow` 时从当前窗口重新取一次尺寸（成本很低，`windows` 本来就要取）。

---

### 4. `hints == 0` 时提前返回，把 0.9.5 修好的「跨进程广告窗口」又回退了一半

`AdAccessibilityService.kt:576-594`

```kotlin
// 绝大多数开屏广告就在活动窗口里，上面已经扫完了。只有会话显示
// "这一页确实有广告迹象却还没找到"时，才值得再去翻其它窗口——
// 那些窗口的 root 每一次都是一次跨进程调用，白翻代价不小。
if (scannedActive && s.hints == 0) return null
```

`hints` 只在 `findSkipNode` 内部命中文案 / skip 型 id / 右上角关闭时才置位（L756-762）。而「广告 SDK 在独立进程渲染开屏页、活动窗口还是宿主主界面」正是 0.9.5 花力气修的场景——那时活动窗口里**本来就没有任何跳过文案**，`hints` 恒为 0，于是走进这行直接返回，那个独立进程的窗口一次都不会被扫。

注释解释了这是为省 IPC 的权衡，但它牺牲的恰好是已知最难的那种 case，而且与 L601-605 的注释（「关键放宽：广告 SDK 常在独立进程里渲染开屏页」）自相矛盾——放宽的逻辑写在下面，却被上面的提前返回挡住了。

**建议**：至少对「活动窗口包名 ≠ 会话包名」或「活动窗口可见文字数极少」这两种情况放行跨窗口扫描。

---

### 5. `stats.json` 是非原子覆盖写，损坏后会被空数据永久覆盖

`StatsStore.kt:321-332`

```kotlin
val json = root.toString()
dirty = false              // ← 写盘还没开始就先标干净
val target = file
io.execute {
    try {
        target.writeText(json)      // ← 直接截断 + 写，无 tmp + rename
    } catch (t: Throwable) {
        dirty = true                 // ← 放回标记，但不会自动重排队
        Log.w(TAG, "write stats failed", t)
    }
}
```

叠加 `load()`（`StatsStore.kt:348-366`）的两个脆弱点：

- L351 用 `getString("pkg")`，而其余字段全是 `optInt` / `optString`——任一条记录缺 `pkg` 就抛异常，外层 `catch (t: Throwable)`（L389-391）把**整个文件**吞掉，所有应用统计一并作废；
- 没有任何「解析失败 → 备份 `.bad` → 从空开始」的降级路径。

**失败链路**：

1. 写入中途进程被杀（无障碍服务每 2 秒一次落盘，用户强杀 / 系统低内存回收都很常见）；
2. 得到半截 JSON；
3. 下次启动 `load()` 解析失败，`apps` 为空；
4. 任意一次 `record()` 触发 `flush()`，**用空数据覆盖掉那份半截文件**——手工抢救的机会也没了。

L329 把 `dirty` 放回去，但不会自动重排队：注释说「下一次 record 会重新排队」，意味着**没有新拦截事件就永远不重试**。

**建议**（按优先级）：
1. 写临时文件 + `renameTo` 原子替换；
2. `load()` 里单条记录独立 try，坏条目跳过而不是整份放弃；
3. 解析失败时把原文件改名为 `stats.json.bad` 再降级启动；
4. `dirty = false` 挪到写入成功之后。

---

### 6. 开机掉线提醒在最需要它的两个场景里都不发

`BootReceiver.kt:22-30`

```kotlin
val enabledInSettings = NotificationHelper.isServiceEnabledInSettings(context)
if (AppPrefs.serviceEverEnabled && !AdAccessibilityService.running && enabledInSettings) {
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
        if (!AdAccessibilityService.running) {
            NotificationHelper.notifyServiceDown(context)
        }
    }, 30_000L)
}
```

- **场景 A（开机后服务没绑上）**：`onReceive` 返回后进程即进入 cached 状态，Android 8+ 后台限制下 30 秒后的主线程回调大概率**不执行**。而「服务没起来」就意味着这个进程没有别的组件在跑——正是最容易被回收的时刻。
- **场景 B（覆盖安装）**：`CHANGELOG.md` 自己写了「MIUI 每次覆盖安装 APK 都会解绑无障碍服务」。解绑后 `ENABLED_ACCESSIBILITY_SERVICES` 里已不含本包 → `enabledInSettings` 为 false → 整个 `if` 跳过，**一条提醒都不发**。用户升级完以为还在工作。

同一个函数里 `StatsStore.flush()`（L21）在新进程里 `dirty` 恒为 false，是空操作（见 `StatsStore.kt:275`），注释「顺带冲刷统计落盘」也不成立。

**建议**：改用 `AlarmManager` / `JobScheduler` 做延迟复查；场景 B 需要单独判断——「曾经启用过（`serviceEverEnabled`）但现在设置里查不到」正是应当提醒的条件。

---

### 7. 图片盲点兜底在真实页面上的触发条件远比注释宽松

`AdAccessibilityService.kt:630-667`，门槛是：

1. 用户显式开启（`blindTapEnabled`，默认关）；
2. 会话开始 ≥ 1200ms；
3. 界面上可见文字 ≤ 4 且无「跳过」类文案；
4. 每 900ms 一次，最多 4 次。

而**会话在每个应用切前台时都会开**。相机预览、全屏图库、游戏加载页、视频播放器起播前的黑屏——这些页面 `looksLikeImageAd()` 全部返回 true，然后就去点屏幕 92% / 5.5%。

默认关是对的，但这是「用户一打开就可能在非广告页面乱点」的级别。另见第 9 条：`docs/RULES.md` 还明确写着「不做坐标盲点」。

**建议**：在 UI 里把风险写进开关的说明文案；或再加一条「会话包名在最近 N 次里有广告记录」的前置条件。

---

## 二、中等（可靠性 / 兼容性 / 体验）

### 8. 注释、常量、文档三处互相打架

| 位置 | 注释说 | 代码是 |
| --- | --- | --- |
| `AdAccessibilityService.kt:31`、`:825` | 「400ms 后控件仍在则手势」 | `CLICK_RETRY_DELAY_MS = 260L`（L64） |
| `AdAccessibilityService.kt:53` | 「放宽到 350ms」 | `LATE_SCAN_THROTTLE_MS = 260L`（L55） |
| `AdAccessibilityService.kt:79` | 「之后 260ms，再往后 600ms」 | `COLD_MID = 160` / `COLD_LATE = 240`（L83-84） |

`docs/RULES.md:75` 也照抄了 400ms。都不影响运行，但会让照着注释调参的人踩空。

---

### 9. `docs/RULES.md` 有三条与实现相反的结论

| 位置 | 文档说 | 实际 |
| --- | --- | --- |
| `RULES.md:120` | 「**不做坐标盲点**，绝不按固定坐标点屏幕」 | `tryBlindTap` 就是坐标盲点，还带用户可配 XY |
| `RULES.md:122` | 「**不做纯图片广告**，没有任何文字节点时直接放弃」 | `blindTapEnabled` 正是为它准备的 |
| `RULES.md:28` | 「会话在下列情况立即结束：…**成功跳过**」 | `verify()` 成功后故意不结束会话（L889-895 有三行注释解释） |

文档是「改规则前先看这里」的入口，这三条现在会误导。

---

### 10. 名单页图标圆角失效（主界面同一个坑修过，这里没修）

`AppPickerActivity.kt:444-450`

```kotlin
val icon = ImageView(this).apply {
    layoutParams = LinearLayout.LayoutParams(
        Ui.dp(this@AppPickerActivity, 38f), Ui.dp(this@AppPickerActivity, 38f)
    )
    scaleType = ImageView.ScaleType.FIT_CENTER
    clipToOutline = true        // ← 没有 background，outline 无从产生
}
```

`MainActivity.kt:343-347` 明确写着：

> 图标裁成圆角：`clipToOutline` 需要 `background` 提供 outline，
> 只设 `clipToOutline` 而不给 `background` 是不生效的（0.9.12 的遗漏）。

同一个机制，一个地方修了并留了注释，另一个地方忘了。

**建议**：补 `background = Ui.round(ctx, Color.TRANSPARENT, 10f)`。

---

### 11. 名单页在主线程同步枚举全部应用

`AppPickerActivity.kt:107-114`

```kotlin
private fun loadApps(pm: PackageManager): List<ApplicationInfo> = try {
    pm.getInstalledApplications(0)
        .filter { it.packageName != packageName }
        .filter { pm.getLaunchIntentForPackage(it.packageName) != null }  // 每包一次 IPC
        .sortedBy { appLabel(pm, it).lowercase() }                       // 每包再一次 IPC
} catch (_: Throwable) {
    emptyList()
}
```

装 200 个应用 ≈ 400 次 Binder 往返，全在 `onCreate`。对比 `MainActivity` 为同一件事专门写了 `labelCache` + 分批填充（L879-919）并量化了理由——两边的性能约定不一致。

另：`buildBody`（L364-368）一次性为所有应用建 View 树，每行 1 个 ImageView + 1 个 `ToggleView` + 3 个 TextView，200 个应用约 1200 个 View 在主线程 attach（图标是分批的，View 不是）。

---

### 12. 搜索过滤只藏行、不藏分割线

`AppPickerActivity.kt:364-368` 里 `rowDivider()` 是独立 `addView` 的，不进 `entries`；`applyFilter()`（L488-496）只切 `e.view.visibility`。

搜出 1 个应用时，界面上是「1 行内容 + 其余全部分割线」；搜不到时是「无匹配提示 + 一串悬空横线」。

---

### 13. `animateNumber` 的 ValueAnimator 不取消、不保存引用

`MainActivity.kt:939-951`

```kotlin
val a = ValueAnimator.ofInt(from, to).apply {
    duration = 480L
    interpolator = DecelerateInterpolator()
    addUpdateListener { tv.text = (it.animatedValue as Int).toString() }
}
a.start()
```

`refresh()` 在 onResume、滚动完成、清空统计时都会调，480ms 动画期间再来一次就两个 animator 抢着写同一个 `TextView.text`，数字来回跳。

同项目 `ToggleView.animateTo`（`Widgets.kt:255-268`）就正确做了 `animator?.cancel()`——同一个坑，一个踩了一个没踩。另外 animator 未绑定生命周期，`onDestroy` 后仍会跑完剩余帧。

---

### 14. `SpinnerRingView.onDraw` 每帧新建 `LinearGradient`

`Widgets.kt:205-213`

```kotlin
if (running) {
    arc.shader = LinearGradient(
        cx - r, cy - r, cx + r, cy + r,
        base, tail,
        Shader.TileMode.CLAMP
    )
    canvas.drawArc(rect, angle, 100f, false, arc)
    arc.shader = null
}
```

`running` 为真时每帧 `invalidate()` → 每帧 `new LinearGradient(...)` 再丢掉。120Hz 屏上是 120 次/秒的 shader 对象分配。

渐变的起止点只依赖 `cx/cy/r`（尺寸不变时恒定），完全可以缓存。这句代码正上方 `Widgets.kt:63` 的注释还写着「GPU 开销近乎为零」。

---

### 15. `TEXT_3` 在深浅两套色板下都达不到正文对比度

`Ui.kt:88`

```kotlin
val TEXT_3: Int get() = if (night) 0xFF646C72.toInt() else 0xFF98A0A6.toInt()
```

| 色板 | 前景 | 背景 | 对比度 | WCAG AA |
| --- | --- | --- | --- | --- |
| 浅色 | `#98A0A6` | `#F4F5F6` | ≈ 2.4:1 | 4.5:1 ❌ |
| 深色 | `#646C72` | `#1C1C1E` | ≈ 3.3:1 | 4.5:1 ❌ |

被用于 11sp 的说明文字、包名、图表标签——都是「要读才知道内容」的信息，不是纯装饰。`TEXT_2` 两种情况都约 6.8:1，是合格的。

---

### 16. `notificationTimeout="50"` 与代码节流互相浪费

`accessibility_service_config.xml:6` 设 50ms（几乎不合并），而代码侧 `SCAN_THROTTLE_MS = 80`（L48）、冷路径 160 / 240ms（L83-84）。

系统层每一次唤醒主线程投递事件，代码随即丢弃大半——每次丢弃都是一次白唤醒。`typeWindowContentChanged` 在视频播放、列表滚动、键盘弹出时极其密集。

`flagRequestEnhancedWebAccessibility` 在仓库里找不到依赖它才成立的规则，收益无法从代码证明，建议实测后再决定。

---

### 17. 无障碍事件跨线程传递

`AdAccessibilityService.kt:250`

```kotlin
scanHandler.sendMessage(Message.obtain(scanHandler, WHAT_STATE, e))
```

`AccessibilityEvent` 的系统侧回收时机不由应用控制，`onAccessibilityEvent` 返回后读取其字段存在拿到空 / null 的可能。好在 L216-218 有 `catch (Throwable)` 兜底，代价是这次事件静默丢失。

**建议**：在主线程就把 `packageName` / `className` 抽成不可变数据再投递。

---

### 18. 本项目自己的界面没有无障碍语义

全项目 0 处 `setContentDescription` / `setStateDescription` / `importantForAccessibility`：

- `ToggleView`（`Widgets.kt:225-292`）TalkBack 只会念「按钮」，开和关念法完全相同；
- `MiniBarsView`（`Widgets.kt:300-401`）的 7 天趋势没有任何文字等价物；
- `AppPickerActivity.kt:272` 的返回键 `text = "\u2190"` 只会被念成「左箭头」。

一个**靠无障碍服务工作**的应用，自己的界面把无障碍用户挡在门外，这个反差值得处理。

---

## 三、轻微（代码质量 / 死代码 / 一致性）

### 死代码

| 位置 | 说明 |
| --- | --- |
| `Ui.kt:486-541` | `HeroBackground` 全项目零调用，却附了 68 行解释一个已废弃方案的长注释 |
| `Ui.kt:210` | `rippleTransparent` 零调用 |
| `AdAccessibilityService.kt:1008` | `tapCenter` 零调用 |
| `MainActivity.kt:485` | `dividerParams` 零调用，且硬编码 `1` 像素未走 `Ui.dp` |
| `AdAccessibilityService.kt:132` | `Session.warm` 只在构造和日志里出现，从未参与任何判定——「温启动」这个设计实际没落地 |

### 清单

- **`BootReceiver` 的 `exported="true"`**（`AndroidManifest.xml:72`）无 permission 保护，任意应用可显式拉起它触发读盘 + `Settings.Secure` 查询；对照无障碍 service 正确用了 `BIND_ACCESSIBILITY_SERVICE`。
- **`QUERY_ALL_PACKAGES` + `<queries>` 同时存在**（`AndroidManifest.xml:5`、`26-31`）：前者已全量放行，后者是冗余配置。注释「再按能启动的应用声明一次」技术上不成立。走 Google Play 时前者属需申报项。
- **设计令牌在 Kotlin 和 XML 里各存一份**：`#1C1C1E` 出现在 `Ui.kt:70`、`drawable-night/dialog_bg.xml`、`values-night/themes.xml` 三处；`#0AA390` 在 `Ui.kt:91`、`values/themes.xml:17`、`values/styles.xml:6`。改一次品牌色要动 6 个文件。
- **`supportsRtl="true"` 但间距全是 `left` / `right`**（`AndroidManifest.xml:39` + 十余处 `leftMargin`），RTL 语言下会错位。
- **全部界面文案硬编码**，`strings.xml` 只有 4 条（3 条是系统用的）。无 i18n，不跟随系统语言。
- **`isMinifyEnabled = false`**（`app/build.gradle.kts:36`）让 `proguard-rules.pro` 和 `proguardFiles`（L38-41）完全失效，也没开 `shrinkResources`。
- **`load()` 与 `flush()` 各有三份近乎重复的序列化块**（`StatsStore.kt:277-320` / `348-388`），字段名写两遍，改一处忘另一处就是静默丢字段。
- **每点一下名单开关就整份 `HashSet` 重新序列化写盘**（`AppPickerActivity.kt:218-227` + `AppPrefs.kt:80-83`）。
- **`MainActivity` 的 `scroll.post{}` 建卡任务在 `onDestroy` 里没 removeCallbacks**（L119-128、932-936），只清了 `iconPump`。
- **`recordDiag` 与 `markDirty` 两套节流共用 `savePending`**（`StatsStore.kt:178-186` / `114-123`）：`removeCallbacks` 会让 `savePending` 与实际排队脱节。`recordDiag` 也没像 `recordAction`（L134）那样检查 `::file.isInitialized`。
- **日期键完全依赖设备本地时间**（`StatsStore.kt:97-106`）：改时间导致「今日归零」；往前跳产生的未来键因 `it < cutoff` 永远删不掉，长期堆积。清理只在 `record` 时触发，`load()` 后不裁剪。
- **`AppPrefs` 名单 getter 直接返回内部缓存引用**（L45-57、71-83）：当前所有调用点都规矩地先 `HashSet(...)` 拷贝，但 API 层把可变内部状态暴露给了全部调用方。踩了的表现是「当前会话生效、重启恢复原样」，极难排查。
- **两处「清空」交互不一致**：清空统计有确认框，清空动作记录直接生效（`MainActivity.kt:617-621`）。
- **`formatActionTime` 每次调用 new 两个 `SimpleDateFormat`**（`MainActivity.kt:849`），且每次 onResume 全量重建「最近动作」列表。
- **`MainActivity.kt:150-173` 挂着两段互相否定的 KDoc**：前一段描述的光晕方案在 0.9.18 已被删掉，是悬空注释。
- **`Ui.kt:33` 的「8pt 网格」约定**与实际散落的 11 / 13 / 15 / 9 / 2dp 矛盾。
- **`dailyTotals` 与 `dailyLabels` 各自取「今天」**（`StatsStore.kt:234-262`），两次调用恰好跨过午夜会让柱状图与星期标签错位一天。修法是让 `dailyLabels` 复用已算出的键。
- **`ensureChannel` 只在发通知时才创建渠道**（`NotificationHelper.kt:21-28`）：同 id 重复创建是幂等的，但渠道一旦以 `IMPORTANCE_DEFAULT` 建立，将来想降到 `IMPORTANCE_LOW` 不会生效。建议挪到 `QingPingApp.onCreate`。
- **`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`** 直跳系统白名单页（`MainActivity.kt:764-779`）有完整 try/catch，但同文件四处更常用的 `startActivity`（L249-253 无障碍设置、L461-462、L469-470、L1048-1049）没有保护，设置页不存在时会 `ActivityNotFoundException`。
- **`POST_NOTIFICATIONS` 被拒后没有回退引导**（`MainActivity.kt:1055-1060`）：`notifyServiceDown` 里的 `SecurityException` 被静默吞掉，用户永远不会知道掉线提醒这条唯一渠道已经关了。

### 复核后判定「不算问题」的

以下三条在初审时被提出，复核后驳回或降级，记录在此避免下一轮重复讨论：

- **debug 包 `debuggable=true` 且用 release 签名**：固定签名是**有意取舍**（保证不卸载、不丢无障碍授权），理由成立，不按安全问题算。只建议正式分发只出 release 包。
- **`getStringSet` 共享引用坑**：`AppPrefs.kt:49`、`75` 都做了 `HashSet(...)` 拷贝，**这个经典坑已经规避了**，是亮点不是问题。
- **`PendingIntent` 缺 `FLAG_IMMUTABLE`**：`NotificationHelper.kt:44` 写对了。

---

## 四、值得肯定的地方

具体到位置，不是客套：

1. **`getStringSet` 的拷贝做对了**（`AppPrefs.kt:49/56/75/82`）——这是 SharedPreferences 最经典的坑，绝大多数项目在这里默默丢数据。
2. **按天历史的日期运算避开了夏令时陷阱**（`StatsStore.kt:208-227`）：用 `Calendar.add(DAY_OF_YEAR, -1)` 而不是「减 86400000」，注释还解释了为什么。这是整个仓库里最扎实的一处细节。
3. **图标分批填充量化后动手**（`MainActivity.kt:872-919`）：每 16ms 补 3 个、命中缓存直返、`onDestroy` 清理。注释准确说出了原始痛点（「8 次同步跨进程调用 + 8 次 PNG 解码」），不是拍脑袋优化。
4. **状态栏让位放对了层**（`MainActivity.kt:99-105`）：`paddingTop` 放在 `ScrollView` 而不是内容根布局，配 `clipToPadding = false`，注释写明了写错会长什么样。手拼界面极容易写反。
5. **规则是纯函数、有 JVM 回归用例**（`RuleEngineTest.kt` 166 行，覆盖 21 条真实文案样本），`RuleEngine` 与执行逻辑解耦。改正则不必靠真机碰运气——这个投入在同类项目里很少见。
6. **`SKIP_EXCLUDE` 里「秒后自动」而非「秒后」这个细节**（`RuleEngine.kt:55`）有单测背书，注释记录了 0.9.11 是怎么被单测抓出来的。这是「用测试固化踩过的坑」的正面样本。
7. **`clipToOutline` 需要 `background` 这条坑**在 `MainActivity` 里既修了又写了注释（L343-346）——只是名单页漏了同一个处理（见第 10 条）。

---

## 五、建议的修复顺序

1. **先修第 1、2、3 条**——三处都是「改几行就恢复设计意图」的死逻辑 / 失效判定，收益最大、风险最低。
2. **再处理第 5 条**（`stats.json` 改 tmp + rename + 每条记录独立容错 + 损坏备份）——这是本文档里唯一会**不可逆丢数据**的问题。
3. **第 6 条**掉线提醒：要么改用 `AlarmManager` / `JobScheduler` 做延迟复查，要么在「覆盖安装后权限丢失」场景补一条主动提示。
4. **第 9 条文档三条、第 8 条三个常量**跟着代码一起改，避免下次又照着过时文档调参。
5. **第 4 条**需要在真机上验证一次「独立进程广告窗口」场景再决定放行条件——这条改错会抵消 0.9.5 的修复。

---

## 附：审查方法说明

- `ops_bash` 在本工作区不可用（工作区根目录 ACL 问题），全部文件读取通过 `ops_inspect_local_file` / `ops_grep` / `ops_glob` 完成。
- 行号均经过二次核对，引用的是本报告写作时（versionCode 26）的文件内容。
- 单测覆盖范围仅 `RuleEngine` 纯函数；会话时段、窗口扫描、点击链路依赖 `AccessibilityService`，不在单测范围内——第 1~4 条的修复都需要真机验证。
