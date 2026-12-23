package io.github.univers629.millet.system

import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Bundle
import android.os.Process
import io.github.libxposed.api.XposedInterface
import io.github.univers629.millet.core.ActiveImeTracker
import io.github.univers629.millet.core.AppUidUtils
import io.github.univers629.millet.core.HookInstallRegistry
import io.github.univers629.millet.core.HookMode
import io.github.univers629.millet.core.HookSpec
import io.github.univers629.millet.core.Logger
import io.github.univers629.millet.core.ModernHookInstaller
import io.github.univers629.millet.core.PrefGroup
import io.github.univers629.millet.core.PrefReader
import io.github.univers629.millet.core.PrefsKeys
import io.github.univers629.millet.core.RomCapabilities
import io.github.univers629.millet.ipc.MilletIpcContract
import io.github.univers629.millet.ipc.SystemBinderService

/**
 * 作用域 `"android"`（system_server）全部安装点总装入口（S1–S34，下表仅列 S1–S20）。
 *
 * 安装点分母核对：
 * - S1 : ActivityManagerService#registerReceiverWithFeature (before)
 * - S2 : GreezeManagerService#<init> (after) —— 捕获句柄 + UpdateDialog 初始化闸门（2 条构造器 Hook）
 * - S3 : AurogonImmobulusMode#<init> (after)
 * - S4 : ProcessList#addProcessNameLocked (before)
 * - S5 : ProcessErrorStateRecord#appNotResponding (before, 反射 + 10 参回退)
 * - S6 : GreezeManagerService#freezeUids (after)
 * - S7 : GreezeManagerService#freezeAction (before)
 * - S8 : AurogonImmobulusMode#checkAppStatusForFreeze (before)
 * - S9 : BroadcastSkipPolicy#shouldSkipMessage (replace, SDK_INT > 33)
 * - S10: BroadcastQueue#deliverToRegisteredReceiverLocked (replace, SDK_INT <= 33) —— 与 S9 二选一
 * - S11: ActivityManagerService#setSystemProcess (before)
 * - S12: DeviceIdleController#onStart (after)
 * - S13: DeviceIdleController#motionLocked (before)
 * - S14: DeviceIdleController#moveToStateLocked (before + after)
 * - S15: ProcessList#removeProcessNameLocked (after, 无条件)
 * - S16: ProcessList#handleProcessStartedLocked (after, simplifyLog 门控)
 * - S17: GreezeManagerService#freezeProcess (after, simplifyLog 门控)
 * - S18: GreezeManagerService#thawProcess (before + after, 全版本)
 * - S19: AnrHelper#appNotResponding / deferAppNotResponding (before, 遍历 getDeclaredMethods())
 * - S20: GreezeManagerService#thawUid (before)
 * - S34: DeviceIdleController#isUpcomingAlarmClock (before, 强制推进期间全状态短路)
 * - S41: AlarmManagerService#adjustIdleUntilTime (before, 强制深睡期间跳过提前唤醒裁切)
 * - S42: DeviceIdleController#updateActiveConstraintsLocked (after, 强制推进前置阶段清零阻塞约束计数)
 */
object SystemHooks {

    private const val CLASS_AMS = "com.android.server.am.ActivityManagerService"
    private const val CLASS_IAPPLICATION_THREAD = "android.app.IApplicationThread"
    private const val CLASS_IINTENT_RECEIVER = "android.content.IIntentReceiver"

    private fun registerPrefReloadCallback() {
        PrefReader.onSystemGroupReloaded = { changedKey, group, snapshot ->
            when (group) {
                PrefGroup.MILLET_FLAGS -> {
                    if (changedKey == PrefsKeys.SIMPLIFY_LOG && !snapshot.simplifyLog) {
                        SystemState.clearAllPidFreezeRecords()
                    }
                    if (changedKey == PrefsKeys.IS_LOG || changedKey == PrefsKeys.BATTERY_CHANGE_OBSERVE) {
                        BroadcastAndDozeHooks.updateBatteryObservation(snapshot.isLog || snapshot.batteryChangeObserve)
                    }
                    if (changedKey == PrefsKeys.FREEZE_STATS) {
                        FreezeStatsRecorder.onEnabledChanged(snapshot.freezeStats)
                    }
                    if (changedKey == PrefsKeys.FREEZE_DUAL_APP) {
                        SystemState.syncDualAppSupportToAurogon(snapshot.freezeDualApp)
                        if (snapshot.freezeDualApp) {
                            ForceFreezeBridge.applyAsync(force = true)
                        }
                    }
                    if (changedKey == PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST) {
                        SystemState.syncCloudFrozenWhiteListToListAppsManager(snapshot.blockCloudFrozenWhitelist)
                    }
                    if (changedKey == PrefsKeys.POST_FREEZE_COMPACT) {
                        PostFreezeCompactor.onEnabledChanged(snapshot.postFreezeCompact)
                    }
                    if (changedKey == PrefsKeys.DEFER_FROZEN_PERIODIC) {
                        FrozenAlarmDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                        FrozenJobAndSyncDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                    }
                    if (changedKey == "*") {
                        SystemState.syncDualAppSupportToAurogon(snapshot.freezeDualApp)
                        SystemState.syncCloudFrozenWhiteListToListAppsManager(snapshot.blockCloudFrozenWhitelist)
                        PostFreezeCompactor.onEnabledChanged(snapshot.postFreezeCompact)
                        FrozenAlarmDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                        FrozenJobAndSyncDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                    }
                }

                PrefGroup.DOZE_FLAGS -> BroadcastAndDozeHooks.onDozeConfigChanged()

                PrefGroup.APP_SETS -> {
                    if (changedKey == PrefsKeys.WHITE_APP_SET || changedKey == "*") {
                        // 白名单变更时同步刷新 S44 快照并对 ListAppsManager.USE_DATA_WHITE_LIST 做差分增删，
                        // 同时立即解冻此前已处于冻结态的新增白名单 UID。
                        runCatching { SystemState.syncUserWhiteListToListAppsManager() }
                            .onFailure { Logger.error("热同步 ListAppsManager 免冻白名单失败", it) }
                        runCatching { SystemState.thawWhitelistedFrozenUids(snapshot.whiteAppSet) }
                            .onFailure { Logger.error("解冻免冻白名单应用失败", it) }
                    }
                    if (changedKey == PrefsKeys.FORCE_FREEZE_SET || changedKey == "*") {
                        SystemState.refreshPrimaryUserForceFreezePackageSnapshot()
                    }
                    if (changedKey == PrefsKeys.OOM_PROTECT_SET ||
                        changedKey == PrefsKeys.WHITE_APP_SET ||
                        changedKey == "*"
                    ) {
                        OomRetentionController.onConfigReloaded(snapshot)
                    }
                    if (changedKey == PrefsKeys.BLOCK_THAW_SET || changedKey == "*") {
                        FrozenAlarmDeferral.onBlockThawSetChanged()
                    }
                    when (changedKey) {
                        PrefsKeys.MESSAGE_APP_SET,
                        PrefsKeys.FORCE_FREEZE_SET,
                        PrefsKeys.WHITE_APP_SET,
                        PrefsKeys.BLOCK_THAW_SET,
                        PrefsKeys.IGNORE_NETWORK_WAKE_SET,
                        "*" -> {
                            SystemState.syncMessageAppsToAurogon()
                            BroadcastAndDozeHooks.scheduleMessageDozeSync()
                        }
                    }
                    if (changedKey == PrefsKeys.MESSAGE_APP_SET || changedKey == "*") {
                        MessageAppNetworkWake.syncAsync()
                    }
                    if (changedKey == PrefsKeys.FORCE_FREEZE_SET) {
                        // 名单变化后立刻重下发，不必等下一次亮灭屏或重启
                        ForceFreezeBridge.applyAsync()
                    }
                }

                else -> Unit
            }
        }
    }

    private fun buildPreAnrSpecs(): List<HookSpec> = listOf(
        buildS1RegisterReceiverHook(),
        FreezeGateHooks.buildS2GreezeInitHook(),
        FreezeGateHooks.buildS3AurogonInitHook(),
        AnrAndProcessHooks.buildS4AddProcessNameHook(),
        AnrAndProcessHooks.buildS15RemoveProcessNameHook(),
        AnrAndProcessHooks.buildS16HandleProcessStartedHook(),
        FreezeGateHooks.buildS17FreezeProcessHook()
    )

    private fun buildPostAnrSpecs(classLoader: ClassLoader): List<HookSpec> = listOf(
        AnrAndProcessHooks.buildS5ProcessErrorAnrHook(),
        FreezeGateHooks.buildS6FreezeUidsHook(),
        FreezeGateHooks.buildS23FreezePidsHook(),
        FreezeGateHooks.buildS20ThawUidHook(),
        // 紧邻 S20 安装 S18，收窄热重载期间 S20/S18 跨代切换窗口
        FreezeGateHooks.buildS18ThawProcessHook(),
        FreezeGateHooks.buildS21ThawUidsProbeHook(),
        FreezeGateHooks.buildS22DispatchThawProbeHook(),
        FreezeGateHooks.buildS7FreezeActionHook(),
        FreezeGateHooks.buildS8CheckAppStatusForFreezeHook(),
        FreezeGateHooks.buildS28DoubleAppUidValidHook(),
        FreezeGateHooks.buildS29ScrOffStateHook(),
        FreezeGateHooks.buildS30NotifyExecuteServicesHook(classLoader),
        FreezeGateHooks.buildS31AurogonUpdateTargetListHook(classLoader),
        FreezeGateHooks.buildS32CloudFrozenWhiteListHook(),
        FreezeGateHooks.buildS33PolicyMakerAllowFreezeHook(),
        // OS3/OS4：ListAppsManager 免冻白名单同步与查询、AurogonFilterManager NO_RESTRICT 过滤收紧
        FreezeGateHooks.buildS43ListAppsManagerInitHook(),
        FreezeGateHooks.buildS44WhiteListQueryHook(),
        FreezeGateHooks.buildS45AurogonFilterHook(),
        // Launch Mode 3 秒窗口源头策略守卫（仅按原始原因拦 packet/execute_service 及国际版自启动入队）
        FreezeGateHooks.buildS66LmReportNetHook(),
        FreezeGateHooks.buildS67LmExecuteServiceHook(classLoader),
        FreezeGateHooks.buildS68LmQuitListGuardHook(classLoader),
        BroadcastAndDozeHooks.buildS9BroadcastSkipPolicyHook(),
        BroadcastAndDozeHooks.buildS9StaticBroadcastSkipHook(),
        BroadcastAndDozeHooks.buildS10BroadcastQueueDeliverHook(),
        FreezeGateHooks.buildS24AllowBroadcastHook(),
        FreezeGateHooks.buildS25DeferBroadcastHook(),
        FreezeGateHooks.buildS26ThawUidAsyncHook(),
        FreezeGateHooks.buildS27ThawAllHook(),
        BroadcastAndDozeHooks.buildS11AmsSetSystemProcessHook(),
        BroadcastAndDozeHooks.buildS12DeviceIdleOnStartHook(),
        BroadcastAndDozeHooks.buildS13DeviceIdleMotionLockedHook(),
        BroadcastAndDozeHooks.buildS14DeviceIdleMoveToStateHook(),
        BroadcastAndDozeHooks.buildS34DeviceIdleUpcomingAlarmHook(),
        BroadcastAndDozeHooks.buildS38DeviceIdleBecomeActiveHook(),
        BroadcastAndDozeHooks.buildS39DeviceIdleStepStateHook(),
        BroadcastAndDozeHooks.buildS40DeviceIdleEventHook(),
        BroadcastAndDozeHooks.buildS41AlarmAdjustIdleUntilHook(),
        BroadcastAndDozeHooks.buildS42DeviceIdleConstraintsHook(),
        BroadcastAndDozeHooks.buildS46DeviceIdleWhitelistAppIdsHook(),
        OomRetentionController.buildS47OomAdjusterHook(classLoader),
        PostFreezeCompactor.buildS48CachedAppOptimizerInitHook(),
        BackgroundServiceWakeGate.buildS49StartServiceHook(),
        BackgroundServiceWakeGate.buildS50BindServiceHook(),
        FrozenAlarmDeferral.buildS51AlarmDeliverHook(),
        FrozenAlarmDeferral.buildS52AlarmSetImplHook(),
        FrozenJobAndSyncDeferral.buildS53JobReadyHook(),
        FrozenJobAndSyncDeferral.buildS54JobCompletedHook(),
        AutofillCredentialShield.buildS57AutofillStartHook(),
        AutofillCredentialShield.buildS58AutofillEndHook(),
        AutofillCredentialShield.buildS59CredentialStartHook(),
        AutofillCredentialShield.buildS60CredentialEndHook(),
        HardwareCodecGuard.buildS61NoteStartVideoHook(),
        HardwareCodecGuard.buildS62NoteStopVideoHook(),
        HardwareCodecGuard.buildS63NoteResetVideoHook(),
        FrozenSensorController.buildS64NoteStartSensorHook(),
        FrozenSensorController.buildS65NoteStopSensorHook(),
        FreezeGateHooks.buildS2GreezeLifecycleReadyHook(),
        FreezeGateHooks.buildWakeLockHook(),
        FreezeGateHooks.buildSystemProcessManagerKillHook()
    )

    /**
     * 在 system_server 中通过 Modern LibXposed (API 102) 安装全部系统侧 Hook。
     */
    fun installAllModern(xposed: XposedInterface, classLoader: ClassLoader) {
        SystemState.hasAurogonIsUidValid = RomCapabilities.hasMethod(
            "com.miui.server.greeze.AurogonImmobulusMode",
            "isUidValid",
            classLoader
        )
        registerPrefReloadCallback()
        BroadcastAndDozeHooks.onStandbyExitedListener = { reason ->
            FrozenAlarmDeferral.onStandbyExited(reason)
            FrozenJobAndSyncDeferral.onStandbyExited(reason)
        }

        // 1. 安装 S1..S4, S15, S16..S18
        ModernHookInstaller.installAll(
            xposed,
            classLoader,
            RomCapabilities.filterInstallable(buildPreAnrSpecs(), classLoader, "系统侧")
        )

        // 2. 安装 S19
        AnrAndProcessHooks.installS19AnrHelperHooksModern(xposed, classLoader)

        // 2.5 安装 S55（消息应用冻结期长连接保护，需运行期取得 ConnectivityService 实例）
        FrozenSocketRetention.install(xposed, classLoader)

        // 2.6 唤醒窗口：切网短解冻与推送到达提前收尾
        MessageAppWakeWindow.installNetworkMonitor()
        MessageAppWakeWindow.installNotificationHook(xposed, classLoader)

        // 3. 安装 S5..S14, S20, S28..S31, 以及 S2_Gate
        ModernHookInstaller.installAll(
            xposed,
            classLoader,
            RomCapabilities.filterInstallable(buildPostAnrSpecs(classLoader), classLoader, "系统侧")
        )

        val s22Installed = HookInstallRegistry.snapshot()
            .any { it.id == "S22" && it.state == HookInstallRegistry.State.INSTALLED }
        FreezeStatsRecorder.setDispatchThawEventActive(s22Installed)

        if (PrefReader.systemPrefs.blockCloudFrozenWhitelist) {
            SystemState.syncCloudFrozenWhiteListToListAppsManager(block = true, classLoader = classLoader)
        }
        // OS3/OS4：ListAppsManager 可能早于 Hook 完成构造，启动期补同步一次主用户免冻白名单与强冻快照
        SystemState.refreshPrimaryUserWhitePackageSnapshot()
        SystemState.refreshPrimaryUserForceFreezePackageSnapshot()
        ActiveImeTracker.warmUpAsync(SystemState.systemContext)
        runCatching { SystemState.syncUserWhiteListToListAppsManager(loader = classLoader) }
            .onSuccess { delta ->
                if (delta != null && (delta.first > 0 || delta.second > 0)) {
                    Logger.alwaysInfo("ListAppsManager 免冻白名单同步：+${delta.first}/-${delta.second}")
                }
            }
            .onFailure { Logger.error("ListAppsManager 免冻白名单同步失败", it) }
        if (SystemState.isGreezeReady) {
            SystemState.syncMessageAppsToAurogon()
            BroadcastAndDozeHooks.scheduleMessageDozeSync()
            // 热重载后 Greeze 已存在的场景不会重走 S2_Gate，这里补一次消息应用网络唤醒关注表同步
            MessageAppNetworkWake.syncAsync()
        }

        Logger.alwaysWarn("Hook 安装结果[系统侧]: ${HookInstallRegistry.summary()}")
    }

    /**
     * 热重载卸载前回收 system_server 侧的输入法观察者、亮灭屏/电量广播接收器、定时统计及 Binder 客户端回调。
     */
    fun onHotReloading() {
        try { ModuleCleanupManager.unregisterUninstallReceiver() } catch (_: Throwable) {}
        try { ForceFreezeBridge.onHotReloading() } catch (_: Throwable) {}
        // 先收敛 Doze 退出并同步汇报给统计引擎，再由 FreezeStatsRecorder 落盘，防止 Doze 会话统计丢失
        try { BroadcastAndDozeHooks.onHotReloading() } catch (_: Throwable) {}
        try { FreezeStatsRecorder.onHotReloading() } catch (_: Throwable) {}
        try { FreezeGateHooks.onHotReloading() } catch (_: Throwable) {}
        try { ActiveImeTracker.onHotReloading() } catch (_: Throwable) {}
        try { SystemBinderService.onHotReloading() } catch (_: Throwable) {}
        try { ForegroundState.stop() } catch (_: Throwable) {}
        try { FreezeRejectionTracker.clear() } catch (_: Throwable) {}
        try { OomRetentionController.onHotReloading() } catch (_: Throwable) {}
        try { PostFreezeCompactor.onHotReloading() } catch (_: Throwable) {}
        // 延后中的 Alarm / Job 必须先于后台线程回收同步交回系统，否则随旧代 ClassLoader 一起丢失
        try { FrozenAlarmDeferral.onHotReloading() } catch (_: Throwable) {}
        try { FrozenJobAndSyncDeferral.onHotReloading() } catch (_: Throwable) {}
        try { MessageAppNetworkWake.onHotReloading() } catch (_: Throwable) {}
        try { FrozenSocketRetention.onHotReloading() } catch (_: Throwable) {}
        try { MessageAppWakeWindow.onHotReloading() } catch (_: Throwable) {}
        try { BackgroundServiceWakeGate.onHotReloading() } catch (_: Throwable) {}
        try { OnDemandDownloadShield.onHotReloading() } catch (_: Throwable) {}
        try { AutofillCredentialShield.onHotReloading() } catch (_: Throwable) {}
        try { HardwareCodecGuard.onHotReloading() } catch (_: Throwable) {}
        // 先停止并等待 BackgroundMemoryExecutor 退出，再由 FrozenSensorController 同步恢复已暂停传感器，
        // 避免在途工作线程在恢复后再次下发 allow=false 导致传感器跨热重载永久失活
        try { BackgroundMemoryExecutor.onHotReloading() } catch (_: Throwable) {}
        try { FrozenSensorController.onHotReloading() } catch (_: Throwable) {}
        try { io.github.univers629.millet.core.ModernInvokerCache.clear() } catch (_: Throwable) {}
        try { io.github.univers629.millet.core.UidPackageCache.shutdown() } catch (_: Throwable) {}
        try { SystemState.onHotReloading() } catch (_: Throwable) {}
        BroadcastAndDozeHooks.onStandbyExitedListener = null
        PrefReader.onSystemGroupReloaded = null
    }

    /**
     * S1（PA(6)）：ActivityManagerService#registerReceiverWithFeature
     * 真机签名（9 参，返回 Intent）：
     * `(IApplicationThread, String, String, String, IIntentReceiver, IntentFilter, String, int, int) -> Intent`
     * 当调用方注册的 IntentFilter 包含 `"XMillet-Binder"` 时，构造伪粘性 Intent 并将
     * `SystemBinderService.binderMap` 中的 `"system"` Binder 塞进 extras 返回。
     */
    private fun buildS1RegisterReceiverHook(): HookSpec = HookSpec(
        id = "S1",
        name = "ActivityManagerService#registerReceiverWithFeature",
        targetClass = CLASS_AMS,
        methodName = "registerReceiverWithFeature",
        paramTypes = listOf(
            CLASS_IAPPLICATION_THREAD,
            String::class.java,
            String::class.java,
            String::class.java,
            CLASS_IINTENT_RECEIVER,
            IntentFilter::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        ),
        paramResolver = { _, clazz ->
            val match = clazz.declaredMethods.firstOrNull {
                it.name == "registerReceiverWithFeature" &&
                    it.parameterTypes.any { pt -> pt == IntentFilter::class.java }
            }
            match?.parameterTypes?.toList()
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val filter = param.args.firstNotNullOfOrNull { it as? IntentFilter } ?: return@HookSpec
            if (filter.hasAction(MilletIpcContract.ACTION_XMILLET_BINDER)) {
                val callingUid = Binder.getCallingUid()
                if (!isAuthorizedBinderHandshakeUid(callingUid)) {
                    Logger.alwaysWarn("S1: 拒绝未授权进程握手请求: uid=$callingUid")
                    return@HookSpec
                }
                val bundle = Bundle()
                for ((key, binder) in SystemBinderService.binderMap) {
                    bundle.putBinder(key, binder)
                }
                val replyIntent = Intent().apply {
                    putExtras(bundle)
                }
                Logger.alwaysInfo("S1: 命中 Binder 注册握手请求, 返回 binders: " + SystemBinderService.binderMap.keys)
                param.result = replyIntent
            }
        }
    )

    private fun isAuthorizedBinderHandshakeUid(callingUid: Int): Boolean {
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) return true
        if (AppUidUtils.userIdOf(callingUid) != AppUidUtils.PRIMARY_USER_ID) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val pm = SystemState.systemContext?.packageManager ?: return false
            val pkgs = pm.getPackagesForUid(callingUid) ?: return false
            pkgs.any { it == PrefsKeys.MODULE_PACKAGE || it == "com.miui.powerkeeper" }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}
