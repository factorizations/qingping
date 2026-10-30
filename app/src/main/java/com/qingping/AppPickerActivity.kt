package com.qingping

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 跳转自动返回名单编辑。
 *
 * 列出可启动的已安装应用，勾选即写入名单（即时保存，没有"确定"按钮）。
 * 应用可能有上百个，所以顶部给出本地搜索，图标分批加载，避免一次性解包
 * 两百多个图标把主线程卡住。视觉复用 Ui 的语义色与 ToggleView，
 * 与主界面同一套语言（深浅主题跟随系统）。
 */
class AppPickerActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val entries = ArrayList<Entry>()
    private val toggles = HashMap<String, ToggleView>()
    private val iconQueue = ArrayList<Pair<ImageView, ApplicationInfo>>()

    private lateinit var countTv: TextView
    private lateinit var emptyTv: TextView
    private var query = ""

    /** 一行列表项：view 用于过滤时切 visibility，hay 是 label+pkg 的小写串 */
    private class Entry(val view: View, val pkg: String, val hay: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppPrefs.init(this)
        Ui.init(this)
        Ui.applySystemBars(this)

        val pm = packageManager
        val apps = loadApps(pm)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            // targetSdk 35 的 edge-to-edge：自己让出系统栏高度
            setPadding(0, statusBarHeight(), 0, navBarHeight())
            addView(buildHeader())
            addView(buildBody(pm, apps), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        setContentView(root)
        updateCount()
        startIconLoading()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- 数据 ----------

    /** 只要"能启动"的应用：没有启动入口的多是系统服务，放进名单没有意义 */
    private fun loadApps(pm: PackageManager): List<ApplicationInfo> = try {
        pm.getInstalledApplications(0)
            .filter { it.packageName != packageName }
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .sortedBy { appLabel(pm, it).lowercase() }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun appLabel(pm: PackageManager, app: ApplicationInfo): String =
        try { pm.getApplicationLabel(app).toString() } catch (_: Throwable) { app.packageName }

    private fun setMember(pkg: String, on: Boolean) {
        val set = AppPrefs.autoBackPkgs
        if (on) set.add(pkg) else set.remove(pkg)
        AppPrefs.autoBackPkgs = set
        updateCount()
    }

    private fun updateCount() {
        val n = AppPrefs.autoBackPkgs.size
        countTv.text = if (n == 0) "尚未选择应用" else "已选 " + n + " 个应用"
        countTv.setTextColor(if (n == 0) Ui.TEXT_3 else Ui.BRAND_DEEP)
    }

    private fun resetToDefault() {
        val def = RuleEngine.DEFAULT_JUMP_PKGS
        AppPrefs.autoBackPkgs = HashSet(def)
        for ((pkg, tg) in toggles) tg.isOn = pkg in def
        updateCount()
    }

    // ---------- 顶部 ----------

    private fun buildHeader(): View {
        val gap = Ui.dp(this, 20f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, Ui.dp(this@AppPickerActivity, 6f), gap, Ui.dp(this@AppPickerActivity, 10f))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(Ui.text(this, "\u2190", 22f, Ui.TEXT).apply {
            setPadding(Ui.dp(this@AppPickerActivity, 4f), 0, Ui.dp(this@AppPickerActivity, 16f), 0)
            isClickable = true
            setOnClickListener { finish() }
        })
        titleRow.addView(Ui.text(this, "跳转自动返回", 21f, Ui.TEXT, true))
        box.addView(titleRow)

        box.addView(Ui.text(this,
            "勾选的应用在被广告误触拉起时，清屏会自动按一次返回键退回。默认名单是各家应用商店（跳转广告最常见的落地页）；常用应用请谨慎添加，避免把正常跳转也退掉。",
            13f, Ui.TEXT_2).apply {
            setPadding(0, Ui.dp(this@AppPickerActivity, 10f), 0, 0)
            setLineSpacing(Ui.dp(this@AppPickerActivity, 3f).toFloat(), 1f)
        })

        box.addView(EditText(this).apply {
            hint = "搜索应用名或包名"
            textSize = 14f
            isSingleLine = true
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_3)
            background = Ui.round(this@AppPickerActivity, Ui.CARD_SOFT, 14f)
            setPadding(Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 10f),
                Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 10f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = Ui.dp(this@AppPickerActivity, 12f) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
            })
        })

        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(this@AppPickerActivity, 12f), 0, 0)
        }
        countTv = Ui.caption(this, "").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        meta.addView(countTv)
        meta.addView(Ui.textButton(this, "恢复默认", Ui.BRAND_DEEP) { resetToDefault() })
        box.addView(meta)

        return box
    }

    // ---------- 列表 ----------

    private fun buildBody(pm: PackageManager, apps: List<ApplicationInfo>): View {
        val h = Ui.dp(this, 20f)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.roundStroke(this@AppPickerActivity, Ui.CARD, 18f, Ui.OUTLINE)
            // 行背景是直角的，裁到卡片圆角内才不会把圆角盖平
            clipToOutline = true
        }

        var first = true
        for (app in apps) {
            if (!first) card.addView(rowDivider())
            first = false
            card.addView(buildRow(pm, app))
        }
        if (apps.isEmpty()) {
            card.addView(Ui.caption(this, "没有可添加的应用").apply {
                gravity = Gravity.CENTER
                setPadding(Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 26f),
                    Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 26f))
            })
        }

        val scroller = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            setPadding(h, 0, h, Ui.dp(this@AppPickerActivity, 28f))
        }
        scroller.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        emptyTv = Ui.caption(this, "没有匹配的应用").apply {
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(this@AppPickerActivity, 40f), 0, 0)
            visibility = View.GONE
        }

        // 空结果提示浮在列表中间，不用跟着滚动
        return FrameLayout(this).apply {
            addView(scroller, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            addView(emptyTv, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
        }
    }

    private fun rowDivider(): View = Ui.divider(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this@AppPickerActivity, 1f)
        ).also { it.leftMargin = Ui.dp(this@AppPickerActivity, 64f) }
    }

    private fun buildRow(pm: PackageManager, app: ApplicationInfo): View {
        val pkg = app.packageName
        val label = appLabel(pm, app)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 11f),
                Ui.dp(this@AppPickerActivity, 14f), Ui.dp(this@AppPickerActivity, 11f))
            background = Ui.ripple(this@AppPickerActivity, Ui.CARD, 0f)
            isClickable = true
        }

        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@AppPickerActivity, 38f), Ui.dp(this@AppPickerActivity, 38f)
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(icon)
        iconQueue.add(icon to app)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                it.leftMargin = Ui.dp(this@AppPickerActivity, 12f)
                it.rightMargin = Ui.dp(this@AppPickerActivity, 8f)
            }
        }
        col.addView(Ui.text(this, label, 15f, Ui.TEXT).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(Ui.text(this, pkg, 11f, Ui.TEXT_3).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, Ui.dp(this@AppPickerActivity, 2f), 0, 0)
        })
        row.addView(col)

        val tg = ToggleView(this, pkg in AppPrefs.autoBackPkgs, { on -> setMember(pkg, on) })
        row.addView(tg, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        toggles[pkg] = tg

        // 点整行也能切换；点开关本身由 ToggleView 自己处理，不会走到这里
        row.setOnClickListener {
            tg.isOn = !tg.isOn
            setMember(pkg, tg.isOn)
        }

        entries.add(Entry(row, pkg, (label + " " + pkg).lowercase()))
        return row
    }

    private fun applyFilter() {
        var shown = 0
        for (e in entries) {
            val hit = query.isEmpty() || e.hay.contains(query)
            e.view.visibility = if (hit) View.VISIBLE else View.GONE
            if (hit) shown++
        }
        emptyTv.visibility = if (shown == 0) View.VISIBLE else View.GONE
    }

    // ---------- 图标分批加载 ----------

    private fun startIconLoading() {
        val list = ArrayList(iconQueue)
        var i = 0
        val step = object : Runnable {
            override fun run() {
                val end = minOf(i + 6, list.size)
                while (i < end) {
                    val item = list[i]
                    try {
                        item.first.setImageDrawable(item.second.loadIcon(packageManager))
                    } catch (_: Throwable) {
                        // 图标解不出来就留空，不影响勾选
                    }
                    i++
                }
                if (i < list.size) ui.postDelayed(this, 12)
            }
        }
        ui.post(step)
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else Ui.dp(this, 24f)
    }

    private fun navBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }
}
