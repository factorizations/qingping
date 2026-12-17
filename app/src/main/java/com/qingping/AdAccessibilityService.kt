package com.qingping

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 清屏核心：无障碍服务（0.8）。
 *
 * 0.8 的核心变化是引入"开屏会话（session）"状态机，参考 Android-Touch-Helper
 * 与本项目此前踩过的坑：
 *
 * 1. **会话代替时间戳**：应用切到前台才开一个 8 秒的会话，会话内才允许识别跳过
 *    按钮；会话外的高频 content-changed 事件直接返回，既省电又杜绝了
 *    "在信息流里看到'跳过片头'被误点"的误伤。
 * 2. **温启动**：锁屏后回到同一个 App 常常会再放一次开屏广告，而部分 ROM
 *    不把 USER_PRESENT 广播投给三方应用，只能靠窗口事件推断，这里用
 *    wakeupPending 标记"锁屏窗口盖住过当前 App"。
 * 3. **点击重试两次**：第一次走 ACTION_CLICK（精准），400ms 后控件仍在改用
 *    真实手势（大量广告把按钮画在 WebView/自绘层，ACTION_CLICK 返回 true 但
 *    页面毫无反应）。
 * 4. **形态约束**：跳过按钮永远是小角标，整行整块的大按钮一律不点。
 *
 * 保守原则不变：绝不盲点屏幕坐标，所有点击都必须落在通过校验的控件上。
 */
class AdAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "QingPing"

        /** 扫描线程消息：窗口切换 / 内容变化 */
        private const val WHAT_STATE = 1
        private const val WHAT_CONTENT = 2

        /** 同一会话内两次扫描的最小间隔（content-changed 事件非常密集） */
        private const val SCAN_THROTTLE_MS = 80L

        /**
         * 会话后半段的扫描间隔。
         * 跳过按钮基本都出现在开屏后 1 秒内，前 12 次扫描已经足够密，
         * 之后继续用 120ms 全树遍历只是白白烧电，放宽到 260ms。
         */
        private const val LATE_SCAN_THROTTLE_MS = 260L

        /** 前多少次扫描用高频节流 */
        private const val FAST_SCAN_COUNT = 18

        /** 控件指纹里坐标的量化网格（像素） */
        private const val KEY_GRID = 16

        /** 一次点击失败后多久复查/重试 */
        private const val CLICK_RETRY_DELAY_MS = 260L

        /** 同一控件最多尝试次数（1 次 ACTION_CLICK + 1 次手势） */
        private const val MAX_CLICK_ATTEMPTS = 2

        /** 成功跳过后同包冷却，避免重复计数 */
        private const val CLICK_OK_COOLDOWN_MS = 2500L

        /** 误触跳转拦截的冷却 */
        private const val JUMP_COOLDOWN_MS = 5000L

        /**
         * 冷路径节流：本会话还没发现任何广告迹象时的扫描节奏。
         *
         * 绝大多数应用切换根本没有开屏广告，旧实现照样按 120ms 把整棵界面树
         * 扫满 10 秒。改成前 3 次灵敏、之后 160ms、再往后 240ms，10 秒窗口内的
         * 扫描次数从约 30 次降到 15 次上下，而开屏按钮真正出现的那 1 秒内
         * 仍然是高频。一旦扫到跳过文案 / skip 型 id / 右上角关闭，立刻转回高频。
         */
        private const val COLD_MID_THROTTLE_MS = 160L
        private const val COLD_LATE_THROTTLE_MS = 240L
        /** 冷路径前几次仍保持灵敏 */
        private const val COLD_FAST_SCANS = 3
        private const val COLD_MID_SCANS = 5
        /** 冷路径的节点预算：广度优先保证上层节点一定在预算内 */
        private const val COLD_TRAVERSE = 700

        /** 同一个包重建会话的最小间隔：防止每次窗口变化都重新开一轮扫描 */
        private const val REOPEN_COOLDOWN_MS = 3000L
        /** 刚跳过成功的包，多久之内不重建会话（让位给用户正常操作） */
        private const val SKIP_REOPEN_GUARD_MS = 8000L
        /** 跳过成功后再出现新按钮时，允许复活会话的时间窗 */
        private const val REVIVE_WINDOW_MS = 3000L

        /** 盲点兜底：一次会话最多点几次、最早什么时候开始点、两次之间隔多久 */
        private const val MAX_BLIND_TAPS = 4
        private const val BLIND_TAP_MIN_DELAY_MS = 1200L
        private const val BLIND_TAP_COOLDOWN_MS = 900L
        /** 判定"图片广告页"的可见文字节点上限 */
        private const val BLANK_TEXT_LIMIT = 4

        private const val MAX_TRAVERSE = 1500
        private const val MAX_ANCESTOR_DEPTH = 8

        /**
         * 可点击祖先的尺寸上限（相对屏幕）。
         * 广告页最常见的坑：跳过按钮外面套着一个整屏可点击容器，点它等于
         * 点广告本身，直接跳转到落地页。超过这个尺寸的祖先一律不点。
         */
        private const val MAX_CLICK_W_RATIO = 0.85f
        private const val MAX_CLICK_H_RATIO = 0.35f

        @Volatile
        var instance: AdAccessibilityService? = null
            private set

        val running: Boolean get() = instance != null

        /**
         * 用户正停在清屏主界面上。
         * 主界面和本服务同进程，界面动画期间再去遍历无障碍树只会互相拖慢，
         * 由 MainActivity 的 onResume/onPause 置位。
         */
        @Volatile
        var paused: Boolean = false
    }

    /** 一次"开屏时段"。应用每次切到前台新建一个，超时或成功即失效。 */
    private class Session(val pkg: String, val warm: Boolean) {
        val startedAt: Long = System.currentTimeMillis()
        var lastScanAt: Long = 0L
        var scanCount: Int = 0

        /** 已尝试点击的控件次数，键由控件特征拼成 */
        val attempts = HashMap<String, Int>()

        /** 已确认跳过成功，本会话不再扫描 */
        var done: Boolean = false
        /** 成功后仍保留会话：若同一屏又冒出跳过按钮，可以重新激活 */
        var revivable: Boolean = false
        /** 最后一次成功跳过的时刻，用于限制重新激活的时机 */
        var lastOkAt: Long = 0L

        /**
         * 本会话是否已经看到过"广告迹象"（跳过文案 / skip 型控件 id / 右上角关闭）。
         *
         * 为什么需要它：绝大多数应用切换根本没有开屏广告，但旧实现照样按
         * 120ms 的节奏把整棵界面树扫满 8 秒——每天几十上百次切换，全是白扫。
         * 有迹象就保持灵敏，没迹象就逐级放缓，省下来的正是这部分 CPU 时间。
         */
        var hints: Int = 0

        /** 本次扫描允许访问的节点上限 */
        var budget: Int = 0
        /** 诊断用：这一次扫描里"文案命中了但被规则拒掉"的候选摘要 */
        var rejected: String? = null
        /** 诊断用：被拒候选每会话只记一次 */
        var rejectedLogged: Boolean = false
        /** 盲点兜底已尝试次数与上次时间 */
        var blindTaps: Int = 0
        var lastBlindTapAt: Long = 0L
        /** 诊断快照：本会话已抓几张、上次抓的时间 */
        var diagCount: Int = 0
        var lastDiagAt: Long = 0L
        /** 已排了一次"节流结束后补扫"，避免重复排队 */
        var rescanQueued: Boolean = false
    }

    /**
     * 扫描全部跑在独立线程上。
     *
     * 无障碍事件回调本来在主线程，而一次全树遍历要访问上千个节点、每个节点
     * 都是跨进程调用，遇到大页面能占住主线程几百毫秒。主界面恰好和本服务
     * 同进程，用户点开清屏时就会被这次遍历堵住——这就是"切过来卡几秒"的来源。
     * 挪到 HandlerThread 后，主线程只负责把事件投递过来。
     */
    private var scanThread: HandlerThread? = null
    private var scanHandler: Handler = Handler(Looper.getMainLooper())
    private val cooldowns = HashMap<String, Long>()

    @Volatile private var session: Session? = null
    private var lastForegroundPkg = ""

    /** 锁屏窗口盖住过当前 App，下次同包回来按温启动处理 */
    private var wakeupPending = false

    /**
     * 系统界面（通知栏 / 最近任务）出现过（0.9.21）。
     * 用来到达同包时判断"这是一次从系统界面返回的前台重入"。
     */
    private var returnedViaSystemUi = false

    /** 上一次以"跳过成功"结束的包，用于抑制同包会话的立即重建 */
    private var lastSkippedPkg = ""

    private var screenW = 0f
    private var screenH = 0f
    private var keyguard: KeyguardManager? = null
    private var power: PowerManager? = null

    /**
     * 按当前方向重新取一次屏幕尺寸（0.9.19）。
     *
     * 旧实现只在 onServiceConnected 里取一次，而 AccessibilityService 是长驻的。
     * 用户横屏看视频 / 玩游戏之后再回某个应用，screenW/screenH 仍是竖屏值，
     * 于是所有按比例做的判定全部错位：
     *
     * - isPlausibleButton（55%×12%）→ 横屏下正常跳过按钮被判形态不合格，漏拦；
     * - ancestorSizeOk（85%×35%）→ 合格的祖先被拒，点击退化成手势；
     * - inTopRight（left > 屏宽一半）→ 「×」通道整体失效；
     * - tryBlindTap（92%/5.5%）→ 点到屏幕中部。
     *
     * 尺寸变化是低频事件（只有转屏才会变），所以按值比较后再赋值，
     * 避免每次扫描都写 volatile 字段。
     */
    private fun refreshScreenSize() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        if (w > 0f && h > 0f && (w != screenW || h != screenH)) {
            screenW = w
            screenH = h
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppPrefs.serviceEverEnabled = true
        refreshScreenSize()
        keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (scanThread == null) {
            val t = HandlerThread("qp-scan")
            t.start()
            scanThread = t
            scanHandler = Handler(t.looper, object : Handler.Callback {
                override fun handleMessage(msg: Message): Boolean {
                    try {
                        if (msg.what == WHAT_STATE) handleWindowState(msg.obj as WindowStateEvent)
                        else handleWindowContent()
                    } catch (t2: Throwable) {
                        Log.w(TAG, "dispatch", t2)
                    }
                    return true
                }
            })
        }
        Log.i(TAG, "accessibility service connected, screen=" + screenW + "x" + screenH)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scanHandler.removeCallbacksAndMessages(null)
        session = null
        scanThread?.quitSafely()
        scanThread = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        // 主线程只做分派：真正的遍历、点击都放到扫描线程，避免和界面抢主线程。
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // 内容变化事件在列表滑动、视频播放时每秒能来几十次，而处理函数
            // 根本不看事件内容、只当"该看一眼"用。合并成一个待处理信号，
            // 扫描线程忙的时候不会积压出一长串早就过期的扫描任务。
            if (!scanHandler.hasMessages(WHAT_CONTENT)) scanHandler.sendEmptyMessage(WHAT_CONTENT)
        } else {
            // 0.9.19：在主线程就把要用的字段抽成不可变数据再投递。
            //
            // 旧实现直接把 AccessibilityEvent 对象传过 Handler 边界。系统侧对这
            // 个对象的回收时机不由应用控制，onAccessibilityEvent 返回后其字段
            // 可能已经被清空——扫描线程再读就是空值，表现为这次事件白丢。
            // 这里只取 packageName / className 两个真正要用的字段，零额外开销。
            val pkg = try { e.packageName?.toString() } catch (_: Throwable) { null }
            val cls = try { e.className?.toString() } catch (_: Throwable) { null }
            if (pkg.isNullOrEmpty()) return
            val msg = Message.obtain(scanHandler, WHAT_STATE, WindowStateEvent(pkg, cls))
            scanHandler.sendMessage(msg)
        }
    }

    /** 从 AccessibilityEvent 抽出来的不可变快照，跨线程安全 */
    private class WindowStateEvent(val pkg: String, val cls: String?)

    // ---------- 窗口事件：会话的开关都只发生在这里 ----------

    private fun handleWindowState(ev: WindowStateEvent) {
        val pkg = ev.pkg
        val cls = ev.cls
        val now = System.currentTimeMillis()

        // 1) 系统栏与锁屏：状态栏、导航栏、锁屏界面都归 systemui
        if (pkg == "android" || pkg == "com.android.systemui") {
            if (isScreenLockedOrOff()) {
                // 锁屏：记住"当前 App 被盖住了"，解锁回来就是一次温启动
                wakeupPending = true
                endSession("lock")
            } else {
                // 0.9.21：从通知栏 / 最近任务面板回到应用时，系统只发 systemui 的
                // 窗口事件，包名不会变化。标记一下，让 6.2 能把"回到同一个包"
                // 当作一次重新前台来开会话（旧实现整段时间不再扫描）。
                returnedViaSystemUi = true
            }
            // 下拉通知栏、调音量：用户只是临时看了眼面板，会话必须活着。
            // 否则开屏广告期间顺手拉一下通知栏，这次广告就再也跳不掉了。
            return
        }

        // 2) 自己的界面：会话直接作废，用户已经回到清屏了
        if (pkg == packageName) {
            endSession("self")
            return
        }

        // 3) 系统弹层（权限框、安装器、系统 Dialog）：既不算前台切换，也不打断会话。
        //    这里必须是精确名单，不能用 com.android. 前缀——那样会把 Chrome 也算进来。
        if (isTransientWindow(pkg) || isSystemClass(cls)) return

        // 3.5) 免拦截名单：这个应用里清屏彻底闭嘴。
        //
        // 必须排在"包名变了 → 开会话"之前。用户反馈的典型场景就是 QQ 转发图片：
        // 转发页本身就是"标题 + 右上角 ×"的形态，和无文字开屏广告在无障碍树里
        // 几乎没有区别，一旦被当成开屏页扫描，点中的那个 × 就把转发面板关掉了。
        // 这类界面没有可靠的形态特征可以区分，所以用一个用户可编辑的硬名单兜住，
        // 代价是这些应用的开屏广告不再自动跳过——用户自己权衡，默认不豁免任何应用。
        //
        // 顺手清掉可能残存的会话：用户可能是会话进行中才把应用加进名单的。
        if (AppPrefs.isExempt(pkg)) {
            lastForegroundPkg = pkg
            if (session?.pkg == pkg) endSession("exempt")
            return
        }

        // 4) 包名变了 = 新的一次前台切换
        if (pkg != lastForegroundPkg) {
            val from = lastForegroundPkg
            // 源 App 的会话要在 endSession 之前留住：跳转拦截要靠它判断
            // "这次切走是不是从开屏广告里被弹出去的"
            val fromSession = session
            lastForegroundPkg = pkg
            endSession("switch")

            // 4.1 误触跳转拦截：落地页属于名单 -> 自动返回
            //
            // 安全阀：只拦"刚从某个 App 的开屏窗口里被弹走"这一种。
            // 摇一摇广告无一例外发生在开屏刚起来的几秒内，这个条件能覆盖住；
            // 而用户自己从桌面点开淘宝、京东时源 App 没有会话，不会被返回——
            // 少了这道闸，开了自动返回就等于废掉这些 App。
            if (AppPrefs.autoBackEnabled && RuleEngine.isJumpTarget(pkg) &&
                fromSession != null && !fromSession.done && !AppPrefs.isExempt(from) &&
                now - fromSession.startedAt < RuleEngine.SPLASH_WINDOW_MS &&
                shouldFire("jump:" + pkg, now, JUMP_COOLDOWN_MS)
            ) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                StatsStore.record(pkg, "jump", from)
                StatsStore.recordAction(pkg, "jump", from, "jump")
                Log.i(TAG, "auto-back escape jump: " + pkg + " (from=" + from + ")")
                return
            }

            if (isIgnoredPkg(pkg)) {
                wakeupPending = false
                return
            }

            // 4.2 广告 SDK 全屏页：直接关掉，不必等会话
            if (AppPrefs.adActivityEnabled && cls != null && RuleEngine.isAdActivity(cls) &&
                shouldFire("close:" + pkg + ":" + cls, now, CLICK_OK_COOLDOWN_MS)
            ) {
                if (!clickCloseButton()) performGlobalAction(GLOBAL_ACTION_BACK)
                StatsStore.record(pkg, "close", from)
                StatsStore.recordAction(pkg, "close", cls ?: "-", "close")
                Log.i(TAG, "closed ad activity: " + cls)
                return
            }

            startSession(pkg, false, cls)
            return
        }

        // 5) 同一个包：先看是不是锁屏解锁后的温启动
        if (wakeupPending && !isScreenLockedOrOff()) {
            wakeupPending = false
            if (!isIgnoredPkg(pkg)) {
                Log.i(TAG, "warm start of " + pkg + ", reopen skip session")
                endSession("warm-start")
                startSession(pkg, true, cls)
            }
            return
        }

        // 6) 会话已经结束，但同一个包又来了窗口事件：应用内页面切换
        //    （换 Activity、关弹窗、关图片等），**不是**一次新的前台进入。
        //
        // 0.9.20：以前这里会在会话为空时重建一个新的 10 秒会话（3 秒冷却）。
        // 后果是用户在应用里正常翻页、关图片、切 Activity 时也被当成"可能又放
        // 开屏了"，重新扫描并命中界面上的「跳过 / 关闭 / ×」——这就是"正常使用
        // 中被自动跳过"误触的根源。
        //
        // 0.9.21：完全删掉同包重建又漏掉了两种真实重新前台的场景——
        //   a) 从通知栏/最近任务回到同一个应用（systemui 事件提前返回，
        //      lastForegroundPkg 仍是该应用，包名不会变）；
        //   b) 会话超时后，同包内又拉起一个广告 SDK 全屏 Activity。
        // 现在：b) 在会话为空的分支里单独处理（不依赖会话）；
        // a) 用 returnedViaSystemUi 标记检测（systemui 显示过后再回到同一个包）。
        if (session == null) {
            // 6.1 广告 SDK 全屏 Activity：本身就有明确类名前缀，与是否还在
            //     开屏窗口内无关，会话超时后同样要关（0.9.21 修复 0.9.20 的漏关）。
            if (AppPrefs.adActivityEnabled && cls != null && RuleEngine.isAdActivity(cls) &&
                shouldFire("close:" + pkg + ":" + cls, now, CLICK_OK_COOLDOWN_MS)
            ) {
                if (!clickCloseButton()) performGlobalAction(GLOBAL_ACTION_BACK)
                StatsStore.record(pkg, "close", pkg)
                StatsStore.recordAction(pkg, "close", cls ?: "-", "close")
                Log.i(TAG, "closed ad activity (no session): " + cls)
                return
            }
            // 6.2 从系统界面（通知栏 / 最近任务）回到同一个包 = 一次重新前台。
            if (returnedViaSystemUi && !isIgnoredPkg(pkg) && !isTransientWindow(pkg)) {
                returnedViaSystemUi = false
                Log.i(TAG, "reenter same pkg via system ui: " + pkg)
                startSession(pkg, true, cls)
                return
            }
            return
        }

        // 7) 同包内换了 Activity，会话保持：很多 App 是先起主界面再拉起广告页
        val s = session
        if (s != null && s.pkg == pkg) {
            // 6.1 广告 SDK 的全屏 Activity 往往在主界面之后才被拉起，
            //     所以要在这个分支也认一次，不能只在跨包切换时认。
            if (AppPrefs.adActivityEnabled && cls != null && RuleEngine.isAdActivity(cls) &&
                shouldFire("close:" + pkg + ":" + cls, now, CLICK_OK_COOLDOWN_MS)
            ) {
                if (!clickCloseButton()) performGlobalAction(GLOBAL_ACTION_BACK)
                StatsStore.record(pkg, "close", pkg)
                StatsStore.recordAction(pkg, "close", cls ?: "-", "close")
                Log.i(TAG, "closed ad activity in-package: " + cls)
                endSession("ad-activity")
                return
            }
            scheduleRescan(s, 150L, true)
        }
    }

    private fun handleWindowContent() {
        // 快速路径：content-changed 是所有事件里最密集的，没有会话时
        // 连包名都不取，直接返回。
        val s = session ?: return
        if (s.done) return
        scanNow(s)
    }

    // ---------- 会话生命周期 ----------

    private fun startSession(pkg: String, warm: Boolean, cls: String? = null) {
        if (!AppPrefs.splashSkipEnabled) return
        // 免拦截应用永不开会话。handleWindowState 已经挡了一层，这里再兜一层：
        // "这个应用到底会不会被碰"只有一个答案，越少分支越好推理。
        if (AppPrefs.isExempt(pkg)) return
        val s = Session(pkg, warm)
        // 目标 Activity 本身就是广告 SDK 的全屏页：这是最强的广告信号，
        // 不需要等遍历到跳过按钮才承认，直接按"有迹象"跑满频率。
        if (cls != null && RuleEngine.isAdActivity(cls)) s.hints = 2
        session = s
        Log.i(TAG, "skip session start: " + pkg + " warm=" + warm)

        // 立刻扫一次。这里用 force：startSession 刚把 lastScanAt 设为 0，
        // 但紧接着窗口里就会涌入大量 content-changed 事件，若第一次扫描
        // 就被节流挡下，实际首扫要等到几十毫秒之后——开屏按钮很可能已经
        // 出现却还没人看。force 保证"窗口一变就立刻看一眼"。
        scanNow(s, force = true)

        // 递增间隔补扫：rootInActiveWindow 在切换动画期间可能还是旧窗口
        // 前 1 秒是跳过按钮出现的高峰期，密集补扫；之后逐级放宽。
        // 定时补扫是"content-changed 不来"时的兜底——部分广告页渲染完后
        // 就不再发内容变化事件，只靠事件驱动会一直空等。
        // 前 1.2 秒是广告从"窗口出现"到"渲染出按钮"的区间，也是最容易被
        // 节流挡掉的区间。这里按 70ms 起步加密到 1100ms，覆盖得不留空档；
        // 之后逐级放宽，靠 content-changed 事件兜底。
        // 前 1.2 秒按 90ms 步进密集覆盖（跳过按钮就在这个区间出现），
        // 之后拉稀——后半段有 content-changed 事件兜底，不需要再逐档补扫。
        val delays = longArrayOf(
            90L, 180L, 270L, 360L, 450L, 540L, 640L, 740L, 850L, 970L, 1100L, 1240L,
            1600L, 2100L, 2800L, 3800L, 5200L, 7000L
        )
        for (d in delays) {
            scanHandler.postDelayed({
                try {
                    if (session === s) scanNow(s)
                } catch (t: Throwable) {
                    Log.w(TAG, "rescan", t)
                }
            }, d)
        }

        if (AppPrefs.diagnosticsEnabled) scheduleDiag(s)

        // 会话到期自动关闭：超过开屏时段就不再认"跳过"
        scanHandler.postDelayed({
            try {
                if (session === s) endSession("timeout")
            } catch (t: Throwable) {
                Log.w(TAG, "session timeout", t)
            }
        }, RuleEngine.SPLASH_WINDOW_MS)
    }

    /**
     * 独立于扫描的诊断采集。
     *
     * 之前的采集只挂在"这一轮没找到跳过按钮"的分支里，于是出现两个死角：
     * 找到了但点不动（走 tryClick）不采集；hints 已置位提前返回也不采集。
     * 结果就是想看现场时快照是空的。改成会话开始后按时序固定抓，
     * 不管这一轮有没有命中都抓，才能真正反映广告页长什么样。
     */
    private fun scheduleDiag(s: Session) {
        val times = longArrayOf(250L, 800L, 1500L, 2400L, 3500L)
        for (t in times) {
            scanHandler.postDelayed({
                try {
                    if (session === s && AppPrefs.diagnosticsEnabled) {
                        s.diagCount++
                        StatsStore.recordDiag(s.pkg, "snap#" + s.diagCount + "@" + t, dumpTree(maxNodes = 80))
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "diag", e)
                }
            }, t)
        }
    }

    private fun endSession(reason: String) {
        val s = session ?: return
        session = null
        // 记录刚结束的包：同一个 App 在冷却期内重放广告时不再立刻重开，
        // 避免一个已经在猛刷窗口事件的页面上反复起停会话。
        if (reason == "success") lastSkippedPkg = s.pkg
        Log.i(TAG, "skip session end: " + s.pkg + " reason=" + reason + " scans=" + s.scanCount)
    }

    private fun scheduleRescan(s: Session, delay: Long, force: Boolean = false) {
        scanHandler.postDelayed({
            try {
                if (session === s) scanNow(s, force)
            } catch (t: Throwable) {
                Log.w(TAG, "rescan", t)
            }
        }, delay)
    }

    // ---------- 扫描与点击 ----------

    private fun scanNow(s: Session, force: Boolean = false) {
        if (session !== s) return
        // 用户在会话进行中才把这个应用加进免拦截名单：立刻停手。
        if (AppPrefs.isExempt(s.pkg)) return
        // 每次扫描前刷新一次屏幕尺寸，转屏后所有比例判定才不会错位（0.9.19）。
        // 尺寸没变时这一步只做两次字段比较，开销可忽略。
        refreshScreenSize()
        // 用户正停在清屏自己的界面上时不必扫描，少一次就少一次主线程/CPU 争用。
        if (paused) return
        if (s.done) {
            // 已成功跳过。但分段播放的开屏广告（跳完一段又来一段）需要机会，
            // 所以在成功后的 3 秒内仍允许扫描——注意这里**不做预检**：
            // 预检本身要整树遍历一遍，等于每次扫描翻倍，直接继续往下走即可，
            // 真扫到新按钮的话 verify 会正常处理并再次计数。
            if (!s.revivable) return
            if (System.currentTimeMillis() - s.lastOkAt > REVIVE_WINDOW_MS) return
            s.done = false
            s.revivable = false
            Log.i(TAG, "session revived: " + s.pkg)
        }
        if (!AppPrefs.splashSkipEnabled) return

        val now = System.currentTimeMillis()
        // 三档节流：确认有广告迹象就保持灵敏；只是"路过某个应用"就逐级放缓。
        // content-changed 事件在视频、列表、键盘弹起时非常密集，8 秒窗口里
        // 能触发几十次扫描，冷路径的降频是这次优化里省电最多的一处。
        val throttle = when {
            s.hints > 0 -> if (s.scanCount < FAST_SCAN_COUNT) SCAN_THROTTLE_MS else LATE_SCAN_THROTTLE_MS
            s.scanCount < COLD_FAST_SCANS -> SCAN_THROTTLE_MS
            s.scanCount < COLD_FAST_SCANS + COLD_MID_SCANS -> COLD_MID_THROTTLE_MS
            else -> COLD_LATE_THROTTLE_MS
        }
        // force：点击失败后的复查不能等节流，否则这次重试会被自己的
        // 120ms 间隔挡掉，两次尝试额度用完之后就再也不会重试了。
        // force 时也不累加 scanCount —— 重试不应该吃掉"高频额度"。
        if (!force) {
            if (now - s.lastScanAt < throttle) {
                // 关键：被节流挡掉的这次不能就这么丢了。
                // 广告渲染完成的那个事件往往正好落在节流窗口里，丢掉之后
                // 只能干等下一个定时补扫 —— 这就是"看起来慢半拍"的主因。
                // 这里改成把扫描推迟到节流窗口结束的那一刻，最多等一个 throttle。
                if (!s.rescanQueued) {
                    s.rescanQueued = true
                    val wait = throttle - (now - s.lastScanAt)
                    scanHandler.postDelayed({
                        s.rescanQueued = false
                        scanNow(s)
                    }, wait.coerceAtLeast(20L))
                }
                return
            }
            s.scanCount++
        }
        s.lastScanAt = now

        // 冷路径同时收紧遍历预算：没有迹象时没必要每次都把 1500 个节点翻一遍。
        // 广度优先保证最可能命中跳过按钮的上层节点一定在预算之内。
        s.budget = if (s.hints > 0 || s.scanCount <= COLD_FAST_SCANS) MAX_TRAVERSE else COLD_TRAVERSE

        s.rejected = null
        val node = findSkipNodeInAnyWindow(s)
        if (node == null) {
            tryBlindTap(s)
            if (AppPrefs.diagnosticsEnabled && s.rejected != null && !s.rejectedLogged) {
                s.rejectedLogged = true
                StatsStore.recordDiag(s.pkg, "rejected", listOf("by-rule: " + s.rejected!!))
            }
            // 快照由 scheduleDiag 按时序统一采集，这里不再重复抓，
            // 否则两条路径抢同一个容量、真正的现场反而被挤掉。
            return
        }
        tryClick(s, node)
    }

    /**
     * 在所有窗口里找跳过控件。
     *
     * 开屏广告常由广告 SDK 在独立窗口（甚至独立进程）里渲染，
     * rootInActiveWindow 拿到的可能不是广告那一层，所以活动窗口找不到时
     * 还要遍历窗口列表。
     */
    private fun findSkipNodeInAnyWindow(s: Session): AccessibilityNodeInfo? {
        var scannedActive = false
        val active = safeRoot()
        if (active != null) {
            // 名单里的应用连活动窗口都不扫。
            //
            // 这里原来漏过一个口子：会话属于上一个应用（比如刚跳过 A 的开屏），
            // 而"切到 B"的窗口事件还在主线程队列里没投递到扫描线程，
            // 这段时间活动窗口可能已经是名单里的应用了。此时若照常扫它的界面，
            // 名单在这几十毫秒里等于没生效。
            if (!AppPrefs.isExempt(active.packageName?.toString() ?: "")) {
                findSkipNode(active, s, s.budget)?.let { return it }
            }
            scannedActive = true
        }
        // 什么时候值得再去翻其它窗口？
        //
        // 0.9.19 曾用「活动窗口包名不一致或 looksLikeImageAd()（可见文字 ≤ 4）」
        // 作为放行条件，但后者在正常应用里也很容易成立——图库、视频播放器、
        // 游戏加载页、相机预览都文字极少，于是每次扫描都多翻一遍全部窗口，
        // 命中别处的「关闭 / ×」造成误触。
        //
        // 0.9.20 收紧：只在「活动窗口包名 ≠ 会话包名」时去翻其它窗口。
        // 这正是广告 SDK 独立进程窗口的典型特征；正常同包页面不会再被
        // 全窗口扫描波及。
        if (scannedActive && s.hints == 0) {
            val activePkg = active?.packageName?.toString()
            val pkgMismatch = activePkg != null && activePkg != s.pkg
            if (!pkgMismatch) return null
        }
        val list = try { windows } catch (_: Throwable) { null } ?: return null
        for (w in list) {
            try {
                val wr = w.root ?: continue
                // 活动窗口在上面已经整树扫过一遍，这里再扫一次纯属重复。
                if (scannedActive && w.isActive) continue
                // 关键放宽：广告 SDK 常在**独立进程**里渲染开屏页，窗口包名
                // 既不等于宿主包名、也不是活动窗口。旧逻辑直接 continue，
                // 于是"广告明明在屏幕上、就是扫不到"。现在除了明确属于
                // 桌面/输入法/系统 UI 的窗口，其余都扫一遍。
                if (!w.isActive && isWindowNotWorthScanning(wr.packageName?.toString())) continue
                // 免拦截应用自己的窗口也不碰：转发面板、分享弹层、图片预览都是它的窗口
                if (AppPrefs.isExempt(wr.packageName?.toString() ?: "")) continue
                findSkipNode(wr, s, s.budget)?.let { return it }
            } catch (_: Throwable) {
                // 窗口可能随时销毁，忽略
            }
        }
        return null
    }

    /**
     * 图片广告的盲点兜底。
     *
     * 触发条件刻意收得很紧，宁可漏也不能乱点：
     * 1. 用户显式开启；
     * 2. 会话开始 1.2 秒之后（广告得先渲染出来）；
     * 3. 整个界面可见文字不超过 4 个、且其中没有"跳过"类文案——
     *    正常应用页面动辄几十个文字节点，这个条件只会在纯图片 / 纯视频
     *    广告页成立；
     * 4. 一次会话最多 4 次，两次之间至少隔 900ms。
     *
     * 点位默认取屏幕右上角 92% / 5.5%，工信部的开屏广告规范要求
     * 跳过按钮落在该区域，命中率最高。
     */
    private fun tryBlindTap(s: Session) {
        if (!AppPrefs.blindTapEnabled) return
        if (s.blindTaps >= MAX_BLIND_TAPS) return
        if (screenW <= 0f || screenH <= 0f) return
        val now = System.currentTimeMillis()
        if (now - s.startedAt < BLIND_TAP_MIN_DELAY_MS) return
        if (now - s.lastBlindTapAt < BLIND_TAP_COOLDOWN_MS) return
        if (!looksLikeImageAd()) return

        s.blindTaps++
        s.lastBlindTapAt = now
        val x = screenW * AppPrefs.blindTapX
        val y = screenH * AppPrefs.blindTapY
        if (!tap(x, y)) return
        Log.i(TAG, "blind tap #" + s.blindTaps + " " + s.pkg + " @" + x.toInt() + "," + y.toInt())
    }

    /** 界面是不是"一张图，几乎没有文字"（= 图片 / 视频广告页） */
    private fun looksLikeImageAd(): Boolean {
        val acc = IntArray(2)
        val wins = try { windows } catch (_: Throwable) { null }
        if (wins != null) {
            for (w in wins) {
                try {
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString()
                    // 状态栏和导航栏自带时间、电量等文字，不能算进广告页
                    if (pkg == "android" || pkg == "com.android.systemui") continue
                    scanLabels(root, 0, acc)
                } catch (_: Throwable) { }
                if (acc[0] > BLANK_TEXT_LIMIT || acc[1] > 0) return false
            }
        } else {
            val root = safeRoot() ?: return false
            scanLabels(root, 0, acc)
        }
        return acc[0] <= BLANK_TEXT_LIMIT && acc[1] == 0
    }

    /** 统计可见文字节点数（acc[0]）与其中"跳过"类文案数（acc[1]） */
    private fun scanLabels(n: AccessibilityNodeInfo, depth: Int, acc: IntArray) {
        if (acc[0] > BLANK_TEXT_LIMIT || acc[1] > 0) return
        val label = labelOfNode(n)
        if (label.isNotEmpty() && n.isVisibleToUser) {
            acc[0]++
            if (RuleEngine.isSkipText(label)) acc[1]++
        }
        if (depth >= 14) return
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            scanLabels(c, depth + 1, acc)
            if (acc[0] > BLANK_TEXT_LIMIT || acc[1] > 0) return
        }
    }

    /** 判断跳过控件是否已从界面上消失（= 广告真的被跳过了） */
    private fun skipGone(s: Session): Boolean = findSkipNodeInAnyWindow(s) == null

    /**
     * 查找"跳过"控件（0.8 重写）。
     *
     * 命中条件按顺序：
     * 1. 文案命中白名单且不命中黑名单（含去掉分隔符/零宽字符后的宽松匹配）；
     * 2. 或 view id 含 skip（文案不得命中黑名单，防 "跳过片头" 这类 id）；
     * 3. 或开屏场景下命中"关闭/×"补充文案（且位于右上角）。
     *
     * 命中后优先返回形态合格（小角标）且能找到可点击祖先的控件；
     * 形态不合格的先记作兜底候选，遍历结束还没有更好的才用它。
     */
    private fun findSkipNode(
        root: AccessibilityNodeInfo,
        s: Session? = null,
        budget: Int = MAX_TRAVERSE
    ): AccessibilityNodeInfo? {
        // 广度优先，而不是深度优先。
        //
        // 开屏广告的跳过按钮几乎总在界面上层（广告容器自己的标题栏），
        // 深度优先会先一路钻到最深处——那里往往是信息流列表的叶子节点，
        // 白白消耗掉遍历预算。逐层展开后，同样的预算能覆盖到更多浅层节点：
        // 有广告时更早命中，没广告时也在更少的节点上就耗完预算退出。
        val level = ArrayDeque<AccessibilityNodeInfo>()
        val nextLevel = ArrayDeque<AccessibilityNodeInfo>()
        level.add(root)
        var count = 0
        var fallback: AccessibilityNodeInfo? = null
        // 整个遍历复用同一个 Rect。原来每到一个节点就 new 一个，一次扫描
        // 上千个节点就是上千个短命对象，红米这类高刷机型上 GC 抖动很影响手感。
        val r = Rect()

        while (count < budget) {
            if (level.isEmpty()) {
                if (nextLevel.isEmpty()) break
                level.addAll(nextLevel)
                nextLevel.clear()
            }
            val n = level.removeFirst()
            count++

            val label = labelOfNode(n)
            val childCount = n.childCount

            // ---- 先做不产生 IPC 的文案判定 ----
            // text / contentDescription 在取的那一刻就已经拿到了，纯字符串正则；
            // 而 getBoundsInScreen、isVisibleToUser、viewIdResourceName 全是跨进程调用，
            // 必须推迟到"确实可能是目标"之后再调。开屏界面里带「跳过」字样的节点
            // 通常只有个位数，这一条能把每次扫描的 IPC 次数砍掉一个数量级。
            val textHit = label.isNotEmpty() && RuleEngine.isSkipText(label)
            val closeHit = label.isNotEmpty() && RuleEngine.isSplashCloseText(label)
            val idHit = if (textHit || closeHit) false else {
                RuleEngine.isSkipId(n.viewIdResourceName) && !RuleEngine.isExcludedText(label)
            }
            // 文案被拆成多个子节点的场景："跳" + "过"、"跳过" + "3s"。
            // 要求容器自己不带文案：带文案的节点走上面的常规通道就够了，
            // 否则界面上每个两三个子控件的布局容器都要取一次坐标，等于没优化。
            val compositeCand = !textHit && !idHit && !closeHit && label.isEmpty() &&
                fallback == null && childCount in 2..4

            if (textHit || idHit || closeHit || compositeCand) {
                n.getBoundsInScreen(r)
                // 不用 isVisibleToUser 单独剪枝：开屏广告刚出现的一两帧里系统还没算完
                // 可见性，会被判成不可见，而这时恰恰是最佳点击时机。
                val usable = n.isVisibleToUser || (!r.isEmpty && r.width() > 0 && r.height() > 0)
                // 「关闭」类文案还必须在右上角，否则是页面中间的普通关闭按钮
                val topRight = closeHit && inTopRight(r)
                // 顺带记录"这一页确实有广告迹象"。不额外花任何 IPC——坐标本来就要取。
                // 「关闭」几乎每个页面都有，只有落在右上角才算数。
                if (s != null && s.hints == 0 && usable && (textHit || idHit || topRight)) {
                    // 从"冷"转"热"时把扫描计数归零：高频额度重新给满，
                    // 否则一个已经冷跑到第 10 次会话突然发现广告迹象，
                    // 剩下的 2 次额度用完之后就被按 350ms 慢慢扫了。
                    s.hints = 1
                    s.scanCount = 0
                }
                if (usable && (!closeHit || topRight)) {
                    if (textHit || idHit || closeHit) {
                        val plausible = RuleEngine.isPlausibleButton(r.width(), r.height(), screenW, screenH)
                        if (clickableChain(n) != null) {
                            // 有"可点击且尺寸合理"的祖先：ACTION_CLICK 最稳，直接交出去
                            if (plausible) return n
                            if (fallback == null) fallback = n
                        } else if (!plausible && s != null && s.rejected == null) {
                            // 文案明明命中，尺寸却超出"小角标"约束，多半是
                            // 整屏可点击容器带上了"跳过"文案。记下来，下次看诊断就知道
                            // 不是没找到，而是被形态约束挡了。
                            s.rejected = "label=" + label.take(24) +
                                " id=" + (n.viewIdResourceName ?: "-") +
                                " size=" + r.width() + "x" + r.height() +
                                " screen=" + screenW.toInt() + "x" + screenH.toInt()
                        } else if (plausible && fallback == null) {
                            // 文案明确是"跳过"、尺寸也是小角标，却在整条祖先链上都找不到
                            // clickable —— 这类按钮很多是自定义 View 直接画出来的，或者
                            // clickable 挂在一个尺寸超限的整屏容器上。旧实现到这里就放弃，
                            // 结果就是"明明看见跳过按钮却点不动"。改成记作兜底候选，交给
                            // tryClick 用手势点它自己的中心。
                            fallback = n
                        }
                    }
                    if (compositeCand) {
                        val texts = collectChildLabels(n)
                        if (texts != null && RuleEngine.isCompositeSkipText(texts) && clickableChain(n) != null) {
                            if (s != null && s.hints == 0) { s.hints = 1; s.scanCount = 0 }
                            if (RuleEngine.isPlausibleButton(r.width(), r.height(), screenW, screenH)) return n
                            fallback = n
                        }
                    }
                }
            }

            if (childCount > 0) {
                for (i in 0 until childCount) {
                    n.getChild(i)?.let { nextLevel.add(it) }
                }
            }
        }
        return fallback
    }

    /** 收集容器的直接子节点文案；有任何空子节点或总长过大就放弃拼接 */
    private fun collectChildLabels(parent: AccessibilityNodeInfo): List<String>? {
        val out = ArrayList<String>(parent.childCount)
        var total = 0
        for (i in 0 until parent.childCount) {
            val c = parent.getChild(i) ?: return null
            val t = labelOfNode(c)
            if (t.isEmpty()) return null
            total += t.length
            if (total > 24) return null
            out.add(t)
        }
        return if (out.size >= 2) out else null
    }

    /**
     * 执行跳过（0.8 重写）。
     *
     * 每个控件最多尝试两次：第一次 ACTION_CLICK，260ms 后仍在则用手势再来一次。
     * 只有确认控件消失才计入统计，避免"点了但没关"的虚高数字。
     */
    private fun tryClick(s: Session, node: AccessibilityNodeInfo) {
        val okKey = "ok:skip:" + s.pkg
        val now = System.currentTimeMillis()
        // 冷却判断必须排在消耗尝试次数之前，否则冷却期内白白烧掉一次机会
        if (now - (cooldowns[okKey] ?: 0L) < CLICK_OK_COOLDOWN_MS) return

        val key = clickKey(node)
        val tried = s.attempts[key] ?: 0
        if (tried >= MAX_CLICK_ATTEMPTS) return
        s.attempts[key] = tried + 1

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val label = labelOfNode(node)

        if (tried == 0) {
            val clicked = actionClick(node)
            if (!clicked) {
                if (bounds.isEmpty) {
                    Log.i(TAG, "skip: no click path yet " + s.pkg + " text=" + label)
                    return
                }
                if (!safeTap(node)) return
            }
        } else {
            if (bounds.isEmpty) return
            if (!safeTap(node)) return
        }

        // 动作日志：先记一条"发起点击"，verify 时再记结果。
        // 同一控件两次尝试就是两条——重试本身也是需要能看见的信息。
        StatsStore.recordAction(
            s.pkg, "skip",
            if (label.isNotEmpty()) label.take(24) else "id:" + (node.viewIdResourceName ?: "-"),
            "click"
        )

        // 把 id 也打出来：很多开屏按钮只有图标没有文字，text 是空的，
        // 只打 text 会让人以为"什么都没匹配到"，实际是靠 skip 型 id 命中的。
        Log.i(TAG, "skip: click attempt " + (tried + 1) + " on " + s.pkg +
            " text=" + label + " id=" + (node.viewIdResourceName ?: "-") +
            " size=" + bounds.width() + "x" + bounds.height() +
            " clickable=" + node.isClickable)

        scanHandler.postDelayed({
            try {
                verify(s, key, label, tried == 0)
            } catch (t: Throwable) {
                Log.w(TAG, "verify skip", t)
            }
        }, CLICK_RETRY_DELAY_MS)
    }

    private fun verify(s: Session, key: String, label: String, firstRound: Boolean) {
        if (session !== s) return
        if (skipGone(s)) {
            s.done = true
            // 0.9.19：这里直接把"刚跳过成功的包"记下来。
            //
            // 旧实现把记录写在 endSession(reason == "success") 里，但 verify() 成功后
            // 是故意不结束会话的（为了覆盖分段播放），所以 "success" 从来不传进来，
            // lastSkippedPkg 恒为空、SKIP_REOPEN_GUARD_MS(8s) 被整体短路，
            // 实际只剩 REOPEN_COOLDOWN_MS(3s)。刚跳完的应用 3 秒后又会被开会话扫满 10 秒。
            lastSkippedPkg = s.pkg
            cooldowns["ok:skip:" + s.pkg] = System.currentTimeMillis()
            StatsStore.record(s.pkg, "skip")
            StatsStore.recordAction(s.pkg, "skip", label.take(24), "success")
            Log.i(TAG, "skip succeeded: " + s.pkg + " text=" + label + " how=" + (if (firstRound) "accessibility" else "gesture"))
            // 不立刻销毁会话：有些开屏广告是一段接一段放的（第一段跳过之后
            // 隔一两秒又来一个），立刻 endSession 会让第二段完全没有机会。
            // 这里只把 done 置位停止重复点击，会话本身留给超时收尾。
            // 若期间真出现了新的跳过按钮，scanNow 里的 revive 会重新激活它。
            s.done = true
            s.revivable = true
            s.lastOkAt = System.currentTimeMillis()
            return
        }
        val tried = s.attempts[key] ?: 0
        if (tried < MAX_CLICK_ATTEMPTS) {
            // 交给下一轮扫描，用剩余次数重试。这里必须 force：
            // 刚好在节流窗口内的话，普通重扫会被直接丢掉。
            scheduleRescan(s, 120L, true)
        } else {
            Log.i(TAG, "skip: give up on this widget " + s.pkg + " text=" + label)
            StatsStore.recordAction(s.pkg, "skip", label.take(24), "giveup")
            if (AppPrefs.diagnosticsEnabled) {
                StatsStore.recordDiag(s.pkg, "click-no-effect", dumpTree())
            }
        }
    }

    // ---------- 广告页关闭 ----------

    private fun clickCloseButton(): Boolean {
        val root = safeRoot() ?: return false
        // 同 findSkipNodeInAnyWindow：活动窗口如果是名单里的应用，一个控件都不点
        if (AppPrefs.isExempt(root.packageName?.toString() ?: "")) return false
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var count = 0
        while (stack.isNotEmpty() && count < MAX_TRAVERSE) {
            val n = stack.removeLast()
            count++
            val label = labelOfNode(n)
            val hit = (label.isNotEmpty() && RuleEngine.isCloseText(label)) ||
                RuleEngine.isCloseId(n.viewIdResourceName)
            if (hit && n.isVisibleToUser && clickNode(n)) return true
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { stack.add(it) }
            }
        }
        return false
    }

    // ---------- 点击执行 ----------

    /**
     * 从节点自身向上找到第一个"可点击且尺寸合理"的祖先（含自身）。
     *
     * 尺寸上限是必须的：广告页常给整屏容器加 clickable，点它等于点广告本身，
     * 会直接跳转到落地页。找不到合格祖先时返回 null，调用方退化成手势点控件自身。
     */
    private fun clickableChain(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isClickable && ancestorSizeOk(node)) return node
        var p: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (p != null && depth < MAX_ANCESTOR_DEPTH) {
            if (p.isClickable && ancestorSizeOk(p)) return p
            p = p.parent
            depth++
        }
        return null
    }

    /** 祖先尺寸校验：超过屏宽 85% 或屏高 35% 就认为它是容器而不是按钮 */
    private fun ancestorSizeOk(n: AccessibilityNodeInfo): Boolean {
        if (screenW <= 0f || screenH <= 0f) return true
        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.isEmpty) return true
        return r.width() <= screenW * MAX_CLICK_W_RATIO && r.height() <= screenH * MAX_CLICK_H_RATIO
    }

    /** 只走无障碍动作（含向上找可点击祖先），不做手势 */
    private fun actionClick(node: AccessibilityNodeInfo): Boolean {
        try { node.refresh() } catch (_: Throwable) { }
        if (node.isClickable && ancestorSizeOk(node) &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) return true
        var p: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (p != null && depth < MAX_ANCESTOR_DEPTH) {
            if (p.isClickable && ancestorSizeOk(p) &&
                p.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) return true
            p = p.parent
            depth++
        }
        return false
    }

    /**
     * 手势点击前的安全闸。
     *
     * 手势会真的把触摸事件投到屏幕上，投错位置就是一次误触，所以比无障碍动作
     * 苛刻：刷新快照、必须对用户可见、中心点必须真的落在屏幕内。
     */
    private fun safeTap(node: AccessibilityNodeInfo): Boolean {
        try { node.refresh() } catch (_: Throwable) { }
        if (!node.isVisibleToUser) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) return false
        if (screenW > 0f && screenH > 0f) {
            val cx = r.exactCenterX()
            val cy = r.exactCenterY()
            if (cx <= 0f || cy <= 0f || cx >= screenW || cy >= screenH) return false
        }
        return tap(r.exactCenterX(), r.exactCenterY())
    }

    /** 无障碍动作失败时的兜底：先动作，动作不行再手势 */
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        if (actionClick(node)) return true
        return safeTap(node)
    }

    private fun tap(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path()
        path.moveTo(x, y)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .build()
        return try {
            dispatchGesture(gesture, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture failed", t)
            false
        }
    }

    // ---------- 工具 ----------

    private fun safeRoot(): AccessibilityNodeInfo? =
        try { rootInActiveWindow } catch (_: Throwable) { null }

    private fun labelOf(text: String?, desc: String?): String {
        if (!text.isNullOrBlank()) return text.trim()
        if (!desc.isNullOrBlank()) return desc.trim()
        return ""
    }

    /**
     * 节点文案，只取一次跨进程调用。
     *
     * 原来的写法是 labelOf(n.text, n.contentDescription)，两个参数在调用点
     * 就会各自触发一次 binder 调用——**即使 text 已经足够**。无障碍树里
     * 绝大多数节点只有 text 或只有 description，几乎不会两者都有，所以
     * 先取 text、为空再去取 description，能把每个节点的文本 IPC 减半。
     */
    private fun labelOfNode(n: AccessibilityNodeInfo): String {
        val t = n.text
        if (t != null && t.isNotEmpty()) return t.toString().trim()
        val d = n.contentDescription
        if (d != null && d.isNotEmpty()) return d.toString().trim()
        return ""
    }

    /**
     * 控件指纹：类名 + viewId + 量化后的中心点，用于"同一个控件最多试两次"。
     *
     * 刻意不含文案：开屏按钮的文案会随倒计时变化（"跳过 5" -> "跳过 4"），
     * 带上文案会让每次重扫都认为是一个新控件，重试次数永远用不完。
     * 坐标也要量化，否则倒计时让按钮宽度变几像素，指纹同样会变。
     */
    private fun clickKey(n: AccessibilityNodeInfo): String {
        val r = Rect()
        n.getBoundsInScreen(r)
        val id = n.viewIdResourceName ?: ""
        val cls = n.className?.toString() ?: ""
        // 中心点量化到 16px 网格：倒计时从 "跳过 5" 变成 "跳过 4" 时按钮宽度
        // 往往只差几像素，用原始 bounds 会让指纹失效、重试次数被重置。
        val cx = r.centerX() / KEY_GRID
        val cy = r.centerY() / KEY_GRID
        return cls + "|" + id + "|" + cx + "," + cy
    }

    private fun inTopRight(r: Rect): Boolean =
        screenW > 0f && screenH > 0f && r.left > screenW * 0.5f && r.top < screenH * 0.5f

    /**
     * 系统自带的弹窗类名（Dialog / PopupWindow / Toast 之类）。
     *
     * 这类窗口会在应用之上短暂出现，用户并没有离开，所以既不算前台切换，
     * 也不能打断开屏会话。三方应用的 Activity 不会以这两个前缀开头。
     */
    private fun isSystemClass(cls: String?): Boolean {
        if (cls == null) return false
        return cls.startsWith("android.") || cls.startsWith("androidx.")
    }

    private fun isScreenLockedOrOff(): Boolean {
        return try {
            (keyguard != null && keyguard!!.isKeyguardLocked) ||
                (power != null && !power!!.isInteractive)
        } catch (t: Throwable) {
            false
        }
    }

    private fun shouldFire(key: String, now: Long, interval: Long): Boolean {
        val last = cooldowns[key] ?: 0L
        if (now - last < interval) return false
        cooldowns[key] = now
        if (cooldowns.size > 64) {
            cooldowns.entries.removeAll { now - it.value > 60_000L }
        }
        return true
    }

    /** 系统弹层：出现在任何应用之上，不代表用户离开了原应用 */
    private fun isTransientWindow(pkg: String): Boolean {
        return pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller" ||
            pkg == "com.android.packageinstaller" ||
            pkg == "com.google.android.packageinstaller" ||
            pkg == "com.lbe.security.miui"
    }

    /**
     * 非活动窗口值不值得扫。
     *
     * 只排除三类明确无关的：桌面（Launcher）、输入法、系统 UI。
     * 其它一律扫 —— 广告 SDK 的独立进程、各种悬浮层都没有固定包名特征，
     * 按包名白名单过滤只会漏掉它们。
     */
    private fun isWindowNotWorthScanning(pkg: String?): Boolean {
        if (pkg == null) return false
        if (pkg == "android" || pkg == "com.android.systemui") return true
        if (pkg == "com.miui.home" || pkg.contains("launcher")) return true
        if (pkg.contains("inputmethod") || pkg.contains(".inputmethod")) return true
        return false
    }

    /**
     * 完全不理会的前台包名：清屏自己、系统 UI、桌面。
     *
     * 0.9.19：删掉了 `pkg.startsWith("com.android.")`。
     *
     * 那是 0.8 之前留下的粗筛，本意是挡系统组件，实际把 `com.android.chrome`
     * （Chrome）、`com.android.vending`（Play 商店）、`com.android.mms`（短信）
     * 全都挡在了会话之外——这些是有开屏广告的正常应用。而上方的注释
     * （handleWindowState 第 3 条）明确写着"不能用 com.android. 前缀，那样会把
     * Chrome 也算进来"，注释和实现对不上，这里是实现错了。
     *
     * 真正需要精确排除的系统弹层由 isTransientWindow 负责（那才是正确写法）。
     */
    private fun isIgnoredPkg(pkg: String): Boolean {
        return pkg == packageName || pkg == "com.android.systemui" || pkg == "com.miui.home"
    }

    /**
     * 诊断用：把所有窗口的节点树按层级 dump 成文本。
     *
     * 旧版只 dump 活动窗口里"有文案或 id"的可见节点，结果是空手而归——
     * 一个只有图片、没有文案的开屏广告，dump 出来可能只有三行根容器，
     * 完全看不出跳过按钮到底存不存在。现在把窗口、层级、坐标、尺寸、
     * 可点击性全部带上，才能判断"是没有这个控件"还是"有但被规则拒了"。
     */
    private fun dumpTree(maxNodes: Int = 140): List<String> {
        val out = ArrayList<String>(maxNodes)
        val wins = try { windows } catch (_: Throwable) { null }
        if (wins == null || wins.isEmpty()) {
            val root = safeRoot()
            if (root == null) {
                // 连根节点都取不到：多半是广告页刚好卡在窗口切换的中间。
                // 把"没拿到"明写出来，比返回一个空列表有用得多。
                out.add("== NO ROOT (window switching) ==")
                return out
            }
            out.add("== active (fallback) ==")
            collectTree(root, 0, maxNodes, out)
            return out
        }
        for (w in wins) {
            if (out.size >= maxNodes) break
            try {
                val root = w.root
                if (root == null) {
                    out.add("== win#" + w.id + " root=null ==")
                    continue
                }
                out.add("== win#" + w.id + " L" + w.layer +
                    (if (w.isActive) " ACTIVE" else "") +
                    " pkg=" + (root.packageName?.toString() ?: "?") + " ==")
                collectTree(root, 0, maxNodes, out)
            } catch (t: Throwable) {
                out.add("== win#" + w.id + " unreadable: " + t.javaClass.simpleName + " ==")
            }
        }
        return out
    }

    private fun collectTree(n: AccessibilityNodeInfo, depth: Int, maxNodes: Int, out: MutableList<String>) {
        if (out.size >= maxNodes) return
        val r = Rect()
        n.getBoundsInScreen(r)
        val cls = n.className?.toString()?.substringAfterLast(".") ?: "?"
        val id = n.viewIdResourceName?.substringAfterLast('/') ?: ""
        val label = labelOfNode(n)
        val sb = StringBuilder()
        for (i in 0 until depth) sb.append("..")
        sb.append(cls)
            .append('[').append(r.left).append(',').append(r.top)
            .append(' ').append(r.width()).append('x').append(r.height()).append(']')
        if (id.isNotEmpty()) sb.append(" #").append(id.take(24))
        if (label.isNotEmpty()) sb.append(" \"").append(label.take(24)).append('"')
        if (n.isClickable) sb.append(" *click")
        if (!n.isVisibleToUser) sb.append(" *off")
        out.add(sb.toString())
        if (depth >= 14) return
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            collectTree(c, depth + 1, maxNodes, out)
            if (out.size >= maxNodes) return
        }
    }
}
