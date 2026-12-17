package com.qingping

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 单个应用的拦截统计。
 *
 * days 是按天历史（key 为 "yyyy-MM-dd"，value 为该天次数，只保留最近 30 个日期），
 * 供主界面的 7 天趋势柱状图使用；total / today 仍分别是累计口径与今日口径。
 */
class AppStat(
    val pkg: String,
    var total: Int = 0,
    var today: Int = 0,
    var todayKey: String = "",
    var lastAt: Long = 0L,
    var lastFrom: String = "",
    val rules: MutableMap<String, Int> = LinkedHashMap(),
    val days: MutableMap<String, Int> = LinkedHashMap()
)

/**
 * 按应用统计拦截次数。零依赖实现（org.json + JSON 文件持久化），
 * 替代 0.2 的 Room，避免 kapt/annotation processor 增加云构建失败面。
 *
 * 统计口径：记录的是"拦截动作已执行"，不代表广告必然被关闭
 * （界面变化验证结果见事件 reason 字段）。
 *
 * 按天历史：每次 record 会累加到 AppStat.days[todayKey]，只保留最近
 * KEEP_DAYS 天，供 dailyTotals / dailyLabels 画出 7 天趋势。
 */
object StatsStore {
    private const val TAG = "QingPing"

    /** 按天历史保留的天数（含今天） */
    private const val KEEP_DAYS = 30

    private val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private lateinit var file: File

    private val apps = LinkedHashMap<String, AppStat>()
    @Volatile private var dirty = false
    /**
     * 脏代数（0.9.21）：每次 markDirty 自增，用来判断一次后台写盘完成后
     * 是否有更新的内存改动需要保留 dirty=true。
     *
     * 0.9.19 把 `dirty = false` 挪到后台写盘线程里，引入了丢数据的窗口：
     * flush 在锁内生成快照 S1 排队写盘，写盘期间 record 写入 S2 并置
     * dirty=true，随后写盘线程写完 S1 执行 dirty=false，把 S2 的脏标记
     * 清掉了——2 秒后的 saveRunnable 看到 !dirty 直接返回，S2 永远不落盘。
     * 现在 dirty 的清零在锁内（提交快照时清），后台只在失败且代数未变时恢复。
     */
    private var generation = 0L
    /** 已经排了一次落盘任务，别重复排 */
    private var savePending = false
    private val handler = Handler(Looper.getMainLooper())

    /**
     * 最近动作日志：不管诊断开关开没开都记。
     *
     * 为什么和"界面快照"分开：快照要在会话里遍历整棵树、还得用户主动开开关，
     * 回答的是"为什么没跳过"；动作日志只记"刚才点了什么"，回答的是
     * "这一下到底是谁干的"。后者才是日常最常问的问题——被误拦、被误点、
     * 键盘莫名弹出来，都需要一条时间线来定责，而不是一坨节点树。
     */
    private val actions = ArrayDeque<ActionEntry>()
    private const val ACTION_MAX = 40

    private val saveRunnable = Runnable {
        savePending = false
        flush()
    }

    /**
     * 落盘走单线程后台队列。
     *
     * 序列化（JSONObject 组装）留在调用线程，代价是纯内存操作；
     * 真正慢的是 writeText 的 fsync，一次几毫秒到几十毫秒，
     * 放在主线程会在无障碍服务刚记完统计的那一帧造成掉帧。
     * 单线程保证多次 flush 的写入顺序与提交顺序一致。
     */
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "qingping-stats-io").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (::file.isInitialized) return
        file = File(context.filesDir, "stats.json")
        load()
    }

    @Synchronized
    fun record(pkg: String, ruleId: String, from: String = "") {
        if (pkg.isBlank()) return
        val today = fmt.format(Date())
        val s = apps.getOrPut(pkg) { AppStat(pkg) }
        if (s.todayKey != today) { s.todayKey = today; s.today = 0 }
        s.total += 1
        s.today += 1
        s.days.merge(today, 1, Int::plus)
        if (s.days.size > KEEP_DAYS) {
            val cutoff = cutoffKey(KEEP_DAYS)
            s.days.keys.removeAll { it < cutoff }
        }
        s.lastAt = System.currentTimeMillis()
        s.lastFrom = from
        s.rules.merge(ruleId, 1, Int::plus)
        markDirty()
    }

    /** 打脏标记并按 2 秒节流排一次落盘（调用方已持有对象锁） */
    private fun markDirty() {
        dirty = true
        generation++
        // 固定 2 秒节流，而不是每次 record 都 remove + post 一遍。
        // 改写行为上等价（本来就最多 2 秒落一次盘），但省掉了每次拦截都碰一次
        // 消息队列 removeCallbacks 的开销。
        if (!savePending) {
            savePending = true
            handler.postDelayed(saveRunnable, 2000)
        }
    }

    /**
     * 记一条"刚做了什么"，不看诊断开关。
     *
     * rule 与 record() 的 ruleId 对齐（skip / close / jump）；
     * result 是短词：click（发起点击）、success（确认生效）、giveup（放弃）、
     * close（关广告页）、jump（误触返回）。
     */
    @Synchronized
    fun recordAction(pkg: String, rule: String, detail: String, result: String) {
        if (!::file.isInitialized || pkg.isBlank()) return
        actions.addFirst(ActionEntry(System.currentTimeMillis(), pkg, rule, detail, result))
        while (actions.size > ACTION_MAX) actions.removeLast()
        markDirty()
    }

    @Synchronized fun actionSnapshot(): List<ActionEntry> = actions.toList()

    @Synchronized
    fun clearActions() {
        actions.clear()
        markDirty()
        flush()
    }

    /**
     * 读取前先把跨天的 today 归零。
     *
     * today 只在 record 时按 todayKey 变化归零，所以"昨天命中、今天没再命中"的应用
     * 会把昨天的次数一直挂在 today 上，导致今日次数虚高。读的时候统一滚一次即可；
     * 这里不置 dirty，因为"todayKey 不是今天就是 0"是可重复推导的，重启后照样纠正。
     */
    private fun rollToday() {
        val key = fmt.format(Date())
        for (s in apps.values) {
            if (s.todayKey != key) {
                s.todayKey = key
                s.today = 0
            }
        }
    }

    @Synchronized
    fun snapshot(): List<AppStat> {
        rollToday()
        return apps.values.sortedByDescending { it.total }
    }

    // ---------- 诊断：最近界面快照 ----------

    /** 最近若干次界面快照（最多 5 条），用于排查"为什么没跳过" */
    private val diag = ArrayDeque<DiagEntry>()
    private const val DIAG_MAX = 12

    @Synchronized
    fun recordDiag(pkg: String, reason: String, nodes: List<String>) {
        if (!AppPrefs.diagnosticsEnabled) return
        if (!::file.isInitialized) return
        diag.addFirst(DiagEntry(System.currentTimeMillis(), pkg, reason, nodes.toList()))
        while (diag.size > DIAG_MAX) diag.removeLast()
        // 0.9.21：改走 markDirty()，与 record()/recordAction() 共用同一套节流。
        // 旧实现自己 removeCallbacks + postDelayed 却不改 savePending，
        // 于是 savePending 与实际排队状态会脱节：后面一次 markDirty 以为
        // 已经排过而不排，或者反过来重复排。
        markDirty()
    }

    @Synchronized fun diagSnapshot(): List<DiagEntry> = diag.toList()

    @Synchronized fun clearDiag() {
        diag.clear()
        dirty = true
        flush()
    }

    @Synchronized fun totalAll(): Int = apps.values.sumOf { it.total }
    @Synchronized fun totalToday(): Int {
        rollToday()
        return apps.values.sumOf { it.today }
    }

    // ---------- 按天历史 / 7 天趋势 ----------

    /**
     * 只保留最近 keep 天时，最早那一天的日期键。
     * 早于这个键的都该清理（yyyy-MM-dd 的字符串序与时间序一致，可直接比较）。
     */
    private fun cutoffKey(keep: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(keep - 1))
        return fmt.format(cal.time)
    }

    /**
     * 最近 n 天的日期键，从旧到新，最后一个元素是今天。
     * 逐日 add(DAY_OF_YEAR, -1) 回退，不用毫秒减法，避免夏令时/时区陷阱。
     */
    private fun recentDateKeys(n: Int): List<String> {
        val cal = Calendar.getInstance()
        val keys = ArrayList<String>(n)
        for (i in 0 until n) {
            keys.add(fmt.format(cal.time))
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        keys.reverse()
        return keys
    }

    /**
     * 最近 days 天的拦截总次数，从旧到新，缺失日期补 0，最后一项是今天。
     * 与 dailyLabels 一一对应，可直接喂给柱状图。
     */
    @Synchronized
    fun dailyTotals(days: Int): List<Int> {
        val n = if (days > 0) days else 0
        if (n == 0) return emptyList()
        val keys = recentDateKeys(n)
        val out = ArrayList<Int>(n)
        for (k in keys) {
            var sum = 0
            for (s in apps.values) sum += (s.days[k] ?: 0)
            out.add(sum)
        }
        return out
    }

    /** 与 dailyTotals 一一对应的单字星期标签（日/一/…/六），从旧到新，最后一项是今天 */
    @Synchronized
    fun dailyLabels(days: Int): List<String> {
        val n = if (days > 0) days else 0
        if (n == 0) return emptyList()
        val names = arrayOf("日", "一", "二", "三", "四", "五", "六")
        val cal = Calendar.getInstance()
        val out = ArrayList<String>(n)
        for (i in 0 until n) {
            val idx = (cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)
            out.add(names[idx])
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        out.reverse()
        return out
    }

    @Synchronized
    fun clear() {
        apps.clear()
        diag.clear()
        actions.clear()
        dirty = true
        flush()
    }

    @Synchronized
    fun flush() {
        if (!::file.isInitialized || !dirty) return
        try {
            val root = JSONObject()
            root.put("version", 1)
            val arr = JSONArray()
            for (s in apps.values) {
                val o = JSONObject()
                o.put("pkg", s.pkg)
                o.put("total", s.total)
                o.put("today", s.today)
                o.put("todayKey", s.todayKey)
                o.put("lastAt", s.lastAt)
                o.put("lastFrom", s.lastFrom)
                val r = JSONObject()
                for ((k, v) in s.rules) r.put(k, v)
                o.put("rules", r)
                val dm = JSONObject()
                for ((k, v) in s.days) dm.put(k, v)
                o.put("days", dm)
                arr.put(o)
            }
            root.put("apps", arr)
            val darr = JSONArray()
            for (d in diag) {
                val o = JSONObject()
                o.put("at", d.at)
                o.put("pkg", d.pkg)
                o.put("reason", d.reason)
                val ns = JSONArray()
                for (n in d.nodes) ns.put(n)
                o.put("nodes", ns)
                darr.put(o)
            }
            root.put("diag", darr)

            val aarr = JSONArray()
            for (a in actions) {
                val o = JSONObject()
                o.put("at", a.at)
                o.put("pkg", a.pkg)
                o.put("rule", a.rule)
                o.put("detail", a.detail)
                o.put("result", a.result)
                aarr.put(o)
            }
            root.put("actions", aarr)
            val json = root.toString()
            val target = file
            // 0.9.21：在锁内把 dirty 清掉并记下代数。写盘期间若有新改动，
            // markDirty() 会把 dirty 重新置 true 并让代数前进，两者都不会
            // 被后台线程覆盖（后台失败时只在代数未变时才恢复 dirty）。
            val snapGen = generation
            dirty = false
            io.execute {
                try {
                    // 0.9.19：原子写。旧实现直接 target.writeText(json)，一旦写入中途
                    // 进程被杀（无障碍服务每 2 秒落一次盘，低内存回收很常见）就会得到
                    // 半截 JSON；下次 load() 解析失败拿不到数据，而任意一次 record()
                    // 又会用空数据覆盖掉这份半截文件——手工抢救的机会都没有。
                    //
                    // 现在先写同目录的 .tmp 再 rename：rename 是原子的，读者要么看到
                    // 旧文件、要么看到新文件，不会看到中间态。
                    val tmp = File(target.parentFile, target.name + ".tmp")
                    tmp.writeText(json)
                    if (!tmp.renameTo(target)) {
                        // 个别文件系统上 rename 覆盖会失败，退回整份写（至少不再是半截）
                        target.writeText(json)
                        tmp.delete()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "write stats failed", t)
                    // 写失败：只有在此之后没有更新的改动时才恢复 dirty，
                    // 否则会把新改动的脏标记错误地清掉。
                    synchronized(this@StatsStore) {
                        if (generation == snapGen) dirty = true
                    }
                }
            }
        } catch (t: Throwable) {
            dirty = true
            Log.w(TAG, "save stats failed", t)
        }
    }

    @Synchronized
    private fun load() {
        try {
            if (!file.exists()) return
            val root = try {
                JSONObject(file.readText())
            } catch (t: Throwable) {
                // 0.9.19：整份 JSON 解析失败（多半是旧版非原子写留下的半截文件）。
                // 不能就这样放弃——否则 apps 为空，下一次 record() 会用空数据覆盖
                // 掉这份坏文件，连手工抢救的机会都没有。改名备份后从空开始。
                Log.w(TAG, "stats.json unreadable, keep a backup and start empty", t)
                try {
                    file.renameTo(File(file.parentFile, file.name + ".bad"))
                } catch (_: Throwable) {
                }
                return
            }
            val arr = root.optJSONArray("apps") ?: return
            // 旧版 stats.json 没有 days 字段：下面的 optJSONObject 判空即可兼容，
            // 同时用 todayKey/today 补一条当天历史，避免升级后首日的趋势柱状图显示 0。
            val cutoff = cutoffKey(KEEP_DAYS)
            for (i in 0 until arr.length()) {
                // 0.9.19：单条记录独立容错。旧实现用 o.getString("pkg")，任何一条缺
                // pkg 就抛异常，被外层 catch 吞掉后整个文件的统计全部作废。
                // 现在坏条目跳过，其余照常恢复。
                try {
                    val o = arr.optJSONObject(i) ?: continue
                    val pkg = o.optString("pkg")
                    if (pkg.isEmpty()) continue
                    val s = AppStat(
                        pkg = pkg,
                        total = o.optInt("total"),
                        today = o.optInt("today"),
                        todayKey = o.optString("todayKey"),
                        lastAt = o.optLong("lastAt"),
                        lastFrom = o.optString("lastFrom")
                    )
                    val r = o.optJSONObject("rules")
                    if (r != null) for (k in r.keys()) s.rules[k] = r.optInt(k)
                    val dm = o.optJSONObject("days")
                    if (dm != null) for (k in dm.keys()) s.days[k] = dm.optInt(k)
                    if (s.days.isEmpty() && s.today > 0 && s.todayKey >= cutoff) {
                        s.days[s.todayKey] = s.today
                    }
                    // 顺手裁掉过期日期键：旧实现只在 record() 时才裁剪，长期不用的
                    // 应用会把未来/远古的键一直堆着。
                    if (s.days.size > KEEP_DAYS) s.days.keys.removeAll { it < cutoff }
                    apps[s.pkg] = s
                } catch (_: Throwable) {
                    // 单条坏数据不影响其它应用
                }
            }
            val darr = root.optJSONArray("diag")
            if (darr != null) for (i in 0 until darr.length()) {
                val o = darr.getJSONObject(i)
                val ns = mutableListOf<String>()
                val narr = o.optJSONArray("nodes")
                if (narr != null) for (j in 0 until narr.length()) ns.add(narr.getString(j))
                diag.addLast(DiagEntry(o.optLong("at"), o.optString("pkg"), o.optString("reason"), ns))
            }
            while (diag.size > DIAG_MAX) diag.removeLast()

            val aarr = root.optJSONArray("actions")
            if (aarr != null) for (i in 0 until aarr.length()) {
                val o = aarr.getJSONObject(i)
                actions.addLast(ActionEntry(
                    o.optLong("at"),
                    o.optString("pkg"),
                    o.optString("rule"),
                    o.optString("detail"),
                    o.optString("result")
                ))
            }
            while (actions.size > ACTION_MAX) actions.removeLast()
        } catch (t: Throwable) {
            Log.w(TAG, "load stats failed", t)
        }
    }
}

/** 一次界面快照（诊断用） */
class DiagEntry(
    val at: Long,
    val pkg: String,
    val reason: String,
    val nodes: List<String>
)

/**
 * 最近动作日志的一条记录。
 *
 * detail 放命中的文案或控件 id（没有文案时写 "id:<x>"），
 * result 取值见 recordAction 的注释。
 */
class ActionEntry(
    val at: Long,
    val pkg: String,
    val rule: String,
    val detail: String,
    val result: String
)
