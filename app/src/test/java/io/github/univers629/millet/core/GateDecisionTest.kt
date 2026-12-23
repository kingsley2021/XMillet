package io.github.univers629.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GateDecisionTest {

    @Test
    fun `decideFreeze enforces 3 layers and allows message apps to freeze normally`() {
        val prefs = PrefsSnapshot(
            whiteAppSet = setOf("com.example.white"),
            messageAppSet = setOf("com.tencent.mm"),
            notFreezeWhenHasFgsSet = setOf("com.example.music", "com.example.forced"),
            forceFreezeSet = setOf("com.example.forced"),
        )

        assertEquals(
            GateReason.WHITE_LIST,
            GateDecision.decideFreeze(
                AppGateContext(10100, "com.example.white"),
                prefs,
                checkFgs = true,
            ),
        )
        assertEquals(
            GateReason.BUILTIN_PROTECT,
            GateDecision.decideFreeze(
                AppGateContext(10101, "com.tencent.soter.soterserver"),
                prefs,
                checkFgs = true,
            ),
        )
        assertEquals(
            GateReason.DEFAULT_IME,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10102,
                    packageName = "com.example.ime",
                    serviceRoleProvider = { ServiceRoleProtection.DEFAULT_IME },
                ),
                prefs,
                checkFgs = true,
            ),
        )
        assertEquals(
            GateReason.ACCESSIBILITY_SERVICE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10103,
                    packageName = "com.example.a11y",
                    serviceRoleProvider = { ServiceRoleProtection.ACCESSIBILITY },
                ),
                prefs,
                checkFgs = true,
            ),
        )
        assertEquals(
            GateReason.UNKNOWN_SERVICE_ROLES,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10104,
                    packageName = "com.example.unknown",
                    serviceRoleProvider = { ServiceRoleProtection.UNKNOWN },
                ),
                prefs,
                checkFgs = true,
            ),
        )

        // Message apps must freeze normally (only woken transiently on PACKET/broadcast).
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(10105, "com.tencent.mm"),
                prefs,
                checkFgs = true,
            ),
        )

        // Soft FGS protection applies only when checkFgs=true and not force-frozen.
        assertEquals(
            GateReason.FOREGROUND_SERVICE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10106,
                    packageName = "com.example.music",
                    hasForegroundService = { true },
                ),
                prefs,
                checkFgs = true,
            ),
        )
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10106,
                    packageName = "com.example.music",
                    hasForegroundService = { true },
                ),
                prefs,
                checkFgs = false,
            ),
        )
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10107,
                    packageName = "com.example.forced",
                    hasForegroundService = { true },
                ),
                prefs,
                checkFgs = true,
            ),
        )
    }

    @Test
    fun `decideFreeze keeps system push services unfrozen inside message apps and honors push wake grace`() {
        val prefs = PrefsSnapshot(
            messageAppSet = setOf("com.tencent.mm", "com.google.android.gms"),
        )

        assertEquals(
            GateReason.SYSTEM_PUSH_SERVICE,
            GateDecision.decideFreeze(
                AppGateContext(uid = 10131, packageName = "com.google.android.gms"),
                prefs,
                checkFgs = false,
            ),
        )
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(uid = 10304, packageName = "org.telegram.messenger"),
                prefs,
                checkFgs = false,
            ),
        )
        // 宽限只对消息应用生效：非消息应用解冻后照常回冻，不替强制冻结用户推翻选择。
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10304,
                    packageName = "org.telegram.messenger",
                    isPushWakeGrace = { true },
                ),
                prefs,
                checkFgs = false,
            ),
        )
        assertEquals(
            GateReason.PUSH_WAKE_GRACE,
            GateDecision.decideFreeze(
                AppGateContext(
                    uid = 10101,
                    packageName = "com.tencent.mm",
                    isPushWakeGrace = { true },
                ),
                prefs,
                checkFgs = false,
            ),
        )
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(
                AppGateContext(uid = 10131, packageName = "com.google.android.gms"),
                PrefsSnapshot(messageAppSet = setOf("com.tencent.mm")),
                checkFgs = false,
            ),
        )
    }

    @Test
    fun `decideFreeze evaluates FGS lambda lazily only when needed`() {
        var fgsChecked = false
        val prefs = PrefsSnapshot(
            whiteAppSet = setOf("com.example.white"),
            notFreezeWhenHasFgsSet = setOf("com.example.white", "com.example.music"),
        )

        GateDecision.decideFreeze(
            AppGateContext(
                uid = 10100,
                packageName = "com.example.white",
                hasForegroundService = {
                    fgsChecked = true
                    true
                },
            ),
            prefs,
            checkFgs = true,
        )
        assertFalse(fgsChecked)

        GateDecision.decideFreeze(
            AppGateContext(
                uid = 10101,
                packageName = "com.example.music",
                hasForegroundService = {
                    fgsChecked = true
                    true
                },
            ),
            prefs,
            checkFgs = false,
        )
        assertFalse(fgsChecked)

        val reason = GateDecision.decideFreeze(
            AppGateContext(
                uid = 10101,
                packageName = "com.example.music",
                hasForegroundService = {
                    fgsChecked = true
                    true
                },
            ),
            prefs,
            checkFgs = true,
        )
        assertTrue(fgsChecked)
        assertEquals(GateReason.FOREGROUND_SERVICE, reason)
    }

    @Test
    fun `decideThaw honors priority order and OS1 Broadcast_ normalization`() {
        val prefs = PrefsSnapshot(
            disableCharge = true,
            disableScreenOnThaw = true,
            blockThawSet = setOf("com.example.blocked", "com.tencent.mobileqq"),
            forbidSyncBinderSet = setOf("com.example.blocked"),
            ignoreNetworkWakeSet = setOf("com.example.blocked"),
        )

        // OS1 emits "Broadcast_" with trailing underscore: allowed for non-QQ blockThawSet apps.
        val os1Broadcast = GateDecision.decideThaw(
            AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
            "Broadcast_",
            prefs,
        )
        assertEquals(ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY), os1Broadcast)

        // QQ broadcast：未观测到推送服务代发通知时按普通广播唤醒放行。
        val qqBroadcast = GateDecision.decideThaw(
            AppGateContext(10201, "com.tencent.mobileqq", isUidFrozen = { true }),
            "broadcast",
            prefs,
        )
        assertEquals(ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY), qqBroadcast)

        // 一旦观察到推送服务替其代发过通知，其自身广播唤醒在模块生命周期内持续拦截。
        val qqBroadcastCovered = GateDecision.decideThaw(
            AppGateContext(10201, "com.tencent.mobileqq", isUidFrozen = { true }),
            "broadcast",
            prefs,
            proxyNotifyCovered = true,
        )
        assertEquals(ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW), qqBroadcastCovered)

        // User-open and foreground always win.
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.USER_OPEN),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "Activity Start",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.CURRENTLY_FOREGROUND),
            GateDecision.decideThaw(
                AppGateContext(
                    uid = 10200,
                    packageName = "com.example.blocked",
                    isUidFrozen = { true },
                    isCurrentlyForeground = { true },
                ),
                "Sync Binder",
                prefs,
            ),
        )

        // Rule priority: FORBID_SYNC_BINDER, IGNORE_NETWORK, NO_CHARGE_THAW, NO_SCREEN_ON_THAW, BLOCK_THAW.
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.FORBID_SYNC_BINDER),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "Sync Binder",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.IGNORE_NETWORK),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "PACKET",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.NO_CHARGE_THAW),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "CHARGE_CHANGE",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.NO_SCREEN_ON_THAW),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "screen on",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(
                AppGateContext(10200, "com.example.blocked", isUidFrozen = { true }),
                "alarm",
                prefs,
            ),
        )
    }

    @Test
    fun `decideThaw allows HyperOS 4 snake_case and multitask foreground thaws under blockThaw`() {
        val prefs = PrefsSnapshot(
            forceFreezeSet = setOf("com.example.app"),
            blockThawSet = setOf("com.example.app"),
            forbidSyncBinderSet = setOf("com.example.app"),
            ignoreNetworkWakeSet = setOf("com.example.app"),
            disableCharge = true,
            disableScreenOnThaw = true,
        )
        val ctx = AppGateContext(10250, "com.example.app", isUidFrozen = { true })

        val userOpenReasons = listOf(
            "activity_start",
            "activity_front",
            "activity_resume",
            "fg_activity",
            "freeform_mode",
            "FreeformMode",
            "multitask",
            "Multitask",
            "smallw",
            "small_win",
            "focus",
            "process_start",
            "process start",
            "display_on",
            "Display_On",
            "VirtualDisplay",
            "carwith_cast",
            "app_function",
            "keycode",
            "Launching com.example.app/.MainActivity from 1000 com.miui.home",
            "pending_notify",
            "PendingNotify",
            "notifi",
        )
        for (reason in userOpenReasons) {
            assertEquals(
                "Expected USER_OPEN for reason=$reason",
                ThawGateVerdict.Allow(ThawAllowReason.USER_OPEN),
                GateDecision.decideThaw(ctx, reason, prefs),
            )
        }

        // 前台 Binder 通信与 POSIX 进程信号归为 ALLOWED_BY_POLICY（不计入 USER_OPEN）；
        // Bright new_process 是冻结后台进程的原因，不再误判为 USER_OPEN。
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "fg Binder from 1000", prefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "receive signal pid=1234", prefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "Bright new_process", prefs),
        )

        // ui_bar 不再无条件豁免 blockThawSet（避免下拉控制中心反复解冻米家等强压制应用）；普通应用仍正常放行。
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "ui_bar", prefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "ui_bar", PrefsSnapshot()),
        )

        // HyperOS 4 snake_case sync binder and network wake still hit dedicated rules;
        // POSIX 进程信号（signal_other / signal_iso）不再误判为网络唤醒。
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.FORBID_SYNC_BINDER),
            GateDecision.decideThaw(ctx, "sync_binder0", prefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.FORBID_SYNC_BINDER),
            GateDecision.decideThaw(ctx, "check_binder", prefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.IGNORE_NETWORK),
            GateDecision.decideThaw(ctx, "packet", prefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "signal_other9", prefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "signal_iso", prefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.IGNORE_NETWORK),
            GateDecision.decideThaw(ctx, "network_connect", prefs),
        )

        // Pure blockThaw still suppresses background wakes while allowing foreground binder / same_uid.
        val blockOnlyPrefs = PrefsSnapshot(blockThawSet = setOf("com.example.app"))
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "fg_important", blockOnlyPrefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "same_uid", blockOnlyPrefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "sync_binder0", blockOnlyPrefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "execute_service", blockOnlyPrefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "mipush", blockOnlyPrefs),
        )

        // 强冻消息唤醒（FORCE_FREEZE + BLOCK_THAW + FORBID_SYNC + MESSAGE）：
        // 压制后台服务与同步 Binder，同时保留 mipush / alarm / packet 消息与来电通道。
        val forceMsgPrefs = PrefsSnapshot(
            forceFreezeSet = setOf("com.example.app"),
            blockThawSet = setOf("com.example.app"),
            forbidSyncBinderSet = setOf("com.example.app"),
            messageAppSet = setOf("com.example.app"),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "mipush", forceMsgPrefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "alarm", forceMsgPrefs),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "PACKET", forceMsgPrefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "execute_service", forceMsgPrefs),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.FORBID_SYNC_BINDER),
            GateDecision.decideThaw(ctx, "sync_binder0", forceMsgPrefs),
        )
    }

    @Test
    fun `decideFreeze and decideThaw isolate dual app user 999`() {
        val prefs = PrefsSnapshot(
            whiteAppSet = setOf("com.example.app"),
            blockThawSet = setOf("com.example.app#999"),
        )
        assertEquals(
            GateReason.WHITE_LIST,
            GateDecision.decideFreeze(AppGateContext(10100, "com.example.app"), prefs, checkFgs = false),
        )
        assertEquals(
            GateReason.ALLOW_FREEZE,
            GateDecision.decideFreeze(AppGateContext(99910100, "com.example.app"), prefs, checkFgs = false),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(
                AppGateContext(99910100, "com.example.app", isUidFrozen = { true }),
                "alarm",
                prefs,
            ),
        )
    }

    @Test
    fun `decideBroadcastAllow exempts message apps with forceFreeze unless blockThaw or ignoreNetworkWake`() {
        val prefs = PrefsSnapshot(
            messageAppSet = setOf("com.tencent.mm", "com.example.muted", "com.example.blocked"),
            forceFreezeSet = setOf("com.tencent.mm", "com.example.fgs"),
            notFreezeWhenHasFgsSet = setOf("com.example.fgs"),
            blockThawSet = setOf("com.example.blocked"),
            ignoreNetworkWakeSet = setOf("com.example.muted"),
        )
        assertEquals(
            BroadcastGateVerdict.AllowExempt,
            GateDecision.decideBroadcastAllow(
                AppGateContext(10150, "com.tencent.mm", isUidFrozen = { true }),
                prefs,
            ),
        )
        assertEquals(
            BroadcastGateVerdict.DelegateToRom,
            GateDecision.decideBroadcastAllow(
                AppGateContext(10151, "com.example.muted", isUidFrozen = { true }),
                prefs,
            ),
        )
        assertEquals(
            BroadcastGateVerdict.AllowExempt,
            GateDecision.decideBroadcastAllow(
                AppGateContext(10152, "com.example.blocked", isUidFrozen = { true }),
                prefs,
            ),
        )
        assertEquals(
            BroadcastGateVerdict.DelegateToRom,
            GateDecision.decideBroadcastAllow(
                AppGateContext(10153, "com.example.fgs", isUidFrozen = { true }, hasForegroundService = { true }),
                prefs,
            ),
        )
    }

    @Test
    fun `decideScreenOnThawExempt allows wallpaper, autofill, foreground binder and unrestricted widgets`() {
        val prefs = PrefsSnapshot(
            disableScreenOnThaw = true,
            blockThawSet = setOf("com.example.blocked.widget"),
            forceFreezeSet = setOf("com.example.forced.widget"),
        )

        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.SCREEN_ON_EXEMPT),
            GateDecision.decideThaw(
                AppGateContext(10301, "io.wallpaperengine.weclient", isUidFrozen = { true }, isActiveLiveWallpaper = { true }),
                "screen on",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.SCREEN_ON_EXEMPT),
            GateDecision.decideThaw(
                AppGateContext(10302, "com.x8bit.bitwarden", isUidFrozen = { true }, isActiveAutofillService = { true }),
                "screen on",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.SCREEN_ON_EXEMPT),
            GateDecision.decideThaw(
                AppGateContext(10303, "com.example.helper", isUidFrozen = { true }, isForegroundBinderBound = { true }),
                "screen on",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.SCREEN_ON_EXEMPT),
            GateDecision.decideThaw(
                AppGateContext(10304, "com.example.weather", isUidFrozen = { true }, isWidgetApp = { true }),
                "screen on",
                prefs,
            ),
        )

        // 显式加入 blockThawSet 或 forceFreezeSet 的桌面小组件仍遵守用户压制策略。
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.NO_SCREEN_ON_THAW),
            GateDecision.decideThaw(
                AppGateContext(10305, "com.example.blocked.widget", isUidFrozen = { true }, isWidgetApp = { true }),
                "screen on",
                prefs,
            ),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.NO_SCREEN_ON_THAW),
            GateDecision.decideThaw(
                AppGateContext(10306, "com.example.forced.widget", isUidFrozen = { true }, isWidgetApp = { true }),
                "screen on",
                prefs,
            ),
        )
    }

    @Test
    fun `screen-on exemption probes are not evaluated on freeze or non-screen-on thaw paths`() {
        var probesCalled = 0
        val prefs = PrefsSnapshot(disableScreenOnThaw = true, disableCharge = true)
        val ctx = AppGateContext(
            uid = 10310,
            packageName = "com.example.app",
            isUidFrozen = { true },
            isActiveLiveWallpaper = { probesCalled++; true },
            isActiveAutofillService = { probesCalled++; true },
            isForegroundBinderBound = { probesCalled++; true },
            isWidgetApp = { probesCalled++; true },
        )

        assertEquals(GateReason.ALLOW_FREEZE, GateDecision.decideFreeze(ctx, prefs, checkFgs = true))
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.NO_CHARGE_THAW),
            GateDecision.decideThaw(ctx, "CHARGE_CHANGE", prefs),
        )
        assertEquals(0, probesCalled)
    }

    @Test
    fun `force freeze overrides soft protections that would otherwise keep the app awake`() {
        val prefs = PrefsSnapshot(
            messageAppSet = setOf("com.example.chat"),
            notFreezeWhenHasFgsSet = setOf("com.example.chat", "com.example.video"),
            downloadProtectSet = setOf("com.example.chat"),
            forceFreezeSet = setOf("com.example.chat", "com.example.video"),
        )
        val softTriggers = AppGateContext(
            uid = 10320,
            packageName = "com.example.chat",
            hasActiveLowLatencyCodec = { true },
            hasForegroundService = { true },
            isActiveNetworkTransfer = { true },
            isPushWakeGrace = { true },
        )
        val videoWithCodec = AppGateContext(
            uid = 10321,
            packageName = "com.example.video",
            hasActiveLowLatencyCodec = { true },
        )

        // 强制冻结目标：推送宽限、前台服务、下载、低时延解码器都不再否决冻结。
        assertEquals(GateReason.ALLOW_FREEZE, GateDecision.decideFreeze(softTriggers, prefs, checkFgs = true))
        assertEquals(GateReason.ALLOW_FREEZE, GateDecision.decideFreeze(videoWithCodec, prefs, checkFgs = true))

        // 同样的运行时状态，没有强制冻结时仍按原语义保护。
        val nonForcedPrefs = prefs.copy(forceFreezeSet = emptySet())
        assertEquals(
            GateReason.ACTIVE_LOW_LATENCY_CODEC,
            GateDecision.decideFreeze(videoWithCodec, nonForcedPrefs, checkFgs = true),
        )
        val graceOnly = AppGateContext(
            uid = 10320,
            packageName = "com.example.chat",
            isPushWakeGrace = { true },
        )
        assertEquals(
            GateReason.PUSH_WAKE_GRACE,
            GateDecision.decideFreeze(graceOnly, nonForcedPrefs, checkFgs = true),
        )
    }

    @Test
    fun `push handoff allows notification click broadcast and mipush even under proxyNotifyCovered`() {
        val prefs = PrefsSnapshot(
            blockThawSet = setOf("com.tencent.mobileqq"),
            ignoreNetworkWakeSet = setOf("com.tencent.mobileqq"),
        )
        val ctx = AppGateContext(10201, "com.tencent.mobileqq", isUidFrozen = { true })

        // 无 handoff 时，24h 代发通知标记会继续拦截后台 broadcast 与 mipush 唤醒。
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "broadcast", prefs, pushHandoffActive = false, proxyNotifyCovered = true),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "mipush", prefs, pushHandoffActive = false, proxyNotifyCovered = true),
        )

        // 用户点击通知（S24 MESSAGE_CLICKED 或 pending_notify 授予 handoff）后，短窗口内必须放行广播与 mipush，
        // 但不得借机放行非广播/非推送原因（如后台服务或定时任务）。
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "broadcast", prefs, pushHandoffActive = true, proxyNotifyCovered = true),
        )
        assertEquals(
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY),
            GateDecision.decideThaw(ctx, "mipush", prefs, pushHandoffActive = true, proxyNotifyCovered = true),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "execute_service", prefs, pushHandoffActive = true, proxyNotifyCovered = true),
        )
        assertEquals(
            ThawGateVerdict.Intercept(InterceptRule.BLOCK_THAW),
            GateDecision.decideThaw(ctx, "alarm", prefs, pushHandoffActive = true, proxyNotifyCovered = true),
        )
    }

    @Test
    fun `shouldSkipLaunchModeQuitListForApp only skips explicitly restricted non-system icon apps`() {
        val prefs = PrefsSnapshot(
            forceFreezeSet = setOf("com.example.forced"),
            blockThawSet = setOf("com.example.blocked"),
            whiteAppSet = setOf("com.example.white"),
            freezeDualApp = false,
        )
        val forcedCtx = AppGateContext(10310, "com.example.forced")
        val blockedCtx = AppGateContext(10311, "com.example.blocked")
        val normalCtx = AppGateContext(10312, "com.example.normal")
        val whiteCtx = AppGateContext(10313, "com.example.white")
        val dualCtx = AppGateContext(99910310, "com.example.forced")
        val fgCtx = AppGateContext(10310, "com.example.forced", isCurrentlyForeground = { true })

        assertTrue(GateDecision.shouldSkipLaunchModeQuitListForApp(forcedCtx, isSystemApp = false, hasIcon = true, prefs))
        assertTrue(GateDecision.shouldSkipLaunchModeQuitListForApp(blockedCtx, isSystemApp = false, hasIcon = true, prefs))
        // 系统应用、无图标插件、普通第三方、白名单、前台与关闭双开冻结时的 user 999 均保持原生入队。
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(forcedCtx, isSystemApp = true, hasIcon = true, prefs))
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(forcedCtx, isSystemApp = false, hasIcon = false, prefs))
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(normalCtx, isSystemApp = false, hasIcon = true, prefs))
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(whiteCtx, isSystemApp = false, hasIcon = true, prefs))
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(fgCtx, isSystemApp = false, hasIcon = true, prefs))
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(dualCtx, isSystemApp = false, hasIcon = true, prefs))
        assertTrue(
            GateDecision.shouldSkipLaunchModeQuitListForApp(
                dualCtx,
                isSystemApp = false,
                hasIcon = true,
                prefs.copy(freezeDualApp = true, forceFreezeSet = setOf("com.example.forced#999")),
            )
        )
        // 非强冻的 blockThaw 目标持有活跃前台服务（配置了 notFreezeWhenHasFgsSet）或作为默认输入法时，保持原生入队。
        val blockedWithFgsCtx = AppGateContext(10311, "com.example.blocked", hasForegroundService = { true })
        assertFalse(
            GateDecision.shouldSkipLaunchModeQuitListForApp(
                blockedWithFgsCtx,
                isSystemApp = false,
                hasIcon = true,
                prefs.copy(notFreezeWhenHasFgsSet = setOf("com.example.blocked")),
            )
        )
        val blockedImeCtx = AppGateContext(
            10311,
            "com.example.blocked",
            serviceRoleProvider = { ServiceRoleProtection.DEFAULT_IME },
        )
        assertFalse(GateDecision.shouldSkipLaunchModeQuitListForApp(blockedImeCtx, isSystemApp = false, hasIcon = true, prefs))
    }

    @Test
    fun `resolveWhiteListQueryOverride lets forceFreeze override official whitelist except protected apps`() {
        // 官方白名单（如米家在 BRIGHT_WHITE_LIST）被显式强冻且非硬保护时覆写为 false。
        assertFalse(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = true,
                isPrimaryWhite = false,
                isPrimaryForceFreeze = true,
                isProtected = false,
            )
        )
        // 官方原本不在白名单时即使处于强冻仍保持 false。
        assertFalse(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = false,
                isPrimaryWhite = false,
                isPrimaryForceFreeze = true,
                isProtected = false,
            )
        )
        // 硬保护（如输入法/BuiltinProtect）即使误加入强冻，也保持官方白名单放行。
        assertTrue(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = true,
                isPrimaryWhite = false,
                isPrimaryForceFreeze = true,
                isProtected = true,
            )
        )
        // 模块免冻白名单永远返回 true（优先级高于强冻）。
        assertTrue(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = false,
                isPrimaryWhite = true,
                isPrimaryForceFreeze = false,
                isProtected = false,
            )
        )
        assertTrue(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = false,
                isPrimaryWhite = true,
                isPrimaryForceFreeze = true,
                isProtected = false,
            )
        )
        // 未配置强冻时保持官方原结果不变。
        assertTrue(
            io.github.univers629.millet.system.FreezeGateHooks.resolveWhiteListQueryOverride(
                originalResult = true,
                isPrimaryWhite = false,
                isPrimaryForceFreeze = false,
                isProtected = false,
            )
        )
    }

    @Test
    fun `isGreezeForegroundUid matches only topAppUid or launchingAppUid while screen is not off`() {
        assertTrue(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 10373,
                screenOn = true,
                topAppUid = 10373,
                launchingAppUid = -1,
            )
        )
        assertTrue(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 10373,
                screenOn = true,
                topAppUid = 10362,
                launchingAppUid = 10373,
            )
        )
        assertTrue(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 10373,
                screenOn = null,
                topAppUid = 10373,
                launchingAppUid = -1,
            )
        )
        assertFalse(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 10373,
                screenOn = true,
                topAppUid = 10362,
                launchingAppUid = -1,
            )
        )
        // 熄屏或非受管 UID 一律返回 false。
        assertFalse(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 10373,
                screenOn = false,
                topAppUid = 10373,
                launchingAppUid = 10373,
            )
        )
        assertFalse(
            io.github.univers629.millet.system.SystemState.isGreezeForegroundUid(
                uid = 1000,
                screenOn = true,
                topAppUid = 1000,
                launchingAppUid = 1000,
            )
        )
    }

    @Test
    fun `isPackageCurrentlyForegroundForThaw does not fail open on expired ForegroundState snapshot`() {
        val prevLast = io.github.univers629.millet.system.SystemState.lastToFrontPackage
        val prevNow = io.github.univers629.millet.system.ForegroundState.nowProvider
        try {
            var now = 20_000L
            io.github.univers629.millet.system.ForegroundState.nowProvider = { now }
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = ""
            io.github.univers629.millet.system.ForegroundState.installScreenStateForTest(true)
            io.github.univers629.millet.system.ForegroundState.installForTest(null)
            // 冻结侧保守按「可能在前台」处理，避免误冻；解冻侧绝不因快照过期而把冻结后台应用放行成前台。
            assertTrue(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForeground("com.tencent.mobileqq"))
            assertFalse(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForegroundForThaw("com.tencent.mobileqq"))

            // 亮屏且刚切至前台（lastToFrontPackage 命中）时放行；熄屏即使残留也不放行。
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = "com.tencent.mobileqq"
            assertTrue(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForegroundForThaw("com.tencent.mobileqq"))
            io.github.univers629.millet.system.ForegroundState.installScreenStateForTest(false)
            assertFalse(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForegroundForThaw("com.tencent.mobileqq"))
            io.github.univers629.millet.system.ForegroundState.installScreenStateForTest(true)
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = ""

            // 快照明确可见时，解冻侧仍识别为前台；超过 8s TTL 过期后退回 false。
            io.github.univers629.millet.system.ForegroundState.installForTest(
                io.github.univers629.millet.system.ForegroundState.Snapshot(
                    updatedAtElapsed = now,
                    visiblePackages = setOf("com.tencent.mobileqq"),
                    visibleUids = setOf(10373),
                    processNames = emptyMap(),
                )
            )
            assertTrue(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForegroundForThaw("com.tencent.mobileqq"))
            now += 9_000L
            assertFalse(io.github.univers629.millet.system.SystemState.isPackageCurrentlyForegroundForThaw("com.tencent.mobileqq"))
        } finally {
            io.github.univers629.millet.system.ForegroundState.nowProvider = prevNow
            io.github.univers629.millet.system.ForegroundState.installForTest(null)
            io.github.univers629.millet.system.ForegroundState.installScreenStateForTest(null)
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = prevLast
        }
    }

    @Test
    fun `authorizedThawUid keeps S20 thawUid and nested S18 thawProcess atomic per thread`() {
        fun fakeParam(): UnifiedHookParam = object : UnifiedHookParam {
            override val thisObject: Any? = null
            override val args: Array<Any?> = emptyArray()
            override val method: java.lang.reflect.Member? = null
            override var result: Any? = null
            override var throwable: Throwable? = null
            override var isSkipped: Boolean = false
            override fun invokeOriginal(): Any? = null
        }
        val outer = fakeParam()
        val inner = fakeParam()
        val unknown = fakeParam()

        // 系统 UID（< 10000）不入栈，未知 param 退出不破坏状态。
        io.github.univers629.millet.system.FreezeGateHooks.enterAuthorizedThawUid(outer, 1000)
        assertFalse(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(1000))
        io.github.univers629.millet.system.FreezeGateHooks.exitAuthorizedThawUid(unknown)

        assertFalse(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10373))
        io.github.univers629.millet.system.FreezeGateHooks.enterAuthorizedThawUid(outer, 10373)
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10373))
        assertFalse(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10296))

        io.github.univers629.millet.system.FreezeGateHooks.enterAuthorizedThawUid(inner, 10296)
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10373))
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10296))

        // 未知 param 不影响已入栈条目。
        io.github.univers629.millet.system.FreezeGateHooks.exitAuthorizedThawUid(unknown)
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10373))
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10296))

        // 乱序退出（先退 outer 再退 inner）时仍准确按引用移除并清理空栈。
        io.github.univers629.millet.system.FreezeGateHooks.exitAuthorizedThawUid(outer)
        assertFalse(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10373))
        assertTrue(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10296))

        io.github.univers629.millet.system.FreezeGateHooks.exitAuthorizedThawUid(inner)
        assertFalse(io.github.univers629.millet.system.FreezeGateHooks.isAuthorizedThawUidOnCurrentThread(10296))
    }

    @Test
    fun `clearLastToFrontIfMatches atomically clears only matching frozen package`() {
        val prevLast = io.github.univers629.millet.system.SystemState.lastToFrontPackage
        val cacheField = UidPackageCache::class.java.getDeclaredField("cache").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cacheMap = cacheField.get(UidPackageCache) as java.util.concurrent.ConcurrentHashMap<Int, List<String>>
        val prev10373 = cacheMap[10373]
        val prev10296 = cacheMap[10296]
        try {
            cacheMap[10373] = listOf("com.tencent.mobileqq")
            cacheMap[10296] = listOf("com.tencent.mm")
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = "com.tencent.mobileqq"

            // 非受管 UID 与不匹配应用不清空。
            io.github.univers629.millet.system.SystemState.clearLastToFrontIfMatches(listOf(1000, 10296))
            assertEquals("com.tencent.mobileqq", io.github.univers629.millet.system.SystemState.lastToFrontPackage)

            // 命中当前 lastToFrontPackage 的 UID 冻结后立即清空。
            io.github.univers629.millet.system.SystemState.clearLastToFrontIfMatches(listOf(10296, 10373))
            assertEquals("", io.github.univers629.millet.system.SystemState.lastToFrontPackage)
        } finally {
            if (prev10373 == null) cacheMap.remove(10373) else cacheMap[10373] = prev10373
            if (prev10296 == null) cacheMap.remove(10296) else cacheMap[10296] = prev10296
            io.github.univers629.millet.system.SystemState.lastToFrontPackage = prevLast
        }
    }

    @Test
    fun `primaryUserForceFreezePackageSnapshot isolates user 0 from dual app entries`() {
        val prefsField = PrefReader::class.java.getDeclaredField("systemPrefs").apply { isAccessible = true }
        val prevPrefs = prefsField.get(PrefReader)
        try {
            io.github.univers629.millet.system.SystemState.resetCloudFrozenWhiteListCacheForTest()
            prefsField.set(
                PrefReader,
                PrefsSnapshot(
                    forceFreezeSet = setOf("com.xiaomi.smarthome", "com.tencent.mm#999"),
                )
            )
            assertTrue(io.github.univers629.millet.system.SystemState.isPrimaryUserForceFreezePackage("com.xiaomi.smarthome"))
            assertFalse(io.github.univers629.millet.system.SystemState.isPrimaryUserForceFreezePackage("com.tencent.mm"))

            prefsField.set(PrefReader, PrefsSnapshot(forceFreezeSet = emptySet()))
            io.github.univers629.millet.system.SystemState.refreshPrimaryUserForceFreezePackageSnapshot()
            assertFalse(io.github.univers629.millet.system.SystemState.isPrimaryUserForceFreezePackage("com.xiaomi.smarthome"))
        } finally {
            prefsField.set(PrefReader, prevPrefs)
            io.github.univers629.millet.system.SystemState.resetCloudFrozenWhiteListCacheForTest()
        }
    }
}
