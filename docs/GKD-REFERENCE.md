# GKD 参考调研与清屏改造建议

调研对象：[gkd-kit/gkd](https://github.com/gkd-kit/gkd)（GPL-3.0，46.4k stars，v1.13.2，2026-11-13）。
规则来源：[Lin-arm/GKD_subscription](https://github.com/Lin-arm/GKD_subscription)（8.2k stars，v664，1024 应用 / 2575 规则组 / 11 类别）。
依据其仓库源码（`gkd-selector`、`gkd-app`）与 [官方文档](https://gkd.li/guide/)。

**只读调研**：未改清屏代码，未安装 GKD。调研时设备未连接，未能真机抓取弹窗样本。
参考源码副本见 `_ref/gkd/`（GPL-3.0，仅供对照阅读，未并入清屏源码）。

---

## 一、为什么 GKD 能做「应用内弹窗广告」

清屏 0.9.21 的能力：开屏（前台 10 秒会话）+ 广告 SDK 全屏 Activity（类名前缀）+ 坐标盲点（默认关）。
**不做**应用内弹窗 / 悬浮层 / 卡片广告。

差别不在「识别能力」，而在**规则作用的粒度**：

| | 清屏 | GKD |
| --- | --- | --- |
| 规则范围 | 全局：任何界面只要窗口内出现「跳过/关闭/×」就点 | 每条规则绑定 **应用 + Activity + 节点选择器** |
| 会话 | 时间窗口（10 秒） | 规则元数据 `matchTime` / `actionMaximum` / `resetMatch` |
| 负例 | 全局黑名单词 | `excludeMatches` / `excludeActivityIds` 按规则写 |
| 扩展 | 改代码 | 加一条 JSON 规则 |

正因为 GKD 的规则能写「这个页面上的这个具体节点」，它才能处理普通界面里的弹窗和卡片广告而不误触；
清屏的全局匹配只能靠「宁可不拦」兜底。

## 二、GKD 规则模型（`RawSubscription.kt` 源码）

```
订阅 (id, name, version)
├─ globalGroups[]   全局规则组（matchAnyApp 等声明作用域）
└─ apps[]  (id = 宿主包名, name, groups[])
   └─ groups[] (key, name, desc, enable, activityIds, rules[])
      └─ rules[] (key, name, matches, action, actionMaximum, ...)
```

### 字段（`RawCommonProps` / `RawRuleProps` / `RawAppRuleProps`）

| 字段 | 含义 | 对清屏的启发 |
| --- | --- | --- |
| `activityIds` / `excludeActivityIds` | 规则只在指定 Activity 生效/排除 | 精确限定页面，替代「时间窗口内全局扫描」 |
| `matches` | 列表，**全部**命中（AND） | 多条选择器组合复杂条件 |
| `anyMatches` | 任一命中（OR） | 多入口变体 |
| `excludeMatches` / `excludeAllMatches` | 命中任一/全部则整条拒绝 | 负例排除，防误触 |
| `matchTime` / `matchDelay` | 匹配生效时长/延迟 | 对应清屏 10 秒会话 + 补扫 |
| `actionMaximum` / `actionCd` / `actionDelay` | 最多次数/冷却/延迟 | 清屏只有「每控件最多 2 次」 |
| `resetMatch` | 何时重置状态（如 `app`） | 清屏用冷却时间硬编码 |
| `preKeys` | 前序规则键（分段点击） | 分段广告（点广告→点关闭） |
| `action` | `click`/`longClick`/`back`/`swipe`/`none` | 多动作 |
| `fastQuery` | 快速查询路径 | 性能分档 |
| `versionCode` / `versionName` | 版本限定 | 规则随版本适配 |

### 匹配语义（`RuleSelectorMatcher.kt`）

1. `anyMatches` 按顺序找，命中一个即作前置；全不中 → 不匹配
2. `matches` **逐条全部命中**
3. `excludeMatches` / `excludeAllMatches`：任一条命中 → 整条拒绝
4. 最终动作目标是 `matches` 最后一条命中的节点

### 规则结构示意（来自官方订阅文档）

```json5
{
  id: 'com.zhihu.android', name: '知乎',
  groups: [{
    key: 0, name: '开屏广告',
    rules: { matches: 'TextView[id="com.zhihu.android:id/btn_skip"]' },
  }],
}
```

### 选择器语法（`gkd-selector`，56 文件约 330 KB，纯 commonMain）

类似 CSS，但支持 Android 属性与逻辑表达式：

- 属性：`[text^="跳过"]` `[text.length<=10]` `[vid="btn_skip"]` `[visibleToUser=true]` `[clickable=true]`
- 逻辑：`[a=1 && b>1 || c=2]`、取反 `[!(vid="title")]`
- 关系：`>` 祖孙、`<` 子、`+` / `-` 兄弟、`<<` 深度优先子孙、`->` 回溯
- 变量与调用：`text.length`、`desc.get(0)`、`a.plus(1)`
- `@` 指定目标节点
- 编译入口：`Selector.compile(source)` → `Selector.match(node, adapter, options)`
- 节点通过 `NodeAdapter<T>` 抽象（`getName/getChildCount/getChild/getParent/getNodeKey/getAttr`），
  不依赖 Android，换适配器即可换平台（GKD 同时给 Android 节点和 JVM 模拟树用）

### 动作（`ActionPerformer.kt`）

- `click`：节点 clickable → `ACTION_CLICK`，否则手势点中心
- `clickCenter` / `longClick` / `longClickCenter`：手势
- `back`：全局返回
- `swipe`：按 `swipeArg` 坐标表达式（`left/top/right/bottom/width/height/screenWidth/screenHeight`），
  经 `li.songe.expression` 静态校验，拒绝函数调用与未知变量

### 前台判定（`AndroidForegroundState.kt`）

GKD 不是只看一个包名，而是多种来源综合：`A11y` 事件、任务栈、节点树、活动窗口，
带有「确认/待定」与失效重算（`MatchInvalidationReason.ForegroundConflict`）。
这解释了它为什么能在应用内换 Activity 后仍保持正确的匹配上下文——清屏目前只看事件里的
`packageName` + `className`。

## 三、真实规则样本（摘自 Lin-arm 订阅源）

### QQ 开屏（`com.tencent.mobileqq` key 0）

```
excludeActivityIds: ['.activity.ChatActivity', '.search.activity.UniteSearchActivity']
excludeMatches: '[vid="root"]'
matches: 'TextView[text^="跳过"][text.length<=10][!(vid="title")]'
matchTime: 10000, actionMaximum: 1, resetMatch: 'app'
```

关键：**聊天页、搜索页直接排除**；`excludeMatches: '[vid="root"]'` 再排一次。
源码注释原话：只「排除 EditText[vid="input"]」会因滑动消息造成误触。

### QQ 小程序开屏（key 13）

```
activityIds: ['.mini.appbrand.ui.AppBrandUI', '.activity.miniaio.MiniChatActivity']
matches: ['[text="广告"][visibleToUser=true]', '[text="跳过"][visibleToUser=true]']
```

两条都命中才算（先确认是广告卡，再点跳过）。

### QQ 好友动态详情页广告（key 1-0）

```
matches: '@[desc="关闭广告"][visibleToUser=true] <4 RelativeLayout <2 LinearLayout
          <2 LinearLayout < FrameLayout <n RecyclerView < FrameLayout - FrameLayout >2 [text="详情"]'
```

用祖先/兄弟关系定位「详情」标题旁的关闭按钮——清屏的「右上角 + 小尺寸」完全区分不了。

### 小红书 全屏广告-优惠券弹窗（key 4-0）

```
activityIds: 'com.xingin.reactnative.ui.XhsReactTranslucentActivity'
matches: '@ImageView[visibleToUser=true] < * -2 * > [text="你有新人券待领取"]'
```

**这就是典型的应用内全屏弹窗广告**：包名仍是小红书，Activity 是透明 Activity 盖在上面。
靠包名或时间窗口都区分不出，只能靠「指定 Activity + 与广告文案相邻的节点关系」。

### 全局开屏规则（`globalGroups[开屏广告-全局]`）

```
matchTime: 10000, actionMaximum: 2, resetMatch: 'app'
excludeMatches: 一堆（Submit/书签/搜索/历史记录/设置/跳过片头…）
anyMatches: ['[text*="跳过"][text.length<10][width<500 && height<300][visibleToUser=true]', ...]
```

连全局兜底也大量做负例过滤。

## 四、GKD 的工程规模（判断「值不值得抄」）

- `gkd-selector`：56 个文件 330 KB 源码（解析器 AST、类型检查、表达式求值、编译为匹配程序）
- `gkd-app`：`MatchCoordinator` 29 KB、`MatchScheduleMachine` 16 KB、`A11yQueryContext` 30 KB、
  `ActionPerformer` 13 KB、`AndroidForegroundState` 15 KB（全是 Kotlin）
- 依赖：Kotlin Multiplatform、kotlinx.serialization、Room、Compose Multiplatform、DataStore…
- 清屏：约 5000 行、零第三方依赖、纯原生 View

**结论：不整体移植。** 规则质量靠社区维护 + 每条规则附 `snapshotUrls`（快照链接可在
[i.gkd.li](https://i.gkd.li) 审查），这才是低误触的关键，不是算法本身。
官方 FAQ 也承认：耗电取决于启用的规则数与界面节点量，全开 1300+ 规则会耗电。

## 五、给清屏的改造建议（按性价比）

### P0：把规则从硬编码升级为数据（不引依赖）

```kotlin
data class UiRule(
    val id: String, val name: String,
    val pkg: String,                          // 宿主包名
    val activityIds: List<String> = emptyList(),  // 空 = 任意 Activity
    val excludeActivityIds: List<String> = emptyList(),
    val matches: List<String> = emptyList(),      // 全部命中（AND）
    val excludeMatches: List<String> = emptyList(),
    val action: String = "click",
    val maxActions: Int = 1,
    val cooldownMs: Long = 5000,
)
```

- 用 `org.json` 存 `filesDir/rules.json`，用户可增删/导入
- 开屏规则保留现有会话作为兜底，但**每条规则自带 `activityIds` / `excludeActivityIds`**，
  不再有「任何页面看到跳过就点」的全局行为
- 匹配前先比对 `pkg` 与当前 Activity 类名（事件 `className` 已有，需保证用的是前台窗口）

### P1：应用内弹窗广告——只做确定性高的

- 目标：广告 SDK 弹窗 / 透明 Activity 弹窗 / 局部卡片广告
- 规则来源：直接参考 GKD 订阅里 `全屏广告-弹窗广告` / `全屏广告-会员活动弹窗` /
  `局部广告` 等组的 `activityIds + matches`
- 选你常用应用（QQ、微信、淘宝、小红书、B站）先验证
- 真实样本可来自清屏已采集的「最近动作」+ 诊断快照，或 adb `uiautomator dump`
- **不做通用弹窗检测**（遮罩 + 居中卡片 + 关闭按钮）——与正常对话框无法区分

### P2：选择器能力（不移植完整引擎）

最小可用子集：
- `activityIds` / `excludeActivityIds`
- `text` 精确/包含/正则、`vid` 精确、`desc` 精确/包含
- `visibleToUser`、`clickable`
- 兄弟/祖先关系（`@[desc="关闭"] - [text="推荐你试试这些玩法"]`）
- 否定 `excludeMatches`、`anyMatches`
- 规则元数据：`matchTime`、`actionMaximum`、`resetMatch`

手写递归匹配器约 200~400 行 Kotlin，不必移植 AST/编译器。

### P3：对会话管理的启发

- `matchTime` 只在规则允许的页面内计时
- `actionMaximum` 按规则组限次，而不是只按控件指纹
- `resetMatch: 'app'` 切应用后重置计数
- `preKeys` → 分段广告的可能（先点「广告/更多」，再点「关闭这条」）

## 六、下一步

1. **需要真机验证**：选 2~3 个最常遇到的应用内弹窗，抓节点树 → 按 GKD 订阅的规则写法
   写清屏自己的小规则 → 只在指定 Activity 生效
2. 设备连接后可直接用 `adb_ui` / `uiautomator dump` 抓界面树，对照本文件的规则样本
3. 提醒：GKD 规则仓库是 GPL-3.0 / 无声明许可，**参考规则数据写自己的规则**可以，
   复制代码需遵守 GPL

## 附：本次下载的参考资料（`_ref/gkd/`）

| 文件 | 来源 |
| --- | --- |
| `qq_rules.ts` | Lin-arm/GKD_subscription `src/apps/com.tencent.mobileqq.ts` |
| `xhs_rules.ts` | Lin-arm/GKD_subscription `src/apps/com.xingin.xhs.ts` |
| `gkd_raw_sub.kt` | gkd-kit/gkd `RawSubscription.kt`（规则数据结构） |
| `gkd_sel.kt` | `Selector.kt`（选择器对外 API） |
| `NodeAdapter.kt` | `NodeAdapter.kt`（节点适配接口） |
| `RuleSelectorMatcher.kt` | `RuleSelectorMatcher.kt`（匹配组合语义） |
| `GkdAction.kt` / `ActionPerformer.kt` | 动作定义与执行 |
| `MatchScheduleMachine.kt` | 匹配调度状态机 |
| `RuleScopePolicy.kt` | 规则作用域与版本匹配 |
| `AndroidForegroundState.kt` | 前台判定 |
| `gkd_arch.md` | `docs/architecture.md` |
| `gkd_license.txt` | GPL-3.0 全文 |
