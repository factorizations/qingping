package com.qingping

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 图标填充批次：每个 16ms 帧补几个应用图标 */
private const val ICON_BATCH = 3

/**
 * 主界面（0.9 重设计）。
 *
 * 视觉层级：Hero（品牌渐变，状态 + 今日/累计）→ 近 7 天趋势 → 按应用统计
 * → 规则开关 → 诊断 → 说明。首屏先回答"现在拦没拦"和"拦了多少"，
 * 配置项一律下沉，避免同类工具常见的"满屏开关、看不到结果"。
 */
class MainActivity : Activity() {

    private lateinit var ring: SpinnerRingView
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var grantBtn: TextView
    private lateinit var numToday: TextView
    private lateinit var numTotal: TextView
    private lateinit var bars: MiniBarsView
    private lateinit var trendCaption: TextView
    private lateinit var appList: LinearLayout
    private lateinit var emptyBox: LinearLayout

    /** 列表数据签名，避免每次 onResume 都重建列表造成闪烁 */
    private var listSig = ""

    /** 下方卡片是否已建好。首帧之前 onResume 就会触发 refresh，此时控件还不存在 */
    private var uiReady = false

    /** 首帧之后建卡任务（0.9.21）：onDestroy 时要撤掉，避免 Activity 销毁后
     *  回调再往已脱离窗口的 View 树里加控件。 */
    private val buildCardsRunnable = Runnable { buildCards() }

    /** ScrollView 根（建卡任务挂在它上面，需要在 onDestroy 撤回调） */
    private lateinit var scrollView: ScrollView

    // 应用图标与名称缓存。getApplicationIcon / getApplicationInfo 都是跨进程调用，
    // 列表里每个应用各来一次，在重建列表时会明显顶手；缓存后只有首次需要付这个成本。
    private val iconCache = HashMap<String, Drawable>()
    private val labelCache = HashMap<String, String>()

    /** 待逐个填充图标的行。图标解码分批做，避免一次性卡住主线程。 */
    private val iconQueue = ArrayList<Pair<ImageView, String>>()
    private val iconHandler = Handler(Looper.getMainLooper())

    /** 电池优化豁免状态（"运行保障"卡里那行） */
    private var batteryState: TextView? = null
    private var batterySub: TextView? = null

    /** 「管理免拦截应用」按钮：返回本页时要按名单大小更新计数 */
    private var exemptBtn: TextView? = null

    /** 诊断卡里的「最近动作」列表 */
    private var recentBox: LinearLayout? = null
    private var iconPumpPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.init(this)
        AppPrefs.init(this)
        StatsStore.init(this)
        Ui.applySystemBars(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Ui.BG)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        scrollView = scroll
        // 左右 20dp：iOS 的分组列表用的是 16~20，卡片贴边太近会显得挤。
        //
        // 关键：状态栏让位放在 ScrollView 的 paddingTop 上，而不是内容根布局上。
        // 之前加在 root 上是错的——padding 属于滚动内容，一滚就跟着走，
        // 卡片会钻到状态栏底下和系统时间叠在一起（0.9.12 实机截图确认过）。
        // ScrollView 的 padding 是固定的，配合 clipToPadding=false 还能让内容
        // 从半透明状态栏下面自然滑过。
        scroll.setPadding(0, statusBarHeight() + Ui.dp(this, Ui.Space.M), 0, 0)
        scroll.clipToPadding = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, Ui.Space.XL), 0,
                Ui.dp(this@MainActivity, Ui.Space.XL), navBarHeight() + Ui.dp(this@MainActivity, Ui.Space.XXL))
        }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 顶部 Hero 先建好、先上屏，用户在窗口动画期间就能看到内容和数字；
        // 下面的卡片（几十个控件 + 若干跨进程查询）挪到首帧之后再加，
        // 冷启动因此不会出现"点了图标、白屏两秒"的观感。
        root.addView(buildHero(), matchWrap(Ui.dp(this, Ui.Space.M)))
        setContentView(scroll)

        scroll.post(buildCardsRunnable)
        requestNotificationPermissionIfNeeded()
    }

    /** 首帧之后把下面几张卡片加进来（0.9.21 从 onCreate 的匿名 lambda 提出来，
     *  便于 onDestroy 撤回调） */
    private fun buildCards() {
        val root = (scrollView.getChildAt(0) as? LinearLayout) ?: return
        root.addView(buildTrendCard(), matchWrap(Ui.dp(this, Ui.Space.M)))
        root.addView(buildAppCard(), matchWrap(Ui.dp(this, Ui.Space.M)))
        root.addView(buildRuleCard(), matchWrap(Ui.dp(this, Ui.Space.M)))
        root.addView(buildDiagCard(), matchWrap(Ui.dp(this, Ui.Space.M)))
        root.addView(buildAboutCard(), matchWrap(0))
        uiReady = true
        listSig = ""
        refresh()
    }

    private fun dp(v: Float): Int = Ui.dp(this, v)

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24f)
    }

    private fun navBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun matchWrap(bottomMargin: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).also { it.bottomMargin = bottomMargin }

    // ================= Hero =================

    /**
     * 顶部主卡（0.9.13 第三次重做）。
     *
     * 上一版在深色下铺了整块青绿渐变，实际上很"应用模板"——大面积饱和色
     * 压在近黑背景上，眼睛不知道该看哪。这一版分成两套逻辑：
     *
     * - **深色**：卡片用比背景亮一档的表面色，左上角一团品牌色的柔和径向光晕
     *   （不是硬边圆形，是渐变到透明），数字本身用品牌色当视觉焦点。
     *   这是 iOS 深色模式下"彩色卡变深色卡 + 内容色"的做法。
     * - **浅色**：保留品牌渐变，因为浅底上彩色卡是加分项，不会压眼睛。
     *
     * 两套的排版完全一致，只是着色不同，所以维护成本不高。
     */
    /**
     * 顶部主卡（0.9.18：按 MIUI / HyperOS 系统应用的做法重做）。
     *
     * 之前这版用了渐变底 + 光晕 + 46sp 大数字，是"设计感"路线；
     * 但系统应用的观感恰恰相反——**纯色卡、克制的字号、靠分组和留白说话**。
     * 所以这次：
     *
     * - 去掉渐变和光晕，卡片就是一张干净的表面色；
     * - 数字 46 → 34sp（系统应用的统计数字一般在 30~36 之间）；
     * - 状态区和数字区之间补一条缩进分割线，这是 MIUI 统计卡的标准结构。
     */
    private fun buildHero(): FrameLayout {
        val night = Ui.night
        val hero = FrameLayout(this).apply {
            background = Ui.cardBg(this@MainActivity)
            clipToOutline = true
            Ui.liftCard(this, this@MainActivity)
        }

        val titleColor = Ui.TEXT
        val subColor = Ui.TEXT_2
        val numColor = if (night) Ui.BRAND else Ui.BRAND_DEEP
        val labelColor = Ui.TEXT_3

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(Ui.Space.XL), dp(Ui.Space.XL), dp(Ui.Space.XL), dp(Ui.Space.XL))
        }
        hero.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // --- 品牌行 ---
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandRow.addView(Ui.text(this, "清屏", 20f, titleColor, bold = true))
        brandRow.addView(LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        brandRow.addView(Ui.text(this, "v" + versionName(), 11f, labelColor).apply {
            letterSpacing = 0.02f
        })
        col.addView(brandRow)

        // --- 状态行 ---
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(Ui.Space.XL), 0, dp(Ui.Space.S))
        }
        ring = SpinnerRingView(this)
        statusRow.addView(ring)
        val sTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(Ui.Space.L), 0, dp(Ui.Space.S), 0)
        }
        statusTitle = Ui.text(this, "", 17f, titleColor, bold = true)
        statusSub = Ui.text(this, "", 12f, subColor)
        sTexts.addView(statusTitle)
        sTexts.addView(statusSub, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(Ui.Space.XS) })
        statusRow.addView(sTexts)
        col.addView(statusRow)

        // --- 数字行：上方一条缩进分割线，这是 MIUI 统计卡的标准结构 ---
        col.addView(Ui.insetDivider(this, 0f), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)
        ).also { it.topMargin = dp(Ui.Space.M) })

        val nums = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(Ui.Space.L), 0, 0)
        }
        numToday = Ui.bigNumber(this, "0", 34f, numColor)
        numTotal = Ui.bigNumber(this, "0", 34f, numColor)
        nums.addView(numColumn(numToday, "今日拦截", labelColor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nums.addView(numColumn(numTotal, "累计拦截", labelColor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
            it.leftMargin = dp(Ui.Space.XL)
        })
        col.addView(nums)

        // --- 授权按钮（未授权时出现）---
        grantBtn = Ui.primaryButton(this, "前往无障碍设置", {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }).apply {
            visibility = View.GONE
        }
        col.addView(grantBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(Ui.Space.XL) })

        return hero
    }

    /** 数字 + 标签的竖排单元。标签退到 11sp，让数字独占视觉重量 */
    private fun numColumn(num: TextView, label: String, labelColor: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(num)
            addView(Ui.text(this@MainActivity, label, 11f, labelColor).apply {
                setPadding(0, dp(Ui.Space.XS), 0, 0)
                letterSpacing = 0.02f
            })
        }

    // ================= 趋势 =================

    private fun buildTrendCard(): LinearLayout {
        val card = Ui.card(this)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(Ui.sectionTitle(this, "最近 7 天"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        trendCaption = Ui.text(this, "", 12f, Ui.TEXT_2)
        head.addView(trendCaption)
        card.addView(head)

        bars = MiniBarsView(this)
        card.addView(bars, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(104f)
        ).also { it.topMargin = dp(Ui.Space.L) })
        return card
    }

    // ================= 按应用统计 =================

    private fun buildAppCard(): LinearLayout {
        // 分组标题在卡外，与「拦截规则」「应用名单」保持一致
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(Ui.groupTitle(this, "按应用统计"))
        val card = Ui.card(this)

        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(26f), 0, dp(22f))
        }
        emptyBox.addView(Ui.iconCircle(this, Ui.BRAND_SOFT, 56f))
        emptyBox.addView(Ui.text(this, "还没有拦截记录", 14f, Ui.TEXT_2, bold = true).apply {
            setPadding(0, dp(Ui.Space.M), 0, 0)
        })
        emptyBox.addView(Ui.hint(this, "打开一个带开屏广告的应用，回来看这里").apply {
            setPadding(0, dp(Ui.Space.XS), 0, 0)
        })
        card.addView(emptyBox)

        appList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(appList)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14f), 0, 0)
        }
        actions.addView(Ui.neutralButton(this, "导出统计", Ui.TEXT_2) { exportStats() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { it.rightMargin = dp(Ui.Space.XS) })
        actions.addView(Ui.neutralButton(this, "清空记录", Ui.DANGER) { confirmClear() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { it.leftMargin = dp(Ui.Space.XS) })
        card.addView(actions)
        wrap.addView(card)
        return wrap
    }

    private fun appRow(pm: PackageManager, s: AppStat, maxTotal: Int): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(11f), 0, dp(9f))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val icon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            // 图标裁成圆角：clipToOutline 需要 background 提供 outline，
            // 只设 clipToOutline 而不给 background 是不生效的（0.9.12 的遗漏）。
            // 背景用全透明圆角矩形，只为提供轮廓，不参与绘制。
            background = Ui.round(this@MainActivity, Color.TRANSPARENT, 10f)
            clipToOutline = true
        }
        attachIcon(icon, s.pkg)
        row.addView(icon, LinearLayout.LayoutParams(dp(38f), dp(38f)))

        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12f), 0, dp(10f), 0)
        }
        val name = appLabel(pm, s.pkg)
        mid.addView(Ui.text(this, name, 15f, Ui.TEXT, bold = true))
        val ruleDesc = s.rules.entries.sortedByDescending { it.value }
            .joinToString(" · ") { (k, v) -> ruleName(k) + " " + v }
        // 规则分布后面挂上"最近一次"，一眼看出这个应用最近是不是还在被拦
        val last = ago(s.lastAt)
        val sub = when {
            last.isEmpty() -> ruleDesc
            ruleDesc.isEmpty() -> "最近 " + last
            else -> ruleDesc + " · 最近 " + last
        }
        if (sub.isNotEmpty()) {
            mid.addView(Ui.text(this, sub, 11f, Ui.TEXT_3).apply {
                setPadding(0, dp(Ui.Space.XS), 0, 0)
            })
        }
        row.addView(mid)

        row.addView(Ui.badge(this, s.total.toString(), Ui.BRAND_DEEP, Ui.BRAND_SOFT))
        wrap.addView(row)

        // 占比条：与名称左对齐，只做相对大小的视觉提示。
        // 0.9.12：改成 4dp 圆角胶囊、底色比卡片浅一档，按下时不显眼、不喧哗。
        val ratio = if (maxTotal <= 0) 0f else (s.total.toFloat() / maxTotal).coerceIn(0.04f, 1f)
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipToOutline = true
            background = Ui.round(this@MainActivity, Ui.CARD_DEEP, 3f)
        }
        track.addView(View(this).apply {
            background = Ui.round(this@MainActivity, Ui.BRAND, 3f)
        }, LinearLayout.LayoutParams(0, dp(4f), ratio))
        if (ratio < 1f) {
            track.addView(View(this), LinearLayout.LayoutParams(0, dp(4f), 1f - ratio))
        }
        wrap.addView(track, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4f)
        ).also {
            it.topMargin = dp(Ui.Space.S)
            it.leftMargin = dp(50f)
            it.rightMargin = dp(4f)
        })
        return wrap
    }

    private fun ruleName(id: String) = when (id) {
        "skip" -> "开屏"
        "close" -> "关闭"
        "jump" -> "返回"
        else -> id
    }

    // ================= 规则 =================

    /**
     * 拦截规则卡（0.9.12 重做）。
     *
     * 参照 iOS「设置」的分组列表：一个开关一行，左边标题 + 解释两行，右边开关；
     * 行与行之间用缩进分割线（从文字左边缘开始，不对齐到卡片边缘），
     * 按钮统一沉到底部、用中性底色，不再每个操作都染成品牌色——
     * 一屏全是青绿色块的时候，用户反而找不到重点。
     */
    private fun buildRuleCard(): LinearLayout {
        // 分组标题在卡外（MIUI 设置页的做法），所以这里返回的是「标题 + 卡片 + 标题 + 卡片」的容器
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(Ui.groupTitle(this, "拦截规则"))

        val card = Ui.card(this)

        card.addView(switchItem(
            "开屏广告自动跳过",
            "仅应用切前台后 10 秒内识别，跳过片头等控件不会误触",
            AppPrefs.splashSkipEnabled
        ) { AppPrefs.splashSkipEnabled = it })
        card.addView(Ui.insetDivider(this, 0f))
        card.addView(switchItem(
            "广告 SDK 全屏页自动关闭",
            "穿山甲 / 优量汇 / AdMob 等约 20 家广告页",
            AppPrefs.adActivityEnabled
        ) { AppPrefs.adActivityEnabled = it })
        card.addView(Ui.insetDivider(this, 0f))
        card.addView(switchItem(
            "误触跳转自动返回",
            "开屏时被广告弹到名单内的电商 / 应用商店会立刻返回；自己打开这些应用不受影响",
            AppPrefs.autoBackEnabled
        ) { AppPrefs.autoBackEnabled = it })
        card.addView(Ui.insetDivider(this, 0f))
        card.addView(switchItem(
            "图片广告盲点兜底",
            "整页只有一张图、无障碍读不到文字时点屏幕右上角。判定严格，仅在图片广告页生效",
            AppPrefs.blindTapEnabled
        ) { AppPrefs.blindTapEnabled = it })

        wrap.addView(card)

        // ---- 应用名单：独立一张卡 ----
        wrap.addView(Ui.groupTitle(this, "应用名单").apply {
            setPadding(dp(Ui.Space.S), dp(Ui.Space.XL), 0, dp(Ui.Space.S))
        })
        val card2 = Ui.card(this)
        card2.addView(Ui.caption(this,
            "免拦截 = 这个应用里清屏完全不动手，连界面都不扫描。适合界面本身带右上角关闭角标、容易被当成开屏广告的对象（例如 QQ 转发图片）。"))

        card2.addView(Ui.neutralButton(this, "跳转返回名单", Ui.TEXT) {
            startActivity(Intent(this, AppPickerActivity::class.java)
                .putExtra(AppPickerActivity.EXTRA_MODE, AppPickerActivity.MODE_JUMP))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(Ui.Space.M) })

        // 两个名单共用同一个编辑页，按钮上带计数，用户不用点进去才知道豁免了谁
        val exempt = Ui.neutralButton(this, exemptLabel(), Ui.TEXT) {
            startActivity(Intent(this, AppPickerActivity::class.java)
                .putExtra(AppPickerActivity.EXTRA_MODE, AppPickerActivity.MODE_EXEMPT))
        }
        exemptBtn = exempt
        card2.addView(exempt, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(Ui.Space.S) })
        wrap.addView(card2)
        return wrap
    }

    private fun exemptLabel(): String {
        val n = AppPrefs.exemptPkgs.size
        return if (n == 0) "管理免拦截应用" else "管理免拦截应用（" + n + "）"
    }

    private fun switchItem(label: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(Ui.Space.L), 0, dp(2f))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, 0, dp(Ui.Space.M), 0)
        }
        texts.addView(Ui.text(this, label, 15f, Ui.TEXT))
        texts.addView(Ui.text(this, sub, 12f, Ui.TEXT_3).apply {
            setPadding(0, dp(Ui.Space.XS), 0, 0)
            setLineSpacing(dp(2f).toFloat(), 1f)
        })
        row.addView(texts)
        row.addView(ToggleView(this, checked, onChange))
        return row
    }

    // ================= 诊断 =================

    private fun buildDiagCard(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(Ui.groupTitle(this, "最近动作"))
        val card = Ui.card(this)
        card.addView(Ui.caption(this,
            "清屏每次动手（跳过 / 关广告页 / 误触返回）都记一条，不用打开任何开关。被误拦、被莫名其妙点了一下时，先看这里。").apply {
            setPadding(0, 0, 0, 0)
            setLineSpacing(dp(2f).toFloat(), 1f)
        })
        recentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(recentBox!!)
        card.addView(Ui.neutralButton(this, "查看全部 / 复制", Ui.TEXT) { showActions() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(Ui.Space.M) })

        // 第二个分组：用留白分组，不用横线。iOS 里同一张卡里两个分组之间
        // 也是靠间距，而不是画一条线把卡片切开。
        card.addView(Ui.text(this, "界面快照", 13f, Ui.TEXT_2).apply {
            typeface = Ui.medium()
            letterSpacing = 0.02f
            setPadding(0, dp(Ui.Space.XXL), 0, 0)
        })
        card.addView(Ui.caption(this,
            "更深一层的排查：某个应用没跳过时打开下面的开关，复现一次广告，再回来看整棵界面树。").apply {
            setPadding(0, dp(Ui.Space.S), 0, 0)
        })
        card.addView(switchItem(
            "记录界面快照",
            "仅存本机，最多 12 条，不含个人内容",
            AppPrefs.diagnosticsEnabled
        ) { AppPrefs.diagnosticsEnabled = it })

        card.addView(Ui.neutralButton(this, "查看界面快照", Ui.TEXT) { showDiag() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(Ui.Space.M) })
        wrap.addView(card)
        return wrap
    }

    // ---------- 最近动作 ----------

    /** 最近 5 条直接摊在卡片里，不用点开对话框 */
    private fun refreshRecentActions() {
        val box = recentBox ?: return
        box.removeAllViews()
        val acts = try { StatsStore.actionSnapshot() } catch (_: Throwable) { emptyList<ActionEntry>() }
        if (acts.isEmpty()) {
            box.addView(Ui.caption(this, "还没有动作记录").apply {
                setPadding(0, dp(10f), 0, 0)
            })
            return
        }
        val pm = packageManager
        for (a in acts.take(5)) {
            // 时间单独一列、等宽对齐，看起来像日志而不像一句话
            val lineRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(Ui.Space.S), 0, 0)
            }
            lineRow.addView(Ui.text(this, formatActionTime(a.at), 11f, Ui.TEXT_3).apply {
                typeface = Ui.numberFace()
                fontFeatureSettings = "tnum"
            }, LinearLayout.LayoutParams(dp(58f), ViewGroup.LayoutParams.WRAP_CONTENT))
            val body = appLabel(pm, a.pkg) + "  " + ruleName(a.rule) + " " +
                actionDetail(a) + " · " + actionResult(a.result)
            lineRow.addView(Ui.text(this, body, 12f, Ui.TEXT_2).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(lineRow)
        }
    }

    private fun showActions() {
        val acts = try { StatsStore.actionSnapshot() } catch (_: Throwable) { emptyList<ActionEntry>() }
        if (acts.isEmpty()) {
            AlertDialog.Builder(this, R.style.QpDialog)
                .setTitle("最近动作")
                .setMessage("还没有动作记录。\n\n清屏跳过广告、关闭广告页或拦截误触跳转时，会在这里留下一条记录。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val pm = packageManager
        val text = buildString {
            append("清屏最近动作（" + acts.size + " 条）\n")
            for (a in acts) {
                append(formatActionTime(a.at)).append("  ")
                    .append(appLabel(pm, a.pkg)).append("  ")
                    .append(ruleName(a.rule)).append(' ')
                    .append(actionDetail(a)).append(' ')
                    .append(actionResult(a.result)).append('\n')
            }
        }
        AlertDialog.Builder(this, R.style.QpDialog)
            .setTitle("最近动作")
            .setMessage(if (text.length > 8000) text.substring(0, 8000) + "\n…（已截断）" else text)
            .setPositiveButton("复制") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("QingPing actions", text))
                Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("清空记录") { _, _ ->
                StatsStore.clearActions()
                refreshRecentActions()
                Toast.makeText(this, "已清空动作记录", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun actionDetail(a: ActionEntry): String = when (a.rule) {
        "skip" -> "「" + a.detail + "」"
        "close" -> a.detail.substringAfterLast('.')
        "jump" -> "来自 " + a.detail
        else -> a.detail
    }

    private fun actionResult(r: String): String = when (r) {
        "click" -> "已点击"
        "success" -> "已生效"
        "giveup" -> "无效果"
        "close" -> "已关闭"
        "jump" -> "已返回"
        else -> r
    }

    /** 动作时间：今天只给时分秒，跨天补日期 */
    private fun formatActionTime(at: Long): String {
        if (at <= 0L) return "--:--"
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val day = dayFmt.format(Date(at))
        return if (day == dayFmt.format(Date())) {
            SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(at))
        } else {
            SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(at))
        }
    }

    /** 统计行用的相对时间 */
    private fun ago(at: Long): String {
        if (at <= 0L) return ""
        val diff = System.currentTimeMillis() - at
        return when {
            diff < 60_000L -> "刚刚"
            diff < 3_600_000L -> (diff / 60_000L).toString() + " 分钟前"
            diff < 86_400_000L -> (diff / 3_600_000L).toString() + " 小时前"
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(at))
        }
    }

    // ================= 说明 =================

    private fun buildAboutCard(): LinearLayout {
        val card = Ui.card(this)
        card.addView(Ui.sectionTitle(this, "运行保障"))
        val lines = listOf(
            "无障碍服务由系统绑定，开机后自动恢复；被 ROM 清理时会发通知提醒",
            "建议在澎湃 OS 里把省电策略设为无限制，并在最近任务中锁定清屏",
            "统计记录的是拦截动作已执行，不代表广告必然关闭",
            "全程离线运行，不上传任何数据"
        )
        for (t in lines) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(Ui.Space.M), 0, 0)
            }
            // 项目符号改成 4dp 的小圆点，颜色降到 TEXT_3：这类说明是"注脚"，
            // 不该用品牌色去强调——一屏里强调色超过两处就等于没有强调。
            r.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Ui.TEXT_3)
                }
            }, LinearLayout.LayoutParams(dp(4f), dp(4f)).also {
                it.gravity = Gravity.TOP
                it.topMargin = dp(6f)
            })
            r.addView(Ui.caption(this, t).apply {
                setPadding(dp(Ui.Space.M), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            card.addView(r)
        }
        card.addView(buildBatteryRow())
        card.addView(Ui.neutralButton(this, "查看详细说明与系统设置指引", Ui.TEXT) { showGuidance() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(Ui.Space.XL) })
        return card
    }

    /**
     * 电池优化豁免那一行。
     *
     * 无障碍服务本身由系统绑定、开机自恢复，但 HyperOS 的省电策略仍可能把整个
     * 进程冻结，表现就是"用着好好的，过一会儿不拦了"。系统不会替应用主动申请
     * 豁免，只能由用户在这里点一下——所以把它摆在界面上，而不是只写进说明文字。
     */
    private fun buildBatteryRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(Ui.Space.M), dp(Ui.Space.M), dp(Ui.Space.M), dp(Ui.Space.M))
            isClickable = true
            background = Ui.ripple(this@MainActivity, Ui.CARD_SOFT, Ui.Radius.INNER)
            setOnClickListener { requestIgnoreBattery() }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(Ui.text(this, "电池优化豁免", 14f, Ui.TEXT))
        batterySub = Ui.text(this, "", 11f, Ui.TEXT_3).apply {
            setPadding(0, dp(Ui.Space.XS), 0, 0)
        }
        col.addView(batterySub)
        row.addView(col)

        batteryState = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = Ui.medium()
            minWidth = dp(52f)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }
        row.addView(batteryState)
        // 顶部留白用 padding 撑，外面再包一层才能和上面的说明列表分开
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(Ui.Space.L), 0, 0)
            addView(row)
        }
    }

    private fun isIgnoringBattery(): Boolean = try {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (_: Throwable) {
        false
    }

    private fun requestIgnoreBattery() {
        if (isIgnoringBattery()) {
            Toast.makeText(this, "已经豁免，无需再设置", Toast.LENGTH_SHORT).show()
            return
        }
        // 先走系统专用的豁免弹窗；部分 ROM 删掉了这个入口，再退回设置列表
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
            return
        } catch (_: Throwable) {
            // 忽略，走下面的兜底
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Throwable) {
            Toast.makeText(this, "请在系统设置的电池选项里手动允许清屏后台运行", Toast.LENGTH_LONG).show()
        }
    }

    // ================= 刷新 =================

    override fun onResume() {
        super.onResume()
        AdAccessibilityService.paused = true
        refresh()
    }

    override fun onPause() {
        super.onPause()
        AdAccessibilityService.paused = false
        ring.stop()
    }

    private fun refresh() {
        if (!uiReady) return
        val enabled = NotificationHelper.isServiceEnabledInSettings(this)
        val running = AdAccessibilityService.running

        ring.running = running
        when {
            running -> {
                statusTitle.text = "拦截引擎运行中"
                statusSub.text = "正在监听开屏广告与误触跳转"
                grantBtn.visibility = View.GONE
            }
            enabled -> {
                statusTitle.text = "等待系统启动服务"
                statusSub.text = "无障碍已授权，回到本页稍候即可确认"
                grantBtn.visibility = View.GONE
            }
            else -> {
                // 之前授权过、现在却查不到 —— 多半是系统在应用更新或
                // 清理后台时收回了权限，这跟"从没开过"是两回事，分开提示。
                val lost = AppPrefs.serviceEverEnabled
                statusTitle.text = if (lost) "无障碍授权已失效" else "尚未授权无障碍"
                statusSub.text = if (lost) "系统可能在更新或清理后台后回收，点下方重新开启" else "这是拦截功能的唯一前提"
                grantBtn.text = if (lost) "重新开启无障碍" else "前往无障碍设置"
                grantBtn.visibility = View.VISIBLE
            }
        }

        animateNumber(numToday, StatsStore.totalToday())
        animateNumber(numTotal, StatsStore.totalAll())

        val days = try { StatsStore.dailyTotals(7) } catch (_: Throwable) { emptyList<Int>() }
        val labels = try { StatsStore.dailyLabels(7) } catch (_: Throwable) { emptyList<String>() }
        bars.setData(days, labels)
        val weekSum = days.sum()
        trendCaption.text = if (weekSum > 0) "共 $weekSum 次" else ""

        val ignore = isIgnoringBattery()
        batteryState?.let {
            it.text = if (ignore) "已豁免" else "未豁免"
            it.setTextColor(if (ignore) Ui.BRAND_DEEP else Ui.WARN)
            it.background = Ui.pill(this, if (ignore) Ui.BRAND_SOFT else Ui.WARN_SOFT)
        }
        batterySub?.text = if (ignore) {
            "系统不会因省电策略冻结清屏"
        } else {
            "点此允许后台运行，降低被清理后失效的概率"
        }

        // 从名单页返回：按钮上的计数要跟着变（规则卡只建一次，不重建）
        exemptBtn?.text = exemptLabel()

        // 最近动作是"这一下是谁干的"的直接证据，每次回前台都刷新
        refreshRecentActions()

        val rows = StatsStore.snapshot()
        val sig = rows.joinToString("|") { it.pkg + ":" + it.total + ":" + it.rules }
        if (sig == listSig) return
        listSig = sig

        appList.removeAllViews()
        iconQueue.clear()
        if (rows.isEmpty()) {
            emptyBox.visibility = View.VISIBLE
            return
        }
        emptyBox.visibility = View.GONE
        val maxTotal = rows.maxOf { it.total }
        val pm = packageManager
        val shown = rows.take(8)
        for ((i, s) in shown.withIndex()) {
            appList.addView(appRow(pm, s, maxTotal))
            if (i < shown.size - 1) appList.addView(Ui.divider(this))
        }
    }

    /**
     * 图标分批填充。
     *
     * 原来 appRow 里直接 getApplicationIcon()：列表 8 行就是 8 次同步跨进程调用 +
     * 8 次 PNG 解码，全压在主线程，onResume 一进来就能感觉到顿一下。现在先挂占位图，
     * 每 16ms 补 3 个，用户几乎看不到差异，主线程却不用再一次性扛完。
     */
    private fun attachIcon(iv: ImageView, pkg: String) {
        val cached = iconCache[pkg]
        if (cached != null) {
            iv.setImageDrawable(cached)
            return
        }
        iv.setImageResource(R.drawable.ic_app)
        iconQueue.add(iv to pkg)
        if (!iconPumpPending) {
            iconPumpPending = true
            iconHandler.postDelayed(iconPump, 16L)
        }
    }

    // 显式标注类型：这个 Runnable 在自己的 run() 里重新 post 自己，
    // 不写类型的话 Kotlin 会卡在递归推断上（Type checking has run into a recursive problem）。
    private val iconPump: Runnable = object : Runnable {
        override fun run() {
            iconPumpPending = false
            val pm = packageManager
            var n = 0
            while (iconQueue.isNotEmpty() && n < ICON_BATCH) {
                val (iv, pkg) = iconQueue.removeAt(0)
                var d = iconCache[pkg]
                if (d == null) {
                    d = try {
                        pm.getApplicationIcon(pkg)
                    } catch (_: Throwable) {
                        null
                    }
                    if (d != null) iconCache[pkg] = d
                }
                if (d != null) iv.setImageDrawable(d)
                n++
            }
            if (iconQueue.isNotEmpty()) {
                iconPumpPending = true
                iconHandler.postDelayed(iconPump, 16L)
            }
        }
    }

    private fun appLabel(pm: PackageManager, pkg: String): String {
        labelCache[pkg]?.let { return it }
        val n = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            pkg
        }
        labelCache[pkg] = n
        return n
    }

    override fun onDestroy() {
        iconHandler.removeCallbacks(iconPump)
        iconQueue.clear()
        // 0.9.21：撤掉首帧建卡任务，并把还在跑的数字动画停掉——
        // 旧实现 Activity 销毁后回调仍可能往已脱离窗口的 View 树里加控件，
        // 或者 ValueAnimator 继续写已销毁的 TextView。
        if (::scrollView.isInitialized) scrollView.removeCallbacks(buildCardsRunnable)
        if (::numToday.isInitialized) (numToday.tag as? ValueAnimator)?.cancel()?.also { numToday.tag = null }
        if (::numTotal.isInitialized) (numTotal.tag as? ValueAnimator)?.cancel()?.also { numTotal.tag = null }
        super.onDestroy()
    }

    /** 数字滚动，避免刷新时数字硬跳 */
    /**
     * 数字滚动动画。
     *
     * 0.9.19：先取消上一轮的动画、并记住引用。
     * 旧实现每次都 new 一个 ValueAnimator 直接 start——refresh() 在 onResume、
     * 滚动完成、清空统计时都会调，480ms 内来第二次就有两个 animator 抢着写同一个
     * TextView.text，数字来回跳；而且动画没绑生命周期，onDestroy 之后还会继续跑。
     * 同项目的 ToggleView.animateTo 早就做了 cancel()，这里之前漏了。
     */
    private fun animateNumber(tv: TextView, to: Int) {
        (tv.tag as? ValueAnimator)?.cancel()
        val from = (tv.tag as? Int) ?: 0
        if (from == to) {
            tv.tag = to
            tv.text = to.toString()
            return
        }
        val a = ValueAnimator.ofInt(from, to).apply {
            duration = 480L
            interpolator = DecelerateInterpolator()
            addUpdateListener { tv.text = (it.animatedValue as Int).toString() }
        }
        tv.tag = a
        a.start()
        // 结束后把 tag 换回数值，下次据此取起点
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (tv.tag === a) tv.tag = to
            }
        })
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    // ================= 交互 =================

    private fun confirmClear() {
        AlertDialog.Builder(this, R.style.QpDialog)
            .setTitle("清空统计")
            .setMessage("将删除所有本地拦截记录，确定吗？")
            .setPositiveButton("清空") { _, _ ->
                StatsStore.clear()
                listSig = ""
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportStats() {
        val rows = StatsStore.snapshot()
        val text = buildString {
            append("清屏拦截统计 ")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date()))
            append("\n")
            append("累计 ").append(StatsStore.totalAll())
            append(" · 今日 ").append(StatsStore.totalToday()).append("\n\n")
            for (s in rows) {
                append(s.pkg).append(" total=").append(s.total)
                append(" today=").append(s.today).append(" rules=").append(s.rules).append("\n")
            }
        }
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("QingPing stats", text))
        Toast.makeText(this, "统计已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun showDiag() {
        val rows = StatsStore.diagSnapshot()
        if (rows.isEmpty()) {
            AlertDialog.Builder(this, R.style.QpDialog)
                .setTitle("界面快照")
                .setMessage("还没有快照。\n\n先打开「记录界面快照」开关，然后打开那个没跳过广告的应用，等广告出现几秒，再回到这里查看。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val text = buildString {
            for (d in rows) {
                append("=== ").append(fmt.format(Date(d.at))).append("  ").append(d.pkg)
                append("  (").append(d.reason).append(")\n")
                for (n in d.nodes) append(n).append("\n")
                append("\n")
            }
        }
        AlertDialog.Builder(this, R.style.QpDialog)
            .setTitle("最近界面快照")
            .setMessage(if (text.length > 8000) text.substring(0, 8000) + "\n…（已截断）" else text)
            .setPositiveButton("复制") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("QingPing diag", text))
                Toast.makeText(this, "已复制，可直接反馈给开发者", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("清空快照") { _, _ ->
                StatsStore.clearDiag()
                Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showGuidance() {
        AlertDialog.Builder(this, R.style.QpDialog)
            .setTitle("运行保障与限制")
            .setMessage(
                "【为什么需要无障碍权限】\n" +
                "清屏通过无障碍服务读取屏幕控件并模拟点击，这是无 Root 环境下拦截开屏广告的唯一可行方案。\n\n" +
                "【开机自动运行】\n" +
                "服务在系统设置中启用后由系统绑定，开机自动恢复。若被 ROM 清理，会尝试发通知提醒。\n\n" +
                "【小米/澎湃 OS 建议】\n" +
                "1. 应用信息 > 省电策略：无限制\n" +
                "2. 自启动权限：允许\n" +
                "3. 最近任务中锁定清屏卡片\n" +
                "4. 神隐模式/省电优化中关闭限制\n\n" +
                "【能力边界】\n" +
                "1. 纯图片/自绘广告无法识别\n" +
                "2. 信息流/横幅广告不做处理，避免误点\n" +
                "3. 点击成功不等于广告必然关闭\n" +
                "4. 无 Root 无法阻止广告加载\n" +
                "5. 通知权限不影响拦截，只影响掉线提醒"
            )
            .setPositiveButton("打开应用信息") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("知道了", null)
            .show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
