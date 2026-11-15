package com.qingping

import android.content.Context
import android.content.SharedPreferences

/** 轻量配置存储（SharedPreferences），带内存缓存避免高频反序列化 */
object AppPrefs {
    private const val KEY_SPLASH = "splash_skip_enabled"
    private const val KEY_CLOSE = "ad_activity_enabled"
    private const val KEY_JUMP = "auto_back_enabled"
    private const val KEY_PKGS = "auto_back_pkgs"
    private const val KEY_EXEMPT = "exempt_pkgs"
    private const val KEY_EVER = "service_ever_enabled"
    private const val KEY_DIAG = "diagnostics_enabled"
    private const val KEY_ASKED_APPS = "installed_apps_asked"
    private const val KEY_BLIND = "blind_tap_enabled"
    private const val KEY_BLIND_X = "blind_tap_x"
    private const val KEY_BLIND_Y = "blind_tap_y"

    private lateinit var sp: SharedPreferences
    private var cachedPkgs: MutableSet<String>? = null
    private var cachedExempt: MutableSet<String>? = null

    fun init(context: Context) {
        if (::sp.isInitialized) return
        sp = context.getSharedPreferences("qingping_prefs", Context.MODE_PRIVATE)
    }

    /** 开屏广告自动跳过（默认开） */
    var splashSkipEnabled: Boolean
        get() = sp.getBoolean(KEY_SPLASH, true)
        set(v) = sp.edit().putBoolean(KEY_SPLASH, v).apply()

    /** 广告 SDK 全屏页自动关闭（默认开） */
    var adActivityEnabled: Boolean
        get() = sp.getBoolean(KEY_CLOSE, true)
        set(v) = sp.edit().putBoolean(KEY_CLOSE, v).apply()

    /** 误触跳转自动返回（默认关，需用户显式开启） */
    var autoBackEnabled: Boolean
        get() = sp.getBoolean(KEY_JUMP, false)
        set(v) = sp.edit().putBoolean(KEY_JUMP, v).apply()

    /** 跳转自动返回名单 */
    var autoBackPkgs: MutableSet<String>
        get() {
            var v = cachedPkgs
            if (v == null) {
                v = HashSet(sp.getStringSet(KEY_PKGS, RuleEngine.DEFAULT_JUMP_PKGS) ?: emptySet())
                cachedPkgs = v
            }
            return v
        }
        set(v) {
            cachedPkgs = HashSet(v)
            sp.edit().putStringSet(KEY_PKGS, HashSet(v)).apply()
        }

    /**
     * 免拦截应用（黑名单，默认空）。
     *
     * 名单里的应用，清屏**完全不做任何自动操作**：不识别开屏跳过、不关广告 SDK
     * 全屏页、不做图片盲点、不按返回键。会话根本不会为它开启，所以连扫描都不会发生。
     *
     * 为什么需要它：判定再保守也只有概率，而某些界面（QQ 转发图片、微信发送、
     * 相册选图）天生带「右上角小 ×」「关闭」这类角标，和开屏广告的关闭按钮
     * 在无障碍树里长得一模一样。与其继续给规则加条件，不如给用户一个
     * 「这些应用你永远别碰」的硬开关——宁可漏拦一个开屏，也不能打断用户在
     * 做的事。
     */
    var exemptPkgs: MutableSet<String>
        get() {
            var v = cachedExempt
            if (v == null) {
                v = HashSet(sp.getStringSet(KEY_EXEMPT, emptySet()) ?: emptySet())
                cachedExempt = v
            }
            return v
        }
        set(v) {
            cachedExempt = HashSet(v)
            sp.edit().putStringSet(KEY_EXEMPT, HashSet(v)).apply()
        }

    /** 这个包是否在免拦截名单里（服务的热路径会频繁调用，走内存缓存） */
    fun isExempt(pkg: String): Boolean = pkg.isNotEmpty() && exemptPkgs.contains(pkg)

    /**
     * 是否已经自动申请过小米的「应用列表」权限。
     *
     * 只申请一次：用户拒绝后系统不会再弹框，但每次 requestPermissions 都会立刻回调一次，
     * 于是每进一次名单页就多一条"未授权"提示。记一笔，之后只在页面上写清楚
     * 「去系统设置里允许，或用输入框手动加」，不再骚扰。
     */
    var installedAppsAsked: Boolean
        get() = sp.getBoolean(KEY_ASKED_APPS, false)
        set(v) = sp.edit().putBoolean(KEY_ASKED_APPS, v).apply()

    /** 诊断模式：记录界面控件快照，便于排查"为什么没跳过"（默认关） */
    var diagnosticsEnabled: Boolean
        get() = sp.getBoolean(KEY_DIAG, false)
        set(v) = sp.edit().putBoolean(KEY_DIAG, v).apply()

    /**
     * 图片广告盲点兜底（默认关）。
     *
     * 有些开屏广告整页只有一张图，无障碍树里连一个字的文案都没有，
     * 文案通道和 id 通道全部失效——这种只能按屏幕比例点一下。
     */
    var blindTapEnabled: Boolean
        get() = sp.getBoolean(KEY_BLIND, false)
        set(v) = sp.edit().putBoolean(KEY_BLIND, v).apply()

    /** 盲点点位（屏幕宽高比例），默认右上角——工信部规范要求跳过按钮在这个区域 */
    var blindTapX: Float
        get() = sp.getFloat(KEY_BLIND_X, 0.92f)
        set(v) = sp.edit().putFloat(KEY_BLIND_X, v).apply()

    var blindTapY: Float
        get() = sp.getFloat(KEY_BLIND_Y, 0.055f)
        set(v) = sp.edit().putFloat(KEY_BLIND_Y, v).apply()

    /** 用户是否启用过无障碍服务（用于开机提醒判断） */
    var serviceEverEnabled: Boolean
        get() = sp.getBoolean(KEY_EVER, false)
        set(v) = sp.edit().putBoolean(KEY_EVER, v).apply()
}
