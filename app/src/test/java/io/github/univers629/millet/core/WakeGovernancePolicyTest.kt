package io.github.univers629.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeGovernancePolicyTest {

    @Test
    fun `shouldDeferAlarmDelivery requires enabled screen-off unplugged frozen non-exempt target`() {
        assertTrue(deferAlarm(repeatIntervalMs = 30 * 60_000L))
        assertFalse("开关关闭不干预", deferAlarm(repeatIntervalMs = 60_000L, enabled = false))
        assertFalse("亮屏不延后", deferAlarm(repeatIntervalMs = 60_000L, isScreenOff = false))
        assertFalse("充电中不延后", deferAlarm(repeatIntervalMs = 60_000L, isCharging = true))
        assertFalse("系统闹钟不延后", deferAlarm(repeatIntervalMs = 60_000L, isAlarmClock = true))
        assertFalse("未冻结目标不延后", deferAlarm(repeatIntervalMs = 60_000L, targetIsFrozen = false))
        assertFalse("系统/核心进程不延后", deferAlarm(repeatIntervalMs = 60_000L, targetIsSystemOrCore = true))
        assertFalse("豁免应用不延后", deferAlarm(repeatIntervalMs = 60_000L, targetIsExempt = true))
        assertFalse("单次闹钟且无自重排证据不延后", deferAlarm(repeatIntervalMs = 0L))
        assertTrue("单次闹钟但已确认快速自重排", deferAlarm(repeatIntervalMs = 0L, isRapidSelfRearm = true))
        assertTrue("完全冻结目标单发闹钟也延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true))
        assertFalse("开关关闭时单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, enabled = false))
        assertFalse("亮屏时单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, isScreenOff = false))
        assertFalse("充电时单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, isCharging = true))
        assertFalse("未冻结目标单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, targetIsFrozen = false))
        assertFalse("豁免应用单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, targetIsExempt = true))
        assertFalse("系统闹钟单发不延后", deferAlarm(repeatIntervalMs = 0L, deferSingleShot = true, isAlarmClock = true))

        // 禁止后台解冻（alwaysDeferWhenFrozen）在亮屏、充电、全局开关关闭时均延后非闹钟 Alarm，直至解冻
        assertTrue(
            "亮屏时禁止后台解冻应用延后 Alarm",
            deferAlarm(repeatIntervalMs = 0L, isScreenOff = false, alwaysDeferWhenFrozen = true),
        )
        assertTrue(
            "充电时禁止后台解冻应用延后 Alarm",
            deferAlarm(repeatIntervalMs = 0L, isCharging = true, alwaysDeferWhenFrozen = true),
        )
        assertTrue(
            "全局息屏延后开关关闭时禁止后台解冻应用仍延后 Alarm",
            deferAlarm(repeatIntervalMs = 0L, enabled = false, isScreenOff = false, alwaysDeferWhenFrozen = true),
        )
        assertFalse(
            "真实闹钟时钟始终放行",
            deferAlarm(repeatIntervalMs = 0L, isAlarmClock = true, alwaysDeferWhenFrozen = true),
        )
        assertFalse(
            "豁免应用始终放行",
            deferAlarm(repeatIntervalMs = 0L, targetIsExempt = true, alwaysDeferWhenFrozen = true),
        )
        assertFalse(
            "未冻结应用始终放行",
            deferAlarm(repeatIntervalMs = 0L, targetIsFrozen = false, alwaysDeferWhenFrozen = true),
        )
    }

    @Test
    fun `alarm rearm history flags callback rearm only for imminent reschedules`() {
        val history = AlarmRearmHistory<String>()
        history.recordDelivery("k", nowElapsedMs = 10_000L)
        assertTrue(history.recordSet("k", triggerElapsedMs = 40_000L, nowElapsedMs = 11_000L))
        assertTrue(history.isKnownRapidSelfRearm("k", nowElapsedMs = 12_000L))
        assertFalse("证据过期后失效", history.isKnownRapidSelfRearm("k", nowElapsedMs = 12_000L + 31 * 60_000L))

        val late = AlarmRearmHistory<String>()
        late.recordDelivery("k", nowElapsedMs = 10_000L)
        assertFalse("超出回调窗口不算回调内自重排", late.recordSet("k", 40_000L, 10_000L + 6_000L))
        assertFalse("远距离触发不算高频心跳", late.recordSet("k", 10_000L + 10 * 60_000L, 11_000L))

        val unknown = AlarmRearmHistory<String>()
        assertFalse("未投递过的键不推断自重排", unknown.recordSet("k", 40_000L, 11_000L))
    }

    @Test
    fun `alarm rearm history detects high frequency redelivery`() {
        val history = AlarmRearmHistory<String>()
        history.recordDelivery("k", 1_000L)
        history.recordDelivery("k", 2_000L)
        assertFalse(history.isKnownRapidSelfRearm("k", 2_500L))
        history.recordDelivery("k", 3_000L)
        assertTrue("3 分钟内 >=3 次视为高频轮询", history.isKnownRapidSelfRearm("k", 3_500L))
        history.clear()
        assertEquals(0, history.size())
    }

    @Test
    fun `shouldDeferJob keeps expedited user-initiated high priority and retry jobs`() {
        assertTrue(deferJob(isPeriodic = true))
        assertFalse("开关关闭不干预", deferJob(isPeriodic = true, enabled = false))
        assertFalse("亮屏不延后", deferJob(isPeriodic = true, isScreenOff = false))
        assertFalse("充电中不延后", deferJob(isPeriodic = true, isCharging = true))
        assertFalse("未冻结目标不延后", deferJob(isPeriodic = true, targetIsFrozen = false))
        assertFalse("系统/核心进程不延后", deferJob(isPeriodic = true, targetIsSystemOrCore = true))
        assertFalse("豁免应用不延后", deferJob(isPeriodic = true, targetIsExempt = true))
        assertFalse("加急任务不延后", deferJob(isPeriodic = true, isExpedited = true))
        assertFalse("用户发起任务不延后", deferJob(isPeriodic = true, isUserInitiated = true))
        assertFalse("高优任务不延后", deferJob(isPeriodic = true, priority = FrozenJobAndSyncPolicy.PRIORITY_HIGH))
        assertFalse("失败重试不延后", deferJob(isPeriodic = true, numFailures = 1))
        assertTrue("链式自重排任务延后", deferJob(isPeriodic = false, isChainedSelfReschedule = true))
        assertTrue("自动账号同步延后", deferJob(isPeriodic = false, isAutomaticAccountSync = true))
        assertFalse("手动同步不延后", deferJob(isPeriodic = false, isAutomaticAccountSync = true, isManualOrExpeditedSync = true))
        assertFalse("非周期且无链式证据不延后", deferJob(isPeriodic = false))
    }

    @Test
    fun `manual or expedited sync detection honours every escape hatch`() {
        assertFalse(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(0, 1, false, false, false))
        assertTrue(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(1, 1, false, false, false))
        assertTrue(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(0, FrozenJobAndSyncPolicy.SYNC_SOURCE_USER, false, false, false))
        assertTrue(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(0, 1, extraForce = true, false, false))
        assertTrue(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(0, 1, false, extraExpedited = true, false))
        assertTrue(FrozenJobAndSyncPolicy.isManualOrExpeditedSync(0, 1, false, false, extraIgnoreBackoff = true))
    }

    @Test
    fun `self rescheduled job history only links reschedules inside the chain window`() {
        val history = SelfRescheduledJobHistory()
        history.recordCompleted(uid = 10123, jobId = 7, nowElapsedMs = 1_000L)
        assertTrue(history.isChainedSelfReschedule(10123, 7, enqueueElapsedMs = 20_000L, nowElapsedMs = 25_000L))
        assertFalse("超出 30 秒窗口不算链式", history.isChainedSelfReschedule(10123, 7, 60_000L, 61_000L))
        assertFalse("不同 jobId 不算链式", history.isChainedSelfReschedule(10123, 8, 20_000L, 25_000L))
        assertFalse("入队早于完成时间不算链式", history.isChainedSelfReschedule(10123, 7, 500L, 25_000L))
        history.clear()
        assertEquals(0, history.size())
    }

    @Test
    fun `dynamic frozen broadcast skips unless caller is systemui push network or foreground`() {
        assertFalse("总开关关闭不干预", skipDynamic(action = "com.tencent.action.WAKE", strictEnabled = false))
        assertFalse("系统界面放行", skipDynamic(action = "com.tencent.action.WAKE", callerPackage = "com.android.systemui"))
        assertFalse(
            "厂商推送放行",
            skipDynamic(action = "com.xiaomi.mipush.RECEIVE_MESSAGE", callerPackage = "com.xiaomi.xmsf"),
        )
        assertFalse("网络变化放行", skipDynamic(action = "android.net.conn.CONNECTIVITY_CHANGE"))
        assertFalse(
            "前台跨应用调用方放行",
            skipDynamic(action = "com.tencent.action.WAKE", callerPackage = "com.tencent.mobileqq", callerIsForeground = true),
        )
        assertTrue("普通后台第三方广播跳过", skipDynamic(action = "com.tencent.action.WAKE"))
        assertTrue("保活心跳标记优先跳过", skipDynamic(action = "com.tencent.msf.HEARTBEAT", callerPackage = "com.tencent.mobileqq"))
    }

    @Test
    fun `static frozen broadcast exempts protected targets and critical system actions`() {
        assertFalse("总开关关闭不干预", skipStatic(action = "com.tencent.action.WAKE", strictEnabled = false))
        assertFalse("目标未冻结", skipStatic(action = "com.tencent.action.WAKE", targetIsFrozen = false))
        assertFalse("豁免目标", skipStatic(action = "com.tencent.action.WAKE", targetIsProtected = true))
        assertFalse("输入法进程", skipStatic(action = "com.tencent.action.WAKE", targetIsActiveIme = true))
        assertFalse("关键系统广播", skipStatic(action = "android.intent.action.BOOT_COMPLETED"))
        assertFalse(
            "消息应用核心网络广播",
            skipStatic(action = "android.net.conn.CONNECTIVITY_CHANGE", targetIsMessageApp = true),
        )
        assertFalse(
            "前台跨应用调用方",
            skipStatic(action = "com.tencent.action.WAKE", callerPackage = "com.tencent.mobileqq", callerIsForeground = true),
        )
        assertTrue("消息应用非核心网络广播", skipStatic(action = "com.tencent.action.WAKE", targetIsMessageApp = true))
        assertTrue("普通冻结目标广播", skipStatic(action = "com.tencent.action.WAKE"))
    }

    @Test
    fun `cross-app service gate blocks only confirmed background third-party callers`() {
        assertTrue("后台第三方拉冻结应用", blockService())
        assertFalse("开关关闭", blockService(enabled = false))
        assertFalse("前台服务启动", blockService(fgRequired = true))
        assertFalse("携带授权数据", blockService(hasUriGrantOrData = true))
        assertFalse("系统调用方", blockService(callerUid = 1000))
        assertFalse("同应用自拉", blockService(callerUid = 10101, targetUid = 10101))
        assertFalse("可信核心应用", blockService(callerPackage = "com.android.settings"))
        assertFalse("调用方为系统核心", blockService(callerIsSystemOrCore = true))
        assertFalse("调用方无法确认在后台", blockService(callerIsConfirmedBackground = false))
        assertFalse("目标未冻结", blockService(targetIsFrozen = false))
        assertFalse("目标为系统应用", blockService(targetIsSystemOrCore = true))
        assertFalse("目标豁免", blockService(targetIsExempt = true))
    }

    private fun skipDynamic(
        action: String?,
        strictEnabled: Boolean = true,
        callerUid: Int = 10100,
        targetUid: Int = 10101,
        callerPackage: String? = "com.example.caller",
        callerIsForeground: Boolean = false,
    ): Boolean = BroadcastGovernancePolicy.shouldSkipFrozenMessageDynamicBroadcast(
        strictEnabled = strictEnabled,
        action = action,
        callerUid = callerUid,
        targetUid = targetUid,
        callerPackage = callerPackage,
        callerIsForeground = callerIsForeground,
    )

    private fun skipStatic(
        action: String?,
        strictEnabled: Boolean = true,
        callerUid: Int = 10100,
        targetUid: Int = 10101,
        callerPackage: String? = "com.example.caller",
        callerIsForeground: Boolean = false,
        targetIsFrozen: Boolean = true,
        targetIsProtected: Boolean = false,
        targetIsMessageApp: Boolean = false,
        targetIsActiveIme: Boolean = false,
    ): Boolean = BroadcastGovernancePolicy.shouldSkipFrozenStaticBroadcast(
        strictEnabled = strictEnabled,
        action = action,
        callerUid = callerUid,
        targetUid = targetUid,
        callerPackage = callerPackage,
        callerIsForeground = callerIsForeground,
        targetIsFrozen = targetIsFrozen,
        targetIsProtected = targetIsProtected,
        targetIsMessageApp = targetIsMessageApp,
        targetIsActiveIme = targetIsActiveIme,
    )

    private fun blockService(
        enabled: Boolean = true,
        fgRequired: Boolean = false,
        hasUriGrantOrData: Boolean = false,
        callerUid: Int = 10100,
        callerPackage: String? = "com.example.caller",
        callerIsSystemOrCore: Boolean = false,
        callerIsConfirmedBackground: Boolean = true,
        targetUid: Int = 10101,
        targetIsSystemOrCore: Boolean = false,
        targetIsFrozen: Boolean = true,
        targetIsExempt: Boolean = false,
    ): Boolean = BackgroundServiceWakePolicy.shouldBlockCrossAppServiceCall(
        enabled = enabled,
        fgRequired = fgRequired,
        hasUriGrantOrData = hasUriGrantOrData,
        callerUid = callerUid,
        callerPackage = callerPackage,
        callerIsSystemOrCore = callerIsSystemOrCore,
        callerIsConfirmedBackground = callerIsConfirmedBackground,
        targetUid = targetUid,
        targetIsSystemOrCore = targetIsSystemOrCore,
        targetIsFrozen = targetIsFrozen,
        targetIsExempt = targetIsExempt,
    )

    private fun deferAlarm(
        repeatIntervalMs: Long,
        enabled: Boolean = true,
        isScreenOff: Boolean = true,
        isCharging: Boolean = false,
        isAlarmClock: Boolean = false,
        targetIsFrozen: Boolean = true,
        targetIsSystemOrCore: Boolean = false,
        targetIsExempt: Boolean = false,
        isRapidSelfRearm: Boolean = false,
        deferSingleShot: Boolean = false,
        alwaysDeferWhenFrozen: Boolean = false,
    ): Boolean = FrozenAlarmPolicy.shouldDeferAlarmDelivery(
        enabled = enabled,
        isScreenOff = isScreenOff,
        isCharging = isCharging,
        isAlarmClock = isAlarmClock,
        targetIsFrozen = targetIsFrozen,
        targetIsSystemOrCore = targetIsSystemOrCore,
        targetIsExempt = targetIsExempt,
        repeatIntervalMs = repeatIntervalMs,
        isRapidSelfRearm = isRapidSelfRearm,
        deferSingleShot = deferSingleShot,
        alwaysDeferWhenFrozen = alwaysDeferWhenFrozen,
    )

    private fun deferJob(
        isPeriodic: Boolean,
        enabled: Boolean = true,
        isScreenOff: Boolean = true,
        isCharging: Boolean = false,
        targetIsFrozen: Boolean = true,
        targetIsSystemOrCore: Boolean = false,
        targetIsExempt: Boolean = false,
        isExpedited: Boolean = false,
        isUserInitiated: Boolean = false,
        priority: Int = 300,
        numFailures: Int = 0,
        isChainedSelfReschedule: Boolean = false,
        isAutomaticAccountSync: Boolean = false,
        isManualOrExpeditedSync: Boolean = false,
    ): Boolean = FrozenJobAndSyncPolicy.shouldDeferJob(
        enabled = enabled,
        isScreenOff = isScreenOff,
        isCharging = isCharging,
        targetIsFrozen = targetIsFrozen,
        targetIsSystemOrCore = targetIsSystemOrCore,
        targetIsExempt = targetIsExempt,
        isExpedited = isExpedited,
        isUserInitiated = isUserInitiated,
        priority = priority,
        numFailures = numFailures,
        isPeriodic = isPeriodic,
        isChainedSelfReschedule = isChainedSelfReschedule,
        isAutomaticAccountSync = isAutomaticAccountSync,
        isManualOrExpeditedSync = isManualOrExpeditedSync,
    )

    @Test
    fun `push notification click actions are distinguished from background push arrivals`() {
        assertTrue(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.MESSAGE_CLICKED"))
        assertTrue(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.NOTIFICATION_MESSAGE_CLICKED"))
        assertTrue(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.miui.CLICK_MESSAGE"))
        assertTrue(BroadcastGovernancePolicy.isPushNotificationClickAction("com.huawei.android.push.intent.CLICK"))
        assertTrue(BroadcastGovernancePolicy.isPushNotificationClickAction("com.vendor.push.action.NOTIFICATION_CLICK"))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.RECEIVE_MESSAGE"))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.MESSAGE_ARRIVED"))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction("com.xiaomi.mipush.COMMAND_RESULT"))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction("com.google.android.c2dm.intent.RECEIVE"))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction(null))
        assertFalse(BroadcastGovernancePolicy.isPushNotificationClickAction(""))
    }
}
