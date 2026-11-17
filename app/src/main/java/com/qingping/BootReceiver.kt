package com.qingping

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * 开机 / 覆盖安装后的掉线兜底提醒。
 *
 * ## 为什么必须用 AlarmManager（0.9.19 重写）
 *
 * 旧实现是 `Handler(mainLooper).postDelayed(..., 30_000)`。这种写法在这里
 * 几乎不可能生效：
 *
 * - `onReceive` 返回后进程立刻进入 cached 状态，Android 8+ 的后台限制下，
 *   30 秒后的主线程回调大概率不会执行；
 * - 而"服务没起来"恰恰意味着这个进程没有别的组件在跑，正是最容易被回收的时候。
 *
 * 现在改成 `setExactAndAllowWhileIdle`：到点由系统广播拉起本接收器，
 * 进程生命周期由系统保证，不依赖它一直活着。
 *
 * ## 两个场景分开判断（旧逻辑漏了第二个）
 *
 * | 场景 | 现象 | 旧逻辑 |
 * | --- | --- | --- |
 * | A 开机后服务没绑上 | settings 里有、running 为 false | ✅ 会提醒（但大概发不出来） |
 * | B 覆盖安装后权限被清 | settings 里**已经查不到**本包 | ❌ `enabledInSettings` 为 false，整个 if 跳过，一条不发 |
 *
 * 场景 B 是 MIUI 的常态（每次升级 APK 都会解绑），用户升级完以为还在工作，
 * 实际已经**静默失效**。所以这里改成：
 *
 * - 曾经启用过（serviceEverEnabled）+ 现在 settings 里查不到 → 这是"授权丢了"，
 *   必须提醒，而且不需要等 30 秒（现在就能确定）；
 * - 曾经启用过 + settings 里还查得到 + 服务没跑 → 可能是开机早期的正常时序，
 *   延迟 45 秒复查一次再决定。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "QingPing"

        /** 延迟复查用的 action 与 requestCode */
        const val ACTION_RECHECK = "com.qingping.action.RECHECK_SERVICE"
        private const val REQ_RECHECK = 1001

        /** 开机后等待系统绑定服务的宽限期 */
        private const val RECHECK_DELAY_MS = 45_000L

        /**
         * 安排一次延迟复查。
         *
         * `setExactAndAllowWhileIdle` 在 Doze 下也能触发；这里用 ELAPSED_REALTIME_WAKEUP
         * 是因为它不依赖用户改系统时间（设备时钟被拨动时 WALL_CLOCK 会错乱）。
         */
        fun scheduleRecheck(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                REQ_RECHECK,
                Intent(context, BootReceiver::class.java).setAction(ACTION_RECHECK),
                // 必须显式给 IMMUTABLE：Android 12+ 不给会抛异常
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                am.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + RECHECK_DELAY_MS,
                    pi
                )
            } catch (t: Throwable) {
                // 部分 ROM 限制了精确闹钟权限，退回不精确的版本（最多晚几分钟，聊胜于无）
                Log.w(TAG, "setExactAndAllowWhileIdle failed, fall back to set", t)
                try {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + RECHECK_DELAY_MS, pi)
                } catch (_: Throwable) {
                    // 彻底失败就放弃：这只是提醒，不该影响拦截功能
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> onBootOrUpgrade(context)
            ACTION_RECHECK -> onRecheck(context)
        }
    }

    private fun onBootOrUpgrade(context: Context) {
        AppPrefs.init(context)
        StatsStore.init(context)
        // 注意：这里 flush() 是空操作——新进程 dirty 恒为 false。
        // 保留调用是为了将来如果 init 里做了迁移，落盘路径是通的。
        StatsStore.flush()

        if (!AppPrefs.serviceEverEnabled) return

        val running = AdAccessibilityService.running
        if (running) return

        val enabledInSettings = NotificationHelper.isServiceEnabledInSettings(context)
        if (!enabledInSettings) {
            // 场景 B：用户开过，现在设置里查不到 → 授权被清了（MIUI 升级 APK 的常态）。
            // 这是最需要提醒的一种，用户完全不会察觉。
            Log.i(TAG, "accessibility permission lost after upgrade/boot, notify now")
            NotificationHelper.notifyServiceDown(context)
            return
        }

        // 场景 A：设置里还有，可能只是开机早期还没绑上。交给闹钟复查。
        Log.i(TAG, "service not bound yet, schedule recheck in 45s")
        scheduleRecheck(context)
    }

    private fun onRecheck(context: Context) {
        AppPrefs.init(context)
        // 复查时再判一次"是否已被系统回收授权"
        if (!AppPrefs.serviceEverEnabled) return
        if (AdAccessibilityService.running) return
        val enabledInSettings = NotificationHelper.isServiceEnabledInSettings(context)
        if (!enabledInSettings) {
            // 这 45 秒里被解绑了，同样要提醒
            NotificationHelper.notifyServiceDown(context)
            return
        }
        NotificationHelper.notifyServiceDown(context)
    }
}
