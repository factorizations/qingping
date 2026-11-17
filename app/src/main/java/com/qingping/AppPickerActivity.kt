package com.qingping

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.widget.Toast

/**
 * 应用名单编辑（两种模式共用这一个页面）。
 *
 * - [MODE_JUMP]：跳转自动返回名单，默认是各应用商店/电商。
 * - [MODE_EXEMPT]：免拦截名单，默认空，名单里的应用清屏完全不做自动操作。
 *
 * 两个名单的行数、搜索、图标加载、交互完全一样，只在标题、说明、默认值与
 * "恢复默认"的语义上不同，所以不复制第二个 Activity，用一个 intent extra 区分。
 * 勾选即写入（没有"确定"按钮）。
 */
class AppPickerActivity : Activity() {

    companion object {
        /** 名单类型：跳转自动返回 / 免拦截 */
        const val EXTRA_MODE = "picker_mode"
        const val MODE_JUMP = "jump"
        const val MODE_EXEMPT = "exempt"

        /**
         * 小米 / 澎湃 OS 的「应用列表」运行时权限（MIUI 13+ 起）。
         * 适配说明：https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1619
         */
        private const val PERM_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"
        private const val REQ_INSTALLED_APPS = 1001

        /** 包名格式：至少两段、字母开头，够挡住把应用名当包名敲进来的情况 */
        private val PKG_RE = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")
    }

    private val ui = Handler(Looper.getMainLooper())
    private val entries = ArrayList<Entry>()
    private val toggles = HashMap<String, ToggleView>()
    private val iconQueue = ArrayList<Pair<ImageView, ApplicationInfo>>()

    private lateinit var countTv: TextView
    private lateinit var emptyTv: TextView
    private lateinit var manualTv: TextView
    private lateinit var manualInput: EditText
    private var query = ""

    /** true = 免拦截名单，false = 跳转返回名单 */
    private var exemptMode = false

    /** 系统列表里实际读到的包名：用来区分"列表里的"和"手动敲进去的" */
    private val knownPkgs = HashSet<String>()

    /** 一行列表项：view 用于过滤时切 visibility，hay 是 label+pkg 的小写串 */
    private class Entry(val view: View, val pkg: String, val hay: String)

    /** 列表里的分割线，搜索时跟着行一起隐藏 */
    private val dividers = ArrayList<View>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppPrefs.init(this)
        Ui.init(this)
        Ui.applySystemBars(this)
        exemptMode = intent?.getStringExtra(EXTRA_MODE) == MODE_EXEMPT

        val pm = packageManager
        val apps = loadApps(pm)
        knownPkgs.addAll(apps.map { it.packageName })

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
        maybeRequestInstalledAppsPermission(apps.isEmpty())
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

    // ---------- 「应用列表」权限（小米 / 澎湃 OS） ----------

    /**
     * 本机是不是 MIUI / 澎湃 OS 这类把「应用列表」做成运行时权限的系统。
     *
     * 判据照抄小米官方适配说明：只有 com.lbe.security.miui 定义了这个权限，
     * 才说明系统支持动态申请；其它 ROM 上会抛 NameNotFoundException，直接跳过申请。
     */
    private fun miuiSupportsInstalledApps(): Boolean = try {
        val info = packageManager.getPermissionInfo(PERM_INSTALLED_APPS, 0)
        info != null && info.packageName == "com.lbe.security.miui"
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun hasInstalledAppsPermission(): Boolean =
        checkSelfPermission(PERM_INSTALLED_APPS) == PackageManager.PERMISSION_GRANTED

    /**
     * 列表读不到时才申请，而不是一进来就弹。
     *
     * 为什么需要：小米从 MIUI 13 起把「应用列表」默认设为拒绝，没有授权时
     * getInstalledApplications 只返回清屏自己和系统应用，勾选页会显示「没有可添加的应用」。
     * 声明了权限还不够，必须走 requestPermissions，系统才会弹那个授权对话框。
     *
     * 放在 decorView.post 里：onCreate 阶段窗口还没 attach，直接申请虽然也能排上队，
     * 但先把首帧画出来再弹，用户不会看着一屏空白等对话框。
     */
    private fun maybeRequestInstalledAppsPermission(listEmpty: Boolean) {
        if (!listEmpty) return
        if (hasInstalledAppsPermission()) return
        if (!miuiSupportsInstalledApps()) return
        // 只自动申请一次：拒绝之后系统不再弹框，再申请也只会换来一条失败回调
        if (AppPrefs.installedAppsAsked) return
        window.decorView.post {
            AppPrefs.installedAppsAsked = true
            try {
                requestPermissions(arrayOf(PERM_INSTALLED_APPS), REQ_INSTALLED_APPS)
            } catch (_: Throwable) {
                // 系统不允许动态申请时静默失败，页面里还有手动输入
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_INSTALLED_APPS) return
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (ok) {
            Toast.makeText(this, "已允许读取应用列表，正在刷新", Toast.LENGTH_SHORT).show()
            // 重建页面：loadApps 会重新跑一遍，列表、图标、计数一起回来
            recreate()
        } else {
            Toast.makeText(this, "未授权，可以手动输入包名添加", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- 手动添加包名 ----------

    /** 手动输入包名添加：系统列表读不到（权限被拒）时的兜底 */
    private fun addManual() {
        val pkg = manualInput.text?.toString()?.trim()?.lowercase() ?: return
        if (pkg.isEmpty()) return
        if (!PKG_RE.matches(pkg)) {
            Toast.makeText(this, "包名格式不对，例如 com.tencent.mobileqq", Toast.LENGTH_SHORT).show()
            return
        }
        setMember(pkg, true)
        manualInput.setText("")
        Toast.makeText(this, (if (exemptMode) "已加入免拦截名单：" else "已加入跳转返回名单：") + pkg,
            Toast.LENGTH_SHORT).show()
    }

    /**
     * 把"名单里有、但系统列表里没读到"的包名单独列出来。
     *
     * 不列的话，手动加完只是顶部计数 +1，用户在列表里找不到它，会以为没加成功。
     */
    private fun updateManualList() {
        if (!this::manualTv.isInitialized) return
        val all = if (exemptMode) AppPrefs.exemptPkgs else AppPrefs.autoBackPkgs
        val manual = all.filter { it !in knownPkgs }.sorted()
        if (manual.isEmpty()) {
            manualTv.visibility = View.GONE
            return
        }
        manualTv.visibility = View.VISIBLE
        manualTv.text = "不在列表里的包名：" + manual.take(8).joinToString("、") +
            (if (manual.size > 8) " 等 " + manual.size + " 个" else "")
    }

    /** 当前页面在编辑哪个名单 */
    private fun members(): MutableSet<String> =
        HashSet(if (exemptMode) AppPrefs.exemptPkgs else AppPrefs.autoBackPkgs)

    private fun saveMembers(set: MutableSet<String>) {
        if (exemptMode) AppPrefs.exemptPkgs = set else AppPrefs.autoBackPkgs = set
    }

    private fun setMember(pkg: String, on: Boolean) {
        val set = members()
        if (on) set.add(pkg) else set.remove(pkg)
        saveMembers(set)
        updateCount()
    }

    private fun updateCount() {
        val n = if (exemptMode) AppPrefs.exemptPkgs.size else AppPrefs.autoBackPkgs.size
        countTv.text = when {
            n == 0 -> "尚未选择应用"
            exemptMode -> "已豁免 " + n + " 个应用"
            else -> "已选 " + n + " 个应用"
        }
        countTv.setTextColor(if (n == 0) Ui.TEXT_3 else Ui.BRAND_DEEP)
        updateManualList()
    }

    private fun resetToDefault() {
        // 免拦截没有"默认名单"——默认谁都不豁免，所以这里的语义是清空。
        val def: Set<String> = if (exemptMode) emptySet() else RuleEngine.DEFAULT_JUMP_PKGS
        saveMembers(HashSet(def))
        for ((pkg, tg) in toggles) tg.isOn = pkg in def
        updateCount()
    }

    // ---------- 顶部 ----------

    private fun buildHeader(): View {
        val gap = Ui.dp(this, Ui.Space.XL)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, Ui.dp(this@AppPickerActivity, Ui.Space.S), gap, Ui.dp(this@AppPickerActivity, Ui.Space.S))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 返回箭头做成 40dp 圆形触控区（iOS 导航栏的规矩）：纯文字箭头没有热区，点起来会飘
        titleRow.addView(TextView(this).apply {
            text = "\u2190"
            textSize = 20f
            setTextColor(Ui.TEXT)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            background = Ui.ripple(this@AppPickerActivity, Ui.CARD_SOFT, 20f)
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@AppPickerActivity, 40f), Ui.dp(this@AppPickerActivity, 40f)
            ).also { it.rightMargin = Ui.dp(this@AppPickerActivity, Ui.Space.S) }
            setOnClickListener { finish() }
        })
        titleRow.addView(Ui.text(this, if (exemptMode) "免拦截应用" else "跳转自动返回", 20f, Ui.TEXT, bold = true))
        box.addView(titleRow)

        box.addView(Ui.text(this, if (exemptMode)
            "勾选的应用里，清屏完全不做任何自动操作：不识别开屏跳过、不关广告 SDK 全屏页、不做图片盲点、也不按返回键，连界面都不会扫描。适合聊天、相册这类界面本身就带关闭角标、和开屏广告长得一样的应用，例如 QQ 转发图片。代价是这些应用自己的开屏广告也不再跳过。"
        else
            "勾选的应用在被广告误触拉起时，清屏会自动按一次返回键退回。默认名单是各家应用商店（跳转广告最常见的落地页）；常用应用请谨慎添加，避免把正常跳转也退掉。",
            13f, Ui.TEXT_2).apply {
            setPadding(0, Ui.dp(this@AppPickerActivity, Ui.Space.M), 0, 0)
        })

        box.addView(EditText(this).apply {
            hint = "搜索应用名或包名"
            textSize = 14f
            isSingleLine = true
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_3)
            background = Ui.round(this@AppPickerActivity, Ui.CARD_SOFT, Ui.Radius.INNER)
            setPadding(Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f),
                Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = Ui.dp(this@AppPickerActivity, Ui.Space.L) }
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
            setPadding(0, Ui.dp(this@AppPickerActivity, Ui.Space.M), 0, 0)
        }
        countTv = Ui.caption(this, "").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        meta.addView(countTv)
        meta.addView(Ui.textButton(this, if (exemptMode) "清空" else "恢复默认", Ui.BRAND_DEEP) { resetToDefault() })
        box.addView(meta)

        // 手动添加：系统「应用列表」权限被拒时，列表是空的，这条路要能走通
        val manualRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(this@AppPickerActivity, Ui.Space.S), 0, 0)
        }
        manualInput = EditText(this).apply {
            hint = "手动输入包名，如 com.tencent.mobileqq"
            textSize = 13f
            isSingleLine = true
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.TEXT_3)
            background = Ui.round(this@AppPickerActivity, Ui.CARD_SOFT, Ui.Radius.INNER)
            setPadding(Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f),
                Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        manualRow.addView(manualInput)
        manualRow.addView(Ui.textButton(this, "添加", Ui.BRAND_DEEP) { addManual() })
        box.addView(manualRow)

        manualTv = Ui.caption(this, "").apply {
            visibility = View.GONE
            setPadding(0, Ui.dp(this@AppPickerActivity, 8f), 0, 0)
        }
        box.addView(manualTv)

        return box
    }

    // ---------- 列表 ----------

    private fun buildBody(pm: PackageManager, apps: List<ApplicationInfo>): View {
        val h = Ui.dp(this, Ui.Space.XL)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 与主界面同一套卡片语言：浅色纯白 + 高度，深色补一道极淡描边
            background = Ui.cardBg(this@AppPickerActivity)
            Ui.liftCard(this, this@AppPickerActivity)
            // 行背景是直角的，裁到卡片圆角内才不会把圆角盖平
            clipToOutline = true
        }

        var first = true
        for (app in apps) {
            if (!first) {
                // 分割线跟着上一行一起隐藏，否则搜索时残留一串悬空横线（0.9.19）
                val d = rowDivider()
                dividers.add(d)
                card.addView(d)
            }
            first = false
            card.addView(buildRow(pm, app))
        }
        if (apps.isEmpty()) {
            // 空列表基本只有一个原因：澎湃 OS / MIUI 的「应用列表」权限没给，
            // 系统此时只返回清屏自己和系统应用。别只写"没有可添加的应用"，
            // 要把原因和出路一起说清楚，否则用户只会以为是应用坏了。
            val why = when {
                miuiSupportsInstalledApps() && !hasInstalledAppsPermission() && !AppPrefs.installedAppsAsked ->
                    "读不到已安装应用列表：澎湃 OS / MIUI 的「应用列表」权限还没允许，系统只会返回清屏自己和系统应用。马上会弹一次授权，允许后列表自动刷新；也可以用上面的输入框直接加包名。"
                miuiSupportsInstalledApps() && !hasInstalledAppsPermission() ->
                    "「应用列表」权限没有允许，系统只返回清屏自己和系统应用。可以到 系统设置 > 应用管理 > 清屏 > 权限 里允许「读取应用列表」，或者直接用上面的输入框加包名。"
                else ->
                    "读不到可启动的应用列表。可以用上面的输入框手动加包名，例如 com.tencent.mobileqq。"
            }
            card.addView(Ui.caption(this, why).apply {
                gravity = Gravity.CENTER
                setPadding(Ui.dp(this@AppPickerActivity, 18f), Ui.dp(this@AppPickerActivity, 26f),
                    Ui.dp(this@AppPickerActivity, 18f), Ui.dp(this@AppPickerActivity, 26f))
                setLineSpacing(Ui.dp(this@AppPickerActivity, 2f).toFloat(), 1f)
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
        ).also {
            // 左缩进对齐文字：卡片内边距 16 + 图标 38 + 图标与文字间距 12 = 66dp。
            // iOS 的分组列表就是这么收边的：分割线"从内容开始"，视觉上更整。
            it.leftMargin = Ui.dp(this@AppPickerActivity, Ui.Space.L + 38f + Ui.Space.M)
        }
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
            // 行高给足 56dp 级别（10+38+10），触控目标达标，列表也不显拥挤
            setPadding(Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f),
                Ui.dp(this@AppPickerActivity, Ui.Space.L), Ui.dp(this@AppPickerActivity, 11f))
            background = Ui.ripple(this@AppPickerActivity, Ui.CARD, 0f)
            isClickable = true
        }

        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@AppPickerActivity, 38f), Ui.dp(this@AppPickerActivity, 38f)
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            // clipToOutline 需要 background 提供 outline 才生效，
            // 只设这个属性什么都不做（MainActivity 同一个坑修过，这里之前漏了）
            background = Ui.round(this@AppPickerActivity, Color.TRANSPARENT, 10f)
            clipToOutline = true
        }
        row.addView(icon)
        iconQueue.add(icon to app)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                it.leftMargin = Ui.dp(this@AppPickerActivity, Ui.Space.M)
                it.rightMargin = Ui.dp(this@AppPickerActivity, Ui.Space.S)
            }
        }
        col.addView(Ui.text(this, label, 15f, Ui.TEXT).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(Ui.text(this, pkg, 11f, Ui.TEXT_3).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, Ui.dp(this@AppPickerActivity, Ui.Space.XS), 0, 0)
        })
        row.addView(col)

        val tg = ToggleView(this, pkg in members(), { on -> setMember(pkg, on) })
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
        // 0.9.19：搜索时把分割线也一起藏掉。
        // 旧实现只切行，搜出 1 个应用时界面上是「1 行内容 + 其余全部分割线」，
        // 搜不到时是「无匹配提示 + 一串悬空横线」。
        // 有筛选词时全藏；空查询恢复显示（此时行与行相邻，每条都对得上）。
        for (d in dividers) d.visibility = if (query.isEmpty()) View.VISIBLE else View.GONE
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
