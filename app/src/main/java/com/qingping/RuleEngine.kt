package com.qingping

/**
 * 内置静态规则引擎。与执行逻辑解耦，后续可扩展为 JSON 规则订阅。
 *
 * 0.8 起大量参考现成同类工具的实战策略（GKD 的规则选择器思路、
 * 李跳跳/一指禅的"开屏时段"判定），核心是三条：
 *
 * 1. **开屏时段**：只在应用切换到前台后的几秒内识别跳过按钮。
 *    视频类应用的"跳过片头/跳过片尾"是长驻控件，不加时段限制必然误点。
 * 2. **文案白名单 + 黑名单**：白名单是"跳过/skip/带倒计时的关闭广告"，
 *    黑名单排除"片头/片尾/花絮/此集/引导/教程"等播放器与新手引导场景。
 * 3. **控件形态约束**：跳过按钮是小尺寸角标，整行整块的大按钮一律不点。
 *
 * 保守原则不变：绝不盲点屏幕坐标，所有点击都必须落在通过上述三重校验的控件上。
 */
object RuleEngine {

    /** 开屏时段：应用切到前台后多久内允许识别跳过按钮（毫秒） */
    const val SPLASH_WINDOW_MS = 10000L

    /** 跳过按钮的文案长度上限：超过一定长度的多半是正文或标题 */
    private const val SKIP_MAX_LEN = 12

    /** 跳过按钮的尺寸上限（相对屏幕比例）：开屏跳过永远是小角标 */
    const val MAX_BTN_W_RATIO = 0.55f
    const val MAX_BTN_H_RATIO = 0.12f

    /**
     * 开屏跳过文本（包含匹配，忽略大小写）。
     * 覆盖实测样本：
     *   "跳过"、"跳过 02"（贴吧）、"1s 跳过广告"（航旅纵横）、
     *   "5s后跳过"、"Skip"、"Skip Ad"、"关闭广告 3s"。
     */
    private val SKIP_TEXT = Regex(
        "跳过" +                       // 最常见：跳过、跳过 02、5s后跳过
        "|skip\\s*ad|\\bskip\\b|ad\\s*close" +   // 英文：Skip / Skip Ad / ad close
        "|\\d+\\s*[sS秒]?\\s*后?\\s*(?:关闭|跳过)" +   // 数字在前：3s关闭、3秒后关闭
        "|(?:关闭|跳过)(?:广告)?\\s*\\d+\\s*[sS秒]?",    // 数字在后：关闭广告 3s
        RegexOption.IGNORE_CASE
    )

    /**
     * 黑名单：命中这些词的控件一定不是开屏广告按钮。
     * 主要来自播放器（跳过片头/片尾/花絮）、新手引导、直播场次切换等场景。
     */
    private val SKIP_EXCLUDE = Regex(
        "片头|片尾|片花|预告|花絮|彩蛋|此集|该集|下集|上集|下一集|上一集|" +
        "开场|片前|前置|引导|教程|介绍|讲解|演示|演示视频|" +
        "直播|回放|试看|免广告|会员|订阅|更新|" +
        // "5 秒后自动跳过" —— 这类文案是广告页的提示语，不是按钮，
        // 点它基本等于点到广告本身。
        // 注意这里必须是"秒后自动"而不是"秒后"：写成"秒后"会把
        // "3秒后关闭""5秒后跳过"这种真按钮一起误杀（0.9.11 由单测发现）。
        "自动跳过|秒后自动|倒计时|即将进入|即将跳转|" +
        // 英文片头片尾与网页正文里的 "Skip to content" / "Skip tutorial"
        "intro|outro|content|tutorial|guide|step",
        RegexOption.IGNORE_CASE
    )

    /**
     * 开屏场景额外接受的"关闭"类文案（很多开屏广告只有 × 或"关闭"）。
     *
     * 0.9.13：删掉 `close`、`x`、`X`。这三个在真实误拦里是主力——
     * 微信界面上一个文案为 `close` 的控件被当成开屏关闭按钮点掉过（有动作日志为证），
     * WebView、小程序、网页里的 close 到处都是；单个字母 x/X 更是连输入框清除键
     * 都能命中。剩下的中文「关闭」和纯符号 ×✕✖㐅 至少语义是唯一的。
     *
     * 代价：只有英文 "close" 或小写 x 的开屏广告会漏拦。相比点掉用户正在看的页面，
     * 漏拦一个开屏可以接受——这也符合"宁可不拦，也不能误触"的一贯原则。
     */
    private val SPLASH_CLOSE_TEXT = setOf(
        "关闭", "关闭广告", "×", "✕", "✖", "㐅"
    )

    /**
     * 广告 SDK 全屏 Activity 的关闭按钮文案。
     *
     * 这一组只在**确认是广告 SDK 的全屏页**时才会用到（调用点是 clickCloseButton，
     * 前置条件是 RuleEngine.isAdActivity(cls) 命中），所以可以比开屏那组宽松些：
     * 页面类名已经证明这是广告了，界面上写着 close / x 的确实就是关广告的按钮。
     */
    private val CLOSE_TEXT = setOf(
        "关闭", "关闭广告", "跳过广告", "关闭獎勵", "×", "✕", "x", "X", "close", "Close"
    )

    private const val CLOSE_ID_HINT = "close"
    private const val SKIP_ID_HINT = "skip"

    /** 常见广告 SDK 的 Activity 全限定类名前缀 */
    val AD_ACTIVITY_PREFIXES = listOf(
        "com.bytedance.sdk.openadsdk.",           // 字节穿山甲 / Pangle
        "com.qq.e.ads.",                          // 腾讯优量汇 / 广点通
        "com.qq.e.tg.",                           // 优量汇激励视频
        "com.baidu.mobads.appactivity.",          // 百度
        "com.baidu.mobads.sdk.api.",
        "com.kwad.components.ad.",                // 快手联盟
        "com.kwad.sdk.api.",
        "com.mbridge.msdk.",                      // Mintegral
        "com.sigmob.sdk.",                        // Sigmob
        "com.anythink.",                          // TopOn
        "com.unity3d.ads.",                       // Unity Ads
        "com.unity3d.services.ads.",
        "com.vungle.warren.ui.",                  // Vungle / Liftoff
        "com.applovin.adview.",                   // AppLovin
        "com.applovin.impl.adview.",
        "com.google.android.gms.ads.AdActivity",  // AdMob
        "com.ironsource.sdk.activities.",         // ironSource
        "com.inmobi.ads.",                        // InMobi
        "com.inmobi.media.",
        "com.huawei.hms.ads.",                    // 华为广告
        "com.miui.zeus.",                         // 小米
        "com.aps."                                // 荣耀
    )

    /**
     * 默认误触跳转自动返回名单。
     *
     * 两类目标：各家应用商店，以及电商/短视频 —— 后者才是"摇一摇""扭一扭"
     * 这类误触广告的真正落地页，比应用商店常见得多。
     * 名单本身不构成误伤风险：服务层还会要求"这次跳转发生在某个 App 的
     * 开屏窗口里"，用户自己从桌面打开淘宝不会被返回。
     */
    val DEFAULT_JUMP_PKGS: Set<String> = setOf(
        "com.tencent.android.qqdownloader",  // 应用宝
        "com.baidu.appsearch",               // 百度手机助手
        "com.wandoujia.phoenix2",            // 豌豆荚
        "com.huawei.appmarket",              // 华为应用市场
        "com.hihonor.appmarket",             // 荣耀应用市场
        "com.heytap.market",                 // OPPO 软件商店
        "com.bbk.appstore",                  // vivo 应用商店
        "com.xiaomi.market",                 // 小米应用商店
        "com.sec.android.app.samsungapps",   // 三星
        "com.meizu.mstore",                  // 魅族
        "com.lenovo.leos.appstore",          // 联想
        "com.taobao.taobao",                 // 淘宝
        "com.tmall.wireless",                // 天猫
        "com.jingdong.app.mall",             // 京东
        "com.xunmeng.pinduoduo",             // 拼多多
        "com.taobao.idlefish",               // 闲鱼
        "com.achievo.vipshop",               // 唯品会
        "com.ss.android.ugc.aweme",          // 抖音
        "com.ss.android.ugc.aweme.lite",     // 抖音极速版
        "com.smile.gifmaker",                // 快手
        "com.kuaishou.nebula"                // 快手极速版
    )

    /** 零宽字符：广告方会插进文案里规避文本匹配 */
    private val ZERO_WIDTH = Regex("[\u200B-\u200D\uFEFF]")

    /** 分隔符与包裹符："跳 过"、"跳\n过"、"跳·过"、"[跳过]" */
    private val SEPARATORS = Regex("[\\s\\p{Z}·\\-_|/•\\[\\]()（）【】]+")

    /** 去掉零宽字符与分隔符，得到紧凑文案 */
    fun normalizeText(text: String): String =
        SEPARATORS.replace(ZERO_WIDTH.replace(text, ""), "")

    private fun isSkipToken(t: String): Boolean {
        if (t.isEmpty() || t.length > SKIP_MAX_LEN) return false
        if (SKIP_EXCLUDE.containsMatchIn(t)) return false
        return SKIP_TEXT.containsMatchIn(t)
    }

    /**
     * 判断文案是不是开屏"跳过"按钮。
     * 三重校验：长度上限 + 黑名单排除 + 白名单命中。
     * 先按原文匹配（快路径），再按去掉零宽字符与分隔符的紧凑文案匹配，
     * 覆盖 "跳 过" / "跳·过" / "[跳过]" 这类被拆开或包裹的写法。
     */
    fun isSkipText(text: String): Boolean {
        val raw = text.trim()
        if (raw.isEmpty()) return false
        if (isSkipToken(raw)) return true
        val packed = normalizeText(raw)
        return packed != raw && isSkipToken(packed)
    }

    /**
     * 多子节点拼接匹配：广告常把按钮文案拆成两个节点（"跳" + "过"），
     * 或把倒计时并进同一行（"跳过" + "3s"）。这里把容器的直接子节点
     * 文案拼起来再判定一次。
     */
    fun isCompositeSkipText(childTexts: List<String>): Boolean {
        if (childTexts.size < 2) return false
        val sb = StringBuilder()
        for (c in childTexts) {
            val t = c.trim()
            if (t.isEmpty()) continue
            sb.append(t)
        }
        if (sb.length == 0) return false
        val joined = sb.toString()
        if (joined.length > SKIP_MAX_LEN + 4) return false
        return isSkipText(joined)
    }

    /** 开屏场景下额外可接受的"关闭/×"文案 */
    fun isSplashCloseText(text: String): Boolean = text.trim() in SPLASH_CLOSE_TEXT

    /** 该文案是否命中了黑名单（诊断用，说明"虽然像但不是"） */
    fun isExcludedText(text: String): Boolean = SKIP_EXCLUDE.containsMatchIn(text.trim())

    fun isCloseText(text: String): Boolean = text.trim() in CLOSE_TEXT

    fun isCloseId(viewId: String?): Boolean =
        viewId != null && viewId.substringAfterLast('/', viewId).lowercase().let {
            it.contains(CLOSE_ID_HINT) || it.contains("dismiss")
        }

    fun isSkipId(viewId: String?): Boolean =
        viewId != null && viewId.substringAfterLast('/', viewId).lowercase().contains(SKIP_ID_HINT)

    /**
     * 跳过按钮的形态约束：开屏跳过永远是角落里的小控件。
     * 整行整块的大按钮（信息流里的"关闭广告"）一律拒绝，避免误触。
     */
    fun isPlausibleButton(w: Int, h: Int, screenW: Float, screenH: Float): Boolean {
        if (w <= 0 || h <= 0) return false
        if (screenW <= 0f || screenH <= 0f) return true
        return w <= screenW * MAX_BTN_W_RATIO && h <= screenH * MAX_BTN_H_RATIO
    }

    /** @deprecated 0.4 起不再等待倒计时：按钮倒计时期间即可点击。恒返回 0。 */
    fun skipDelayMs(text: String): Long {
        return 0L
    }

    fun isAdActivity(className: String): Boolean =
        AD_ACTIVITY_PREFIXES.any { className.startsWith(it) }

    fun isJumpTarget(pkg: String): Boolean = AppPrefs.autoBackPkgs.contains(pkg)
}
