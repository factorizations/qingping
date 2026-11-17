package com.qingping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RuleEngine 的回归用例，对应 docs/RULES.md 文末那张表。
 *
 * 为什么要有它：规则是三道闸（时段 / 文案黑白名单 / 形态）里唯一靠字符串判定的，
 * 改一个正则字就可能把"跳过片头"放进来、或者把"跳过 02"挡在外面，而这两种错误
 * 在真机上都要等到下一次进应用才会被发现。这套用例只跑纯 JVM，不碰 Android，
 * 改完规则 `gradle test` 一下就知道有没有踩到已有的坑。
 *
 * 注意：这里只测纯函数。会话时段、窗口扫描、点击链路依赖 AccessibilityService，
 * 不在单测范围内，改动那部分仍然需要真机验证。
 */
class RuleEngineTest {

    // ---------- 文案白名单：应当命中 ----------

    @Test
    fun skipTextHitsRealSamples() {
        val hits = listOf(
            "跳过",                    // 最常见的两字按钮
            "跳过 02",                 // 百度贴吧实测样本
            "跳过 03",                 // 倒计时变体
            "5s后跳过",                // 倒计时后置
            "1s 跳过广告",             // 航旅纵横实测样本
            "关闭广告 3s",             // 关闭类倒计时
            "3秒后关闭",               // 数字在前
            "广告 5s 关闭",            // 数字在中间
            "Skip",                    // 英文
            "Skip Ad",
            "跳 过",                   // 中间插空格
            "[跳过]",                  // 包裹符
            "跳\u200B过"               // 零宽字符
        )
        for (t in hits) assertTrue("应当命中：$t", RuleEngine.isSkipText(t))
    }

    // ---------- 文案黑名单：必须拒绝 ----------

    @Test
    fun skipTextRejectsFalsePositives() {
        val misses = listOf(
            "跳过片头",                    // 播放器
            "跳过片尾",
            "Skip intro",
            "Skip to content",             // 网页正文跳转
            "跳过此集",                    // 剧集切换
            "下一集",
            "免广告",                      // 会员权益文案
            "开通会员跳过广告",
            "点击这里跳过广告查看更多内容",   // 长句，超长度上限
            "新手引导",
            "关闭广告后重新播放"            // 无数字的否定句式
        )
        for (t in misses) assertFalse("应当拒绝：$t", RuleEngine.isSkipText(t))
    }

    @Test
    fun plainCloseIsNotASkipText() {
        // "关闭" 只能走右上角补充通道，不能被当成"跳过"按钮随便点
        assertFalse(RuleEngine.isSkipText("关闭"))
        assertFalse(RuleEngine.isSkipText("关闭广告"))
        assertTrue(RuleEngine.isSplashCloseText("关闭"))
    }

    // ---------- 复合文案（拆成子节点的按钮） ----------

    @Test
    fun compositeTexts() {
        assertTrue(RuleEngine.isCompositeSkipText(listOf("跳", "过")))
        assertTrue(RuleEngine.isCompositeSkipText(listOf("跳过", "3s")))
        assertFalse(RuleEngine.isCompositeSkipText(listOf("跳", "过", "片头")))
        assertFalse(RuleEngine.isCompositeSkipText(listOf("跳")))
        assertFalse(RuleEngine.isCompositeSkipText(emptyList()))
    }

    // ---------- 归一化 ----------

    @Test
    fun normalizeStripsSeparatorsAndZeroWidth() {
        assertEquals("跳过", RuleEngine.normalizeText("跳·过"))
        assertEquals("跳过", RuleEngine.normalizeText("跳 过"))
        assertEquals("跳过", RuleEngine.normalizeText("[跳过]"))
        assertEquals("跳过", RuleEngine.normalizeText("跳\u200B过"))
    }

    // ---------- 右上角「关闭 / ×」通道 ----------

    @Test
    fun splashCloseSetIsExactMatchOnly() {
        assertTrue(RuleEngine.isSplashCloseText("关闭"))
        assertTrue(RuleEngine.isSplashCloseText("关闭广告"))
        assertTrue(RuleEngine.isSplashCloseText("×"))
        assertTrue(RuleEngine.isSplashCloseText("✕"))
        // 不是精确等于集合里的某个词就一律不算，避免"关闭页面"这类长文案被放行
        assertFalse(RuleEngine.isSplashCloseText("取消"))
        assertFalse(RuleEngine.isSplashCloseText("关闭页面"))
        assertFalse(RuleEngine.isSplashCloseText(""))
    }

    /**
     * 0.9.13 回归：开屏的"关闭"通道不再接受英文 close 和单字母 x/X。
     *
     * 起因是实机动作日志里的一条：`19:56:03 微信 开屏「close」· 已点击`。
     * 微信没有开屏广告，清屏却点了它界面上一个文案为 close 的控件。
     * 这三个 token 在正常应用里到处都是（WebView、小程序、输入框清除键），
     * 而它们对开屏场景的边际价值极低，所以从 SPLASH_CLOSE_TEXT 里移除。
     */
    @Test
    fun splashCloseRejectsAmbiguousEnglishTokens() {
        assertFalse(RuleEngine.isSplashCloseText("close"))
        assertFalse(RuleEngine.isSplashCloseText("Close"))
        assertFalse(RuleEngine.isSplashCloseText("x"))
        assertFalse(RuleEngine.isSplashCloseText("X"))
        // 但广告 SDK 全屏页（类名已确认是广告）仍然认这些，那条通道不变
        assertTrue(RuleEngine.isCloseText("close"))
        assertTrue(RuleEngine.isCloseText("x"))
    }

    // ---------- 形态约束 ----------

    @Test
    fun plausibleButtonSize() {
        assertTrue(RuleEngine.isPlausibleButton(200, 60, 1080f, 2400f))
        // 宽度超过屏宽 55%：信息流里整行的「关闭广告」
        assertFalse(RuleEngine.isPlausibleButton(1000, 60, 1080f, 2400f))
        // 高度超过屏高 12%：整块可点击容器
        assertFalse(RuleEngine.isPlausibleButton(200, 400, 1080f, 2400f))
        assertFalse(RuleEngine.isPlausibleButton(0, 0, 1080f, 2400f))
    }

    // ---------- 控件 id / Activity 类名通道 ----------

    @Test
    fun idChannels() {
        assertTrue(RuleEngine.isSkipId("com.example:id/skip_btn"))
        assertTrue(RuleEngine.isSkipId("skip"))
        assertTrue(RuleEngine.isCloseId("com.example:id/close_icon"))
        assertTrue(RuleEngine.isCloseId("com.example:id/dismiss"))
        assertFalse(RuleEngine.isSkipId("com.example:id/next"))
        assertFalse(RuleEngine.isSkipId(null))
        assertFalse(RuleEngine.isCloseId(null))
    }

    @Test
    fun adActivityPrefixes() {
        assertTrue(RuleEngine.isAdActivity(
            "com.bytedance.sdk.openadsdk.activity.TTFullScreenExpressVideoActivity"))
        assertTrue(RuleEngine.isAdActivity("com.qq.e.ads.PortraitADActivity"))
        // 这条挡住一类最危险的误判：把宿主应用的主 Activity 当成广告页按返回
        assertFalse(RuleEngine.isAdActivity("com.tencent.mobileqq.activity.SplashActivity"))
        assertFalse(RuleEngine.isAdActivity("com.tencent.mm.ui.LauncherUI"))
    }

    @Test
    fun excludedText() {
        assertTrue(RuleEngine.isExcludedText("跳过片头"))
        assertTrue(RuleEngine.isExcludedText("Skip tutorial"))
        assertFalse(RuleEngine.isExcludedText("跳过"))
    }

    /**
     * 0.9.19 回归：黑名单里必须是「秒后自动」而不是「秒后」。
     *
     * 写成「秒后」会把「3秒后关闭」「5秒后跳过」这类真按钮一起误杀，
     * 而它们是开屏倒计时最常见的形式之一。这个坑 0.9.11 被单测抓到过，
     * 这里单独钉一条，避免将来"优化正则"时又被合并回去。
     */
    @Test
    fun secondsBeforeCloseIsNotExcluded() {
        assertTrue(RuleEngine.isSkipText("3秒后关闭"))
        assertTrue(RuleEngine.isSkipText("5秒后跳过"))
        // 而提示语必须仍然被挡住
        assertFalse(RuleEngine.isSkipText("5秒后自动跳过"))
        assertTrue(RuleEngine.isExcludedText("5秒后自动跳过"))
    }
}
