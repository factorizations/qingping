package com.qingping

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 设计系统（0.9.12 重做）。
 *
 * 这一版把"能看"升级为"有秩序"，参照的是 iOS HIG 与 Material 3 里比较稳的那部分做法：
 *
 * 1. **8pt 网格**：所有间距、圆角、图标尺寸都落在 4 的倍数上，视觉节奏才整齐。
 *    以前散落着 11/15/17/22dp，单看每个都还行，堆在一屏就显脏。
 * 2. **层级靠三件事，不靠色块**：字重、字号、透明度。卡片只用一层极淡的底色 +
 *    1dp 高度，不再靠深色描边去"框"出边界——描边是网页思维，原生界面里
 *    阴影和留白更高级。
 * 3. **语义色收敛**：文字只保留三级（主 / 次 / 三级），状态色只用于真正需要
 *    吸引注意的地方（未授权、异常）。一屏里的强调色不超过两处。
 * 4. **深色不是浅色反相**：深色下用降低饱和度的品牌色、几乎不加阴影，
 *    靠底色深浅分层。
 *
 * 依然是零第三方依赖，全部原生 View + android.graphics 拼装。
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

    /**
     * 页面底色。
     *
     * 深色这一组直接取自 Apple 的 systemGray6 / systemGray5 深色档：
     * `#0A0A0B` 背景 + `#1C1C1E` 卡片。之前用偏蓝绿的自调色，明度差只有十来个
     * 色阶，整屏糊成一块；换成系统档位后背景和卡片之间能差 18 级，不用描边、
     * 不用阴影就分得开——这是 iOS 深色设置页能"干净"的根本原因。
     */
    val BG: Int get() = if (night) 0xFF0A0A0B.toInt() else 0xFFF4F5F6.toInt()

    /** 卡片底色 */
    val CARD: Int get() = if (night) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()

    /** 卡片内的次级块（输入框、内嵌条、列表按下态） */
    val CARD_SOFT: Int get() = if (night) 0xFF2C2C2E.toInt() else 0xFFF2F4F5.toInt()

    /** 更深的第三层（滑块轨道、占位块） */
    val CARD_DEEP: Int get() = if (night) 0xFF3A3A3C.toInt() else 0xFFE9ECEE.toInt()

    /** 描边 / 分割线：只用在真正需要"分栏"的地方 */
    val OUTLINE: Int get() = if (night) 0xFF2E2E30.toInt() else 0xFFE7EAEC.toInt()

    /** 主文字 */
    val TEXT: Int get() = if (night) 0xFFF2F4F5.toInt() else 0xFF15181B.toInt()

    /** 次级文字 */
    val TEXT_2: Int get() = if (night) 0xFF9AA3A9.toInt() else 0xFF666E74.toInt()

    /** 三级文字 / 占位 */
    val TEXT_3: Int get() = if (night) 0xFF646C72.toInt() else 0xFF98A0A6.toInt()

    /** 品牌主色：提亮一档，在近黑底上才"发光" */
    val BRAND: Int get() = if (night) 0xFF2ED8BE.toInt() else 0xFF0AA390.toInt()

    /** 品牌深色（用于浅色底上的文字与按下态） */
    val BRAND_DEEP: Int get() = if (night) 0xFF74EBD6.toInt() else 0xFF08786B.toInt()

    /** 品牌浅底 */
    val BRAND_SOFT: Int get() = if (night) 0xFF12312C.toInt() else 0xFFE3F3F0.toInt()

    /** 品牌浅底上的文字 */
    val ON_BRAND_SOFT: Int get() = if (night) 0xFF8CEFDF.toInt() else 0xFF07443C.toInt()

    val OK: Int get() = if (night) 0xFF3FD08A.toInt() else 0xFF0F9B55.toInt()
    val OK_SOFT: Int get() = if (night) 0xFF0E2A1C.toInt() else 0xFFE4F6EB.toInt()
    val WARN: Int get() = if (night) 0xFFF0B23C.toInt() else 0xFFB87200.toInt()
    val WARN_SOFT: Int get() = if (night) 0xFF2E2410.toInt() else 0xFFFFF2DC.toInt()
    val DANGER: Int get() = if (night) 0xFFF76C62.toInt() else 0xFFC93B3B.toInt()
    val DANGER_SOFT: Int get() = if (night) 0xFF331A1A.toInt() else 0xFFFBE9E9.toInt()

    /** Hero 卡渐变起点 */
    val HERO_FROM: Int get() = if (night) 0xFF0E5F56.toInt() else 0xFF14B3A0.toInt()

    /** Hero 卡渐变终点 */
    val HERO_TO: Int get() = if (night) 0xFF0A2E2A.toInt() else 0xFF07766B.toInt()

    // ---------------- 尺寸 ----------------

    /** 8pt 网格上的间距阶梯，用来避免随手写 13/17/21 这类数字 */
    object Space {
        const val XS = 4f
        const val S = 8f
        const val M = 12f
        const val L = 16f
        const val XL = 20f
        const val XXL = 24f
        const val XXXL = 32f
    }

    /** 圆角阶梯 */
    object Radius {
        const val INNER = 12f
        const val BUTTON = 14f
        const val CARD = 20f
        const val HERO = 20f
    }

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    private var mediumFace: Typeface? = null
    private var boldFace: Typeface? = null
    private var numberFace: Typeface? = null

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

    /**
     * 大数字专用字面：等宽数字 + 轻微光学收窄。
     *
     * 用 sans-serif-medium 而不是 DEFAULT_BOLD：数字在 34~40sp 这个尺寸上，
     * BOLD 会显得笨重，medium 才有 iOS「大标题数字」那种克制感。
     */
    fun numberFace(): Typeface {
        numberFace?.let { return it }
        val t = try { Typeface.create("sans-serif-medium", Typeface.NORMAL) } catch (_: Throwable) { null }
        val r = t ?: Typeface.DEFAULT
        numberFace = r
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

    /** 卡片背景：浅色下纯白无描边（靠底色对比 + 阴影分层），深色下补一道极淡描边 */
    fun cardBg(ctx: Context): GradientDrawable =
        if (night) roundStroke(ctx, CARD, Radius.CARD, OUTLINE) else round(ctx, CARD, Radius.CARD)

    /** 给卡片加上一层 1dp 高度的软阴影（深色下不加，加了也看不见） */
    fun liftCard(v: View, ctx: Context, dpValue: Float = 1f) {
        if (!night) v.elevation = dp(ctx, dpValue).toFloat()
    }

    /** 带水波纹的圆角可点区域 */
    fun ripple(ctx: Context, baseColor: Int, radiusDp: Float): Drawable {
        val content = round(ctx, baseColor, radiusDp)
        return RippleDrawable(
            ColorStateList.valueOf(if (night) 0x1FFFFFFF else 0x12000000),
            content,
            null
        )
    }

    /** 无底色的水波纹（列表行用） */
    fun rippleTransparent(ctx: Context, radiusDp: Float = 0f): Drawable =
        RippleDrawable(
            ColorStateList.valueOf(if (night) 0x1FFFFFFF else 0x10000000),
            null,
            round(ctx, Color.WHITE, radiusDp)
        )

    // ---------------- 按钮 ----------------

    /** 主按钮：品牌色填充 + 高对比文字，按下态压暗 */
    fun primaryButton(ctx: Context, label: String, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 15f
            typeface = medium()
            letterSpacing = 0.01f
            setTextColor(if (night) 0xFF04211D.toInt() else 0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), round(ctx, BRAND_DEEP, Radius.BUTTON))
                addState(intArrayOf(), round(ctx, BRAND, Radius.BUTTON))
            }
            setPadding(dp(ctx, Space.XL), dp(ctx, 15f), dp(ctx, Space.XL), dp(ctx, 15f))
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
            includeFontPadding = false
            background = ripple(ctx, BRAND_SOFT, Radius.BUTTON)
            setPadding(dp(ctx, Space.L), dp(ctx, 13f), dp(ctx, Space.L), dp(ctx, 13f))
            setOnClickListener { onClick(it) }
        }

    /** 中性按钮：用于"清空 / 取消"这类不该抢注意力的动作 */
    fun neutralButton(ctx: Context, label: String, color: Int, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 14f
            typeface = medium()
            setTextColor(color)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = ripple(ctx, CARD_SOFT, Radius.BUTTON)
            setPadding(dp(ctx, Space.L), dp(ctx, 13f), dp(ctx, Space.L), dp(ctx, 13f))
            setOnClickListener { onClick(it) }
        }

    /** 文字按钮：无底色 */
    fun textButton(ctx: Context, label: String, color: Int, onClick: (View) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 13f
            setTextColor(color)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(ctx, Space.S), dp(ctx, Space.S), dp(ctx, Space.S), dp(ctx, Space.S))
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
            // 中文字距略微收紧更紧凑；英文/数字本来就窄，收紧会挤，所以按内容判断
            letterSpacing = if (s.any { it.code > 0x2E80 }) -0.005f else 0f
        }

    /**
     * 卡片标题。
     *
     * 参照 iOS 的分组列表：标题字号不必大，靠字重和字距拉开层级。
     * 13sp + medium + 微增字距，比 15sp bold 更"安静"，每张卡都这么喊反而都不突出。
     */
    fun sectionTitle(ctx: Context, s: String): TextView =
        TextView(ctx).apply {
            text = s
            textSize = 13f
            setTextColor(TEXT_2)
            typeface = medium()
            includeFontPadding = false
            letterSpacing = 0.02f
        }

    /**
     * 分组标题：放在卡片**外面**、左上角、灰色小字。
     *
     * 这是 MIUI / HyperOS 设置页的标准做法——分组标题不属于任何一张卡片，
     * 它标记的是"下面这一组"。之前放在卡片里更像 iOS 的 grouped 列表；
     * 移到卡外，"系统应用"的味道才出来。
     */
    fun groupTitle(ctx: Context, s: String): TextView =
        TextView(ctx).apply {
            text = s
            textSize = 13f
            setTextColor(TEXT_2)
            typeface = medium()
            includeFontPadding = false
            setPadding(dp(ctx, Space.S), 0, 0, dp(ctx, Space.S))
        }

    /** 卡片副标题 / 说明 */
    fun caption(ctx: Context, s: String): TextView =
        text(ctx, s, 12f, TEXT_2).apply {
            setLineSpacing(dp(ctx, 3f).toFloat(), 1f)
        }

    /** 三级说明文字 */
    fun hint(ctx: Context, s: String): TextView =
        text(ctx, s, 11f, TEXT_3).apply {
            setLineSpacing(dp(ctx, 2f).toFloat(), 1f)
        }

    /** 大数字：等宽数字，刷新时宽度不跳动 */
    fun bigNumber(ctx: Context, s: String, sizeSp: Float, color: Int): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            typeface = numberFace()
            includeFontPadding = false
            letterSpacing = -0.01f
            fontFeatureSettings = "tnum"
        }

    /** 小徽标（次数、状态） */
    fun badge(ctx: Context, s: String, textColor: Int, bgColor: Int): TextView =
        TextView(ctx).apply {
            text = s
            textSize = 12f
            setTextColor(textColor)
            typeface = medium()
            includeFontPadding = false
            gravity = Gravity.CENTER
            background = pill(ctx, bgColor)
            minWidth = dp(ctx, 30f)
            setPadding(dp(ctx, 9f), dp(ctx, 4f), dp(ctx, 9f), dp(ctx, 4f))
        }

    // ---------------- 容器 ----------------

    fun card(ctx: Context, paddingDp: Float = Space.XL, hPad: Float = Space.XL): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(ctx)
            setPadding(dp(ctx, hPad), dp(ctx, paddingDp), dp(ctx, hPad), dp(ctx, paddingDp))
            liftCard(this, ctx)
        }

    /** 横向分割线 */
    fun divider(ctx: Context): View = View(ctx).apply {
        val h = dp(ctx, 1f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, if (h < 1) 1 else h
        )
        setBackgroundColor(OUTLINE)
    }

    /** 缩进分割线（列表行之间用，左缩进对齐文字而不是图标） */
    fun insetDivider(ctx: Context, insetDp: Float): View = divider(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1f)
        ).also { it.leftMargin = dp(ctx, insetDp) }
    }

    /** 小圆点（列表状态用） */
    fun dot(ctx: Context, color: Int, sizeDp: Float): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
    }

    /** 圆形图标底座（空状态、行首用） */
    fun iconCircle(ctx: Context, color: Int, sizeDp: Float): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
    }

    /**
     * 整行可点的列表项：左图标 / 中间两行文字 / 右侧控件。
     *
     * 抽出来是因为主界面、名单页、诊断页都要这种行，各写一遍难免细节漂移。
     * minHeight 给到 56dp，符合触控目标下限；按下态用水波纹而不是变色，
     * 滑动列表时不会出现"一行一直亮着"的残留。
     */
    fun listRow(
        ctx: Context,
        icon: Drawable?,
        title: String,
        subtitle: String?,
        trailing: View?
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 56f)
            setPadding(dp(ctx, 0f), dp(ctx, 10f), dp(ctx, 0f), dp(ctx, 10f))
            isClickable = true
        }
        if (icon != null) {
            row.addView(ImageView(ctx).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                clipToOutline = true
            }, LinearLayout.LayoutParams(dp(ctx, 38f), dp(ctx, 38f)))
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .also {
                    it.leftMargin = if (icon != null) dp(ctx, Space.M) else 0
                    it.rightMargin = dp(ctx, Space.S)
                }
        }
        col.addView(text(ctx, title, 15f, TEXT).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrEmpty()) {
            col.addView(hint(ctx, subtitle).apply {
                setPadding(0, dp(ctx, 3f), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        row.addView(col)
        if (trailing != null) row.addView(trailing)
        return row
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

/**
 * Hero 卡背景：圆角底 + 左上角一团品牌色径向光晕。
 *
 * ## 为什么画在 background 里而不是用子 View（0.9.15 修）
 *
 * 0.9.14 把光晕做成一个 620dp × 620dp 的 `View` 塞进 `FrameLayout`，
 * 结果整张卡被撑到 620dp 高——实机截图里"数字下面一大片空白"就是这么来的。
 * `FrameLayout` 的 `wrap_content` 取所有子 View 的最大高度，装饰元素参与了测量。
 *
 * 画成 background 后它完全不参与布局，卡的高度只由内容决定。
 * 用 `RadialGradient` 而不是硬边圆：光晕要"散"进底色里，硬边圆看着像贴纸。
 */
class HeroBackground(
    private val bgColor: Int,
    private val radiusPx: Float,
    private val glowColor: Int,
    private val glowRadiusPx: Float
) : Drawable() {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()

    init {
        // glowColor 的低 24 位保留，alpha 由调用方给；渐变终点用同色全透明
        glow.shader = null
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val l = b.left.toFloat()
        val t = b.top.toFloat()
        val r = b.right.toFloat()
        val bo = b.bottom.toFloat()

        // 圆角裁剪：光晕要跟着卡片圆角走，不能溢出到卡片外
        clipPath.reset()
        clipPath.addRoundRect(l, t, r, bo, radiusPx, radiusPx, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        canvas.drawRoundRect(l, t, r, bo, radiusPx, radiusPx, fill)

        // 光晕圆心放在左上角外侧一点，这样卡片里看到的是"从角上漫出来"的效果
        glow.shader = RadialGradient(
            l, t, glowRadiusPx,
            glowColor, glowColor and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(l, t, r, bo, glow)

        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        glow.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        glow.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
