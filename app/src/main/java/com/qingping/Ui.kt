package com.qingping

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 设计系统（0.9 起）：颜色 / 尺寸 / 字体 / 组件工厂。
 *
 * 原则：
 * 1) 零第三方依赖，全部用 android.graphics 与原生 View 拼装；
 * 2) 深浅色双主题，跟随系统 uiMode，不做应用内切换（少一处状态，少一处出错）；
 * 3) 颜色一律走这里的语义化命名，界面上不出现散落的色值常量；
 * 4) 品牌色取青绿，与「清屏」的清爽感对位，也避开蓝色系工具类 App 的雷同。
 */
object Ui {

    /** 是否深色主题，由 [init] 在 Activity.onCreate 里刷新 */
    @Volatile
    var night: Boolean = false
        private set

    fun init(ctx: Context) {
        val mode = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        night = mode == Configuration.UI_MODE_NIGHT_YES
    }

    // ---------------- 色板 ----------------

    /** 页面底色 */
    val BG: Int get() = if (night) 0xFF0D1316.toInt() else 0xFFF2F5F7.toInt()

    /** 卡片底色 */
    val CARD: Int get() = if (night) 0xFF171F23.toInt() else 0xFFFFFFFF.toInt()

    /** 卡片内的次级块（输入框、内嵌条） */
    val CARD_SOFT: Int get() = if (night) 0xFF1F292E.toInt() else 0xFFF5F8F9.toInt()

    /** 描边 / 分割线 */
    val OUTLINE: Int get() = if (night) 0xFF2A353B.toInt() else 0xFFE6EBEE.toInt()

    /** 主文字 */
    val TEXT: Int get() = if (night) 0xFFE9EFF1.toInt() else 0xFF131F26.toInt()

    /** 次级文字 */
    val TEXT_2: Int get() = if (night) 0xFF90A0A8.toInt() else 0xFF62727B.toInt()

    /** 三级文字 / 占位 */
    val TEXT_3: Int get() = if (night) 0xFF6B7A82.toInt() else 0xFF97A5AC.toInt()

    /** 品牌主色 */
    val BRAND: Int get() = if (night) 0xFF3FD3BC.toInt() else 0xFF0BA391.toInt()

    /** 品牌深色（用于浅色底上的文字与按下态） */
    val BRAND_DEEP: Int get() = if (night) 0xFF7CE8D6.toInt() else 0xFF08776B.toInt()

    /** 品牌浅底 */
    val BRAND_SOFT: Int get() = if (night) 0xFF10352F.toInt() else 0xFFDFF3EF.toInt()

    /** 品牌浅底上的文字 */
    val ON_BRAND_SOFT: Int get() = if (night) 0xFF9CF0E0.toInt() else 0xFF04443C.toInt()

    val OK: Int get() = if (night) 0xFF45D08B.toInt() else 0xFF12A150.toInt()
    val OK_SOFT: Int get() = if (night) 0xFF10301F.toInt() else 0xFFE4F7EC.toInt()
    val WARN: Int get() = if (night) 0xFFFFC24D.toInt() else 0xFFC77700.toInt()
    val WARN_SOFT: Int get() = if (night) 0xFF33280F.toInt() else 0xFFFFF3DE.toInt()
    val DANGER: Int get() = if (night) 0xFFFF7B72.toInt() else 0xFFD64545.toInt()
    val DANGER_SOFT: Int get() = if (night) 0xFF3A1D1D.toInt() else 0xFFFCE9E9.toInt()

    /** 顶部 Hero 卡渐变起点 */
    val HERO_FROM: Int get() = if (night) 0xFF137A6E.toInt() else 0xFF14B9A4.toInt()

    /** 顶部 Hero 卡渐变终点 */
    val HERO_TO: Int get() = if (night) 0xFF0C3B34.toInt() else 0xFF077A6E.toInt()

    // ---------------- 尺寸与字体 ----------------

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    private var mediumFace: Typeface? = null
    private var boldFace: Typeface? = null

    /** 中文标题用的中等字重，比 DEFAULT_BOLD 秀气，比常规体有分量 */
    fun medium(): Typeface {
        mediumFace?.let { return it }
        val t = try { Typeface.create("sans-serif-medium", Typeface.NORMAL) } catch (_: Throwable) { null }
        val r = t ?: Typeface.DEFAULT
        mediumFace = r
        return r
    }

    fun bold(): Typeface {
        boldFace?.let { return it }
        val t = try { Typeface.create("sans-serif", Typeface.BOLD) } catch (_: Throwable) { null }
        val r = t ?: Typeface.DEFAULT_BOLD
        boldFace = r
        return r
    }

    // ---------------- 形状 ----------------

    fun round(ctx: Context, color: Int, radiusDp: Float): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(ctx, radiusDp).toFloat()
        return d
    }

    fun roundStroke(ctx: Context, color: Int, radiusDp: Float, strokeColor: Int, strokeDp: Float = 1f): GradientDrawable {
        val d = round(ctx, color, radiusDp)
        d.setStroke(dp(ctx, strokeDp), strokeColor)
        return d
    }

    fun pill(ctx: Context, color: Int): GradientDrawable = round(ctx, color, 999f)

    /** 卡片背景：深色下补一道描边，否则纯色块在深底上会糊成一片 */
    fun cardBg(ctx: Context): GradientDrawable =
        if (night) roundStroke(ctx, CARD, 22f, OUTLINE) else round(ctx, CARD, 22f)

    /** 带水波纹的圆角可点区域 */
    fun ripple(ctx: Context, baseColor: Int, radiusDp: Float): Drawable {
        val content = round(ctx, baseColor, radiusDp)
        return RippleDrawable(
            ColorStateList.valueOf(if (night) 0x33FFFFFF else 0x14000000),
            content,
            null
        )
    }

    /** 主按钮：品牌色填充 + 白字 */
    fun primaryButton(ctx: Context, label: String, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 15f
            typeface = medium()
            setTextColor(if (night) 0xFF04211D.toInt() else 0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), round(ctx, BRAND_DEEP, 16f))
                addState(intArrayOf(), round(ctx, BRAND, 16f))
            }
            setPadding(dp(ctx, 18f), dp(ctx, 13f), dp(ctx, 18f), dp(ctx, 13f))
            setOnClickListener { onClick(it) }
        }

    /** 次要按钮：品牌浅底 + 深字 */
    fun tonalButton(ctx: Context, label: String, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 14f
            typeface = medium()
            setTextColor(ON_BRAND_SOFT)
            gravity = Gravity.CENTER
            background = ripple(ctx, BRAND_SOFT, 16f)
            setPadding(dp(ctx, 16f), dp(ctx, 12f), dp(ctx, 16f), dp(ctx, 12f))
            setOnClickListener { onClick(it) }
        }

    /** 文字按钮：无底色 */
    fun textButton(ctx: Context, label: String, color: Int, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 13f
            setTextColor(color)
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 10f), dp(ctx, 8f), dp(ctx, 10f), dp(ctx, 8f))
            setOnClickListener { onClick(it) }
        }

    // ---------------- 文字 ----------------

    fun text(ctx: Context, s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = medium()
            includeFontPadding = false
        }

    /** 卡片标题 */
    fun sectionTitle(ctx: Context, s: String): TextView =
        text(ctx, s, 15f, TEXT, bold = true)

    /** 卡片副标题 / 说明 */
    fun caption(ctx: Context, s: String): TextView =
        text(ctx, s, 12f, TEXT_2).apply {
            setLineSpacing(dp(ctx, 3f).toFloat(), 1f)
        }

    /** 大数字：等宽数字，刷新时宽度不跳动 */
    fun bigNumber(ctx: Context, s: String, sizeSp: Float, color: Int): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            typeface = medium()
            includeFontPadding = false
            letterSpacing = 0.01f
            fontFeatureSettings = "tnum"
        }

    // ---------------- 容器 ----------------

    fun card(ctx: Context, paddingDp: Float = 18f, hPad: Float = 18f): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(ctx)
            setPadding(dp(ctx, hPad), dp(ctx, paddingDp), dp(ctx, hPad), dp(ctx, paddingDp))
        }

    /** 横向分割线 */
    fun divider(ctx: Context): View = View(ctx).apply {
        val h = dp(ctx, 1f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, if (h < 1) 1 else h
        )
        setBackgroundColor(OUTLINE)
    }

    /** 小圆点（列表状态用） */
    fun dot(ctx: Context, color: Int, sizeDp: Float): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
    }

    // ---------------- 系统栏 ----------------

    /** 状态栏 / 导航栏与页面同色，图标按深浅色反相 */
    @Suppress("DEPRECATION")
    fun applySystemBars(a: Activity) {
        val w = a.window
        w.statusBarColor = BG
        w.navigationBarColor = BG
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (!night) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (!night && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        w.decorView.systemUiVisibility = flags
    }
}
