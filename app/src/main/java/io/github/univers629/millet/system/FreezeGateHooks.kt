package io.github.univers629.millet.system

import android.content.Context
import io.github.univers629.millet.core.ActiveImeTracker
import io.github.univers629.millet.core.AppGateContext
import io.github.univers629.millet.core.AppUidUtils
import io.github.univers629.millet.core.BroadcastGateVerdict
import io.github.univers629.millet.core.BuiltinProtect
import io.github.univers629.millet.core.DeoptimizeTarget
import io.github.univers629.millet.core.FreezeReasonClassifier
import io.github.univers629.millet.core.GateDecision
import io.github.univers629.millet.core.GateReason
import io.github.univers629.millet.core.HookMode
import io.github.univers629.millet.core.HookSpec
import io.github.univers629.millet.core.InterceptRule
import io.github.univers629.millet.core.Logger
import io.github.univers629.millet.core.LogThrottle
import io.github.univers629.millet.core.BroadcastGovernancePolicy
import io.github.univers629.millet.core.PrefReader
import io.github.univers629.millet.core.PrefsKeys
import io.github.univers629.millet.core.PrefsSnapshot
import io.github.univers629.millet.core.RomCapabilities
import io.github.univers629.millet.core.ServiceRoleProtection
import io.github.univers629.millet.core.StatsEventOrigin
import io.github.univers629.millet.core.ThawGateVerdict
import io.github.univers629.millet.core.UnifiedHookParam
import io.github.univers629.millet.core.XReflect

/**
 * 冻结与解冻核心三闸（S2 / S3 / S6 / S7 / S8 / S17 / S18 / S20 + UpdateDialog 初始化闸门）。
 *
 * 覆盖主线：
 * 1. 冻结闸门（S7 GreezeManagerService#freezeAction + S8 AurogonImmobulusMode#checkAppStatusForFreeze）
 * 2. 解冻压制（S20 GreezeManagerService#thawUid）
 *
 * 修正缺陷 #1：
 * - `isUidFrozen` 在 `SystemState.greezeService` 上调用
 * - `checkAppFgService` 在 `SystemState.aurogonService` 上调用
 *
 * 修正缺陷 #4：
 * 原模块 17 条解冻理由中，`activity start`、`tofront`、`MediaButton`、`receiver pkg` 4 条在真机
 * `miui-services.jar` 中不存在逐字匹配（真机实际为 `Activity Start`、` Activity Start!`、
 * `toFrontActivity`、`moveToFront`、`notifyMovetoFront` 等），导致被误拦。
 * 本实现同时收录真机精确字符串集与归一化前缀/包含匹配，杜绝误拦前台正常启动。
 */
object FreezeGateHooks {

    private const val CLASS_GREEZE_SERVICE = "com.miui.server.greeze.GreezeManagerService"
    private const val CLASS_AUROGON_MODE = "com.miui.server.greeze.AurogonImmobulusMode"
    private const val CLASS_AUROGON_APP_INFO = "com.miui.server.greeze.AurogonAppInfo"
    private const val CLASS_RUNNING_PROCESS = "com.miui.server.greeze.RunningProcess"
    private const val CLASS_LIST_APPS_MANAGER = "com.miui.server.greeze.power.ListAppsManager"
    private const val CLASS_POLICY_MAKER = "com.miui.server.greeze.power.PolicyMaker"
    private const val CLASS_AUROGON_FILTER_MANAGER = "com.miui.server.greeze.AurogonFilterManager"

    /** 统计边界深度超过该时长未更新，视为上次调用未配对退出，归零自愈。 */
    private const val STATS_DEPTH_STALE_NS = 200_000_000L

    private fun isSyncBinderThawReason(reason: String): Boolean =
        FreezeReasonClassifier.isSyncBinderThawReason(reason)

    private fun isAllowedThawReason(reason: String): Boolean =
        FreezeReasonClassifier.isAllowedThawReason(reason)

    private fun isToFrontReason(reason: String): Boolean =
        FreezeReasonClassifier.isToFrontReason(reason)

    private fun isNetworkWakeReason(reason: String): Boolean =
        FreezeReasonClassifier.isNetworkWakeReason(reason)

    private fun isChargeThawReason(reason: String): Boolean =
        FreezeReasonClassifier.isChargeThawReason(reason)

    private fun isScreenOnThawReason(reason: String): Boolean =
        FreezeReasonClassifier.isScreenOnThawReason(reason)

    /**
     * S2a（PA(3)）：GreezeManagerService#<init>(Context) —— 捕获冻结服务实例句柄。
     */
    fun buildS2GreezeInitHook(): HookSpec = HookSpec(
        id = "S2",
        name = "GreezeManagerService#<init>",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = null,
        paramTypes = listOf(Context::class.java),
        paramResolver = { _, clazz ->
            // 澎湃 1.0/2.0：<init>(Context)；澎湃 3.0（Android 16）：<init>() 无参
            clazz.declaredConstructors
                .firstOrNull { ctor -> ctor.parameterTypes.firstOrNull() == Context::class.java }
                ?.parameterTypes?.toList()
                ?: clazz.declaredConstructors.minByOrNull { it.parameterCount }?.parameterTypes?.toList()
        },
        mode = HookMode.AFTER,
        successLog = "获取冻结管理服务成功",
        after = { param ->
            if (SystemState.greezeService == null && param.thisObject != null) {
                SystemState.greezeService = param.thisObject
            }
            val ctx = param.args.firstOrNull() as? Context
            if (ctx != null && SystemState.greezeContext == null) {
                SystemState.greezeContext = ctx
            }
        }
    )

    /**
     * S2b：GreezeManagerService#<init>(Context) —— 生命周期初始化总闸门。
     * 置 `isGreezeReady = true`、记录模块更新时间、注册亮灭屏广播。
     */
    fun buildS2GreezeLifecycleReadyHook(): HookSpec = HookSpec(
        id = "S2_Gate",
        name = "GreezeManagerService#<init>_Lifecycle",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = null,
        paramTypes = listOf(Context::class.java),
        paramResolver = { _, clazz ->
            clazz.declaredConstructors
                .firstOrNull { ctor -> ctor.parameterTypes.firstOrNull() == Context::class.java }
                ?.parameterTypes?.toList()
                ?: clazz.declaredConstructors.minByOrNull { it.parameterCount }?.parameterTypes?.toList()
        },
        mode = HookMode.AFTER,
        after = { param ->
            if (SystemState.greezeService == null && param.thisObject != null) {
                SystemState.greezeService = param.thisObject
            }
            // 开启全模块总闸门
            SystemState.isGreezeReady = true

            val argCtx = param.args.firstOrNull() as? Context
            if (argCtx != null && SystemState.greezeContext == null) {
                SystemState.greezeContext = argCtx
            }
            val ctx = argCtx ?: SystemState.systemContext
            if (SystemState.moduleLastUpdateTime == -1L && ctx != null) {
                try {
                    @Suppress("DEPRECATION")
                    val pkgInfo = ctx.packageManager.getPackageInfo(PrefsKeys.MODULE_PACKAGE, 0)
                    SystemState.moduleLastUpdateTime = pkgInfo.lastUpdateTime
                } catch (_: Throwable) {
                    // 兼容未安装或旧包名场景，不中断后续亮灭屏广播注册
                }
            }

            if (ctx != null) {
                BroadcastAndDozeHooks.registerScreenStatusReceiver(ctx)
                FreezeStatsRecorder.registerScreenReceiver(ctx)
                ModuleCleanupManager.registerUninstallReceiver(ctx)
            }

            // Greeze 就绪且系统 Context 可用时补同步一次免冻白名单，展开共享 UID 兄弟包并预热 UidPackageCache
            runCatching { SystemState.syncUserWhiteListToListAppsManager() }
                .onFailure { Logger.error("Greeze 就绪后同步免冻白名单失败", it) }

            // Greeze 刚就绪：把「强制冻结」名单真正推下去（澎湃 3.0 没有 MilletPolicy 后唯一的下发通道）
            ForceFreezeBridge.applyAsync(force = true)

            // 同步活跃消息应用的深睡网络白名单（纯内存投射）
            BroadcastAndDozeHooks.scheduleMessageDozeSync()

            // 把消息应用 UID 注册进 Greeze 原生关注表，冻结后仍保留内核网络唤醒
            MessageAppNetworkWake.syncAsync()

            // Greeze 就绪后同步当前冻结态 UID 的后台 OOM 留存保护（覆盖热重载后已冻结进程）
            OomRetentionController.onConfigReloaded(PrefReader.systemPrefs)

            // 一次性回收旧版本写入的 xmillet_no_restrict_written 及对应系统键；无旧键时直接返回
            ModuleCleanupManager.scheduleLegacyMigration(ctx)
        }
    )

    /**
     * S3（PA(8)）：AurogonImmobulusMode#<init>(Context, HandlerThread, GreezeManagerService)
     * 独立捕获奥罗贡模式实例句柄（`checkAppFgService` 所在类），并同步消息白名单。
     */
    fun buildS3AurogonInitHook(): HookSpec = HookSpec(
        id = "S3",
        name = "AurogonImmobulusMode#<init>",
        targetClass = CLASS_AUROGON_MODE,
        methodName = null,
        paramTypes = listOf(
            Context::class.java,
            android.os.HandlerThread::class.java,
            CLASS_GREEZE_SERVICE
        ),
        paramResolver = { _, clazz ->
            // 澎湃 1.0/2.0：<init>(Context, HandlerThread, GreezeManagerService)；
            // 澎湃 3.0（Android 16）：<init>() 无参，且 Aurogon 只剩极简构造
            clazz.declaredConstructors
                .firstOrNull { ctor -> ctor.parameterCount == 3 }
                ?.parameterTypes?.toList()
                ?: clazz.declaredConstructors.minByOrNull { it.parameterCount }?.parameterTypes?.toList()
        },
        mode = HookMode.AFTER,
        after = { param ->
            if (SystemState.aurogonService == null && param.thisObject != null) {
                SystemState.aurogonService = param.thisObject
            }
            SystemState.syncMessageAppsToAurogon()
            SystemState.syncDualAppSupportToAurogon(PrefReader.systemPrefs.freezeDualApp)
        }
    )

    private fun buildSystemGateContext(
        uid: Int,
        pkg: String?,
        includeGreezeLiveForeground: Boolean = false,
    ): AppGateContext {
        val allPackages = SystemState.resolvePackagesForUid(uid, pkg)
        return AppGateContext(
            uid = uid,
            packageName = pkg ?: allPackages.firstOrNull(),
            packageNames = allPackages,
            isGreezeReady = SystemState.isGreezeReady,
            isUidFrozen = { SystemState.isUidFrozen(uid) },
            isCurrentlyForeground = {
                if (includeGreezeLiveForeground) {
                    allPackages.any { SystemState.isPackageCurrentlyForegroundForThaw(it) } ||
                        SystemState.isUidGreezeForegroundForThaw(uid)
                } else {
                    allPackages.any { SystemState.isPackageCurrentlyForeground(it) }
                }
            },
            serviceRoleProvider = {
                var resolved = ServiceRoleProtection.NONE
                for (candidate in allPackages) {
                    // 钩子回调可能持有 AMS/Greeze/Immobulus 锁，必须走无阻塞缓存查询
                    //（ActiveImeTracker 采用 stale-while-revalidate，既不同步 IPC 也不因 TTL 抖动）。
                    val role = ActiveImeTracker.resolveServiceRoleProtection(
                        SystemState.systemContext, candidate, uid,
                    )
                    if (role.blocksFreeze) {
                        resolved = role
                        break
                    }
                }
                resolved
            },
            hasForegroundService = { SystemState.checkAppFgService(uid) },
            isActiveLiveWallpaper = { allPackages.any { SystemState.isActiveLiveWallpaper(uid, it) } },
            isActiveAutofillService = {
                allPackages.any { ActiveImeTracker.isActiveAutofillService(SystemState.systemContext, it, uid) }
            },
            isInActiveAutofillOrCredentialSession = {
                AutofillCredentialShield.isUidInActiveSession(uid, allPackages)
            },
            isActiveNetworkTransfer = {
                OnDemandDownloadShield.isActivelyTransferring(uid)
            },
            hasActiveLowLatencyCodec = {
                HardwareCodecGuard.hasActiveLowLatencyCodec(uid)
            },
            isForegroundBinderBound = { SystemState.isForegroundBinderBound(uid) },
            isWidgetApp = { allPackages.any { SystemState.isWidgetApp(uid, it) } },
            isPushWakeGrace = { SystemState.isPushWakeGraceActive(uid) },
        )
    }

    private fun noteForegroundOrNotificationThaw(uid: Int, pkg: String?, reason: String) {
        if (!SystemState.isGreezeReady) return
        if (isToFrontReason(reason)) {
            if (!pkg.isNullOrEmpty()) {
                SystemState.lastToFrontPackage = pkg
            }
        } else if (FreezeReasonClassifier.isNotificationOpenReason(reason)) {
            // 仅授予短时 handoff 窗口以放行通知点击后的二次广播或 mipush 回调，
            // 不写入 lastToFrontPackage（PendingNotify/notifi 也会在滑动清除或行内快捷操作时触发）。
            SystemState.markPushHandoff(uid)
        }
    }

    private fun thawInterceptRule(uid: Int, pkg: String?, reason: String, prefs: PrefsSnapshot): InterceptRule? =
        (GateDecision.decideThaw(
            buildSystemGateContext(uid, pkg, includeGreezeLiveForeground = true),
            reason,
            prefs,
            pushHandoffActive = SystemState.isPushHandoffActive(uid),
            proxyNotifyCovered = SystemState.isProxyNotifyCovered(uid),
        ) as? ThawGateVerdict.Intercept)?.rule

    private fun recordThawIntercept(uid: Int, pkg: String?, reason: String, rule: InterceptRule, prefs: PrefsSnapshot) {
        if (prefs.freezeStats) FreezeStatsRecorder.recordIntercept(uid, rule, reason, pkg)
        if (prefs.isLog) {
            // Check Binder 等系统保护性解冻可能每几秒重复一次：同一规则/UID/原因在窗口内只保留一条，
            // 窗口结束时把合并条数补在行尾，避免日志被同类拦截淹没。
            val merged = LogThrottle.acquire("thaw-intercept|${rule.name}|$uid|$reason")
            if (merged >= 0) {
                Logger.warn(
                    "--系统[解冻uid]:${rule.name},拒绝[$reason]解冻[$pkg]uid:$uid${LogThrottle.suffix(merged)}"
                )
            }
        }
    }

    private data class StatsInvocation(val freeze: Boolean, val outer: Boolean,
        val uids: Set<Int>, val origin: StatsEventOrigin)
    private val statsInvocations = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<UnifiedHookParam, StatsInvocation>())
    /**
     * 当前线程上已进入的统计边界深度（使用 bootclasspath `LongArray(2)`：`[0]=depth`、`[1]=lastEnterNanos`，
     * 退出归零时立即 `remove()`，避免在宿主线程的 `ThreadLocalMap` 中驻留模块类加载器对象）。
     */
    private val statsDepth = ThreadLocal<LongArray>()

    private fun enterStatsDepth(): Boolean {
        val slot = statsDepth.get() ?: LongArray(2).also { statsDepth.set(it) }
        val now = System.nanoTime()
        if (slot[0] != 0L && now - slot[1] > STATS_DEPTH_STALE_NS) slot[0] = 0L
        val outer = slot[0] == 0L
        if (outer) slot[1] = now
        slot[0] = slot[0] + 1L
        return outer
    }

    private fun leaveStatsDepth() {
        val slot = statsDepth.get() ?: return
        if (slot[0] > 1L) {
            slot[0] = slot[0] - 1L
        } else {
            statsDepth.remove()
        }
    }

    private fun beginStats(param: UnifiedHookParam, uids: Collection<Int>, reason: String, freeze: Boolean) {
        if (!SystemState.isGreezeReady || !PrefReader.systemPrefs.freezeStats) return
        val targets = uids.filter { AppUidUtils.isManagedAppUid(it) }.toSet()
        val call: StatsInvocation
        synchronized(statsInvocations) {
            if (statsInvocations.containsKey(param)) return
            if (statsInvocations.size >= 256) statsInvocations.keys.firstOrNull()?.let { statsInvocations.remove(it) }
            val outer = enterStatsDepth()
            call = StatsInvocation(freeze, outer, targets, FreezeStatsRecorder.currentOrigin(reason))
            statsInvocations[param] = call
        }
    }

    private fun finishStats(param: UnifiedHookParam, acceptedUids: Collection<Int>, reason: String): Boolean {
        val call = statsInvocations.remove(param) ?: return false
        leaveStatsDepth()
        if (!call.outer) return false
        if (FreezeStatsRecorder.isModuleBatchActive()) return param.throwable == null && !param.isSkipped
        return param.throwable == null && !param.isSkipped
    }

    private fun recordThawAccounting(param: UnifiedHookParam, uids: IntArray, reason: String) {
        val accepted = if (param.throwable == null && !param.isSkipped) resolveEffectiveIds(param.result, uids) else emptyList()
        if (!finishStats(param, accepted, reason) || FreezeStatsRecorder.isDispatchThawEventActive) return
        for (uid in accepted) if (AppUidUtils.isManagedAppUid(uid)) FreezeStatsRecorder.recordThaw(uid, reason)
    }

    /**
     * S6（PA(5)）：GreezeManagerService#freezeUids(int[], long, int, String, boolean)
     * before 拦截受保护 UID（白名单、当前默认输入法、FGS 免冻），after 做冻结记账与日志输出。
     */
    fun buildS6FreezeUidsHook(): HookSpec = HookSpec(
        id = "S6",
        name = "GreezeManagerService#freezeUids",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "freezeUids",
        paramTypes = listOf(
            IntArray::class.java,
            Long::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Boolean::class.javaPrimitiveType!!
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val uids = param.args.getOrNull(0) as? IntArray ?: return@HookSpec
            if (uids.isEmpty()) return@HookSpec
            val prefs = PrefReader.systemPrefs
            val reason = (param.args.getOrNull(3) as? String) ?: "unknown"
            beginStats(param, uids.toList(), reason, freeze = true)
            var blocked = false
            val kept = ArrayList<Int>(uids.size)
            for (uid in uids) {
                val pkg = if (uid >= 10000) SystemState.getPackageNameForUid(uid) else null
                val gateReason = GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = true)
                if (gateReason.blocksFreeze) {
                    blocked = true
                    if (prefs.freezeStats && uid >= 10000 && gateReason.recordsProtectStat) {
                        FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                    }
                    if (prefs.isLog) Logger.info("freezeUids 跳过受保护应用[${gateReason.label}]: $pkg uid=$uid reason=$reason")
                } else {
                    kept.add(uid)
                }
            }
            if (!blocked) return@HookSpec
            if (kept.isEmpty()) {
                if (param.blockSafely()) finishStats(param, emptyList(), reason)
            } else {
                param.args[0] = kept.toIntArray()
            }
        },
        after = { param ->
            val prefs = PrefReader.systemPrefs
            val argUids = (param.args.getOrNull(0) as? IntArray) ?: IntArray(0)
            val reason = (param.args.getOrNull(3) as? String) ?: "unknown"
            val accepted = if (param.throwable == null && !param.isSkipped) resolveEffectiveIds(param.result, argUids) else emptyList()
            val fromWho = (param.args.getOrNull(2) as? Int) ?: 0
            if (SystemState.isGreezeReady && accepted.isNotEmpty()) {
                SystemState.clearLastToFrontIfMatches(accepted)
                OomRetentionController.onUidsFrozen(accepted)
                PostFreezeCompactor.onUidsFrozen(accepted)
                MessageAppNetworkWake.onUidsFrozen(accepted)
                FrozenSensorController.onUidsFrozen(
                    uids = accepted,
                    fromXMilletBridge = false,
                    fromFreezeAction = false,
                    fromWho = fromWho,
                    reason = reason,
                )
            }

            val needLog = prefs.isLog || prefs.simplifyLog
            val needStats = SystemState.isGreezeReady && prefs.freezeStats
            if (!needLog && !needStats) return@HookSpec

            val outerSuccess = finishStats(param, accepted, reason)
            if (needStats) {
                val actuallyFrozenUids = if (outerSuccess) accepted else emptyList()
                if (actuallyFrozenUids.isNotEmpty()) {
                    FreezeStatsRecorder.recordFreezeBatch(actuallyFrozenUids, reason, onlyIfNotFrozen = true)
                }
            }

            if (needLog) {
                val timeout = (param.args.getOrNull(1) as? Long) ?: 0L
                val flag = (param.args.getOrNull(4) as? Boolean) ?: false

                if (accepted.isEmpty()) return@HookSpec

                val labelList = accepted.joinToString(",") { uid ->
                    SystemState.formatAppLabelAndUid(uid)
                }

                // 冻结器会对同一批应用在几秒内重发 freeze 调用（Check Binder 扫描等），
                // 同一「原因 + 包列表」在窗口内只打印一次，重复次数补在行尾。
                val merged = LogThrottle.acquire("freeze|$reason|$labelList")
                if (merged < 0) return@HookSpec
                val suffix = LogThrottle.suffix(merged)

                if (prefs.isLog) {
                    Logger.warn("++系统[冻结Uids]:[$reason],包列表=[$labelList],time=$timeout,值=$flag,param3=$fromWho$suffix")
                    Logger.warn("冻结列表${SystemState.getFrozenUidLabels()}$suffix")
                }
                if (prefs.simplifyLog) {
                    Logger.warn("++冻结日志:冻结,因[$reason],[$labelList]$suffix")
                }
            }
        }
    )

    private fun resolveEffectiveIds(
        result: Any?,
        argIds: IntArray,
    ): List<Int> {
        return when (result) {
            is Collection<*> -> result.mapNotNull { it as? Int }.filter { it in argIds }
            is IntArray -> result.filter { it in argIds }
            is Boolean -> if (result) argIds.toList() else emptyList()
            else -> emptyList()
        }
    }

    /**
     * S7（PA(4)）：GreezeManagerService#freezeAction
     * - OS1~OS3：(int uid, int fromWho, String reason, boolean isLocked)
     * - OS4：(int uid, int fromWho, String reason, boolean isNeedCompact, boolean checkAudioGps)
     * 【冻结总闸】：
     * 1. `!isGreezeReady` -> 放行
     * 2. 包名命中 `whiteAppSet` -> 阻断冻结（返回 false）
     * 3. `LAUNCH_MODE` 特例（以及通用前台服务保护）：若包名命中 `notFreezeWhenHasFgsSet` 且
     *    `aurogonService.checkAppFgService(uid)` 判断存在前台服务 -> 阻断冻结（返回 false）
     */
    fun buildS7FreezeActionHook(): HookSpec = HookSpec(
        id = "S7",
        name = "GreezeManagerService#freezeAction",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "freezeAction",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Boolean::class.javaPrimitiveType!!
        ),
        paramResolver = { _, clazz ->
            val candidates = clazz.declaredMethods.filter { m ->
                m.name == "freezeAction" &&
                    (m.parameterCount == 4 ||
                        (m.parameterCount == 5 && m.parameterTypes[4] == Boolean::class.javaPrimitiveType)) &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[2] == String::class.java &&
                    m.parameterTypes[3] == Boolean::class.javaPrimitiveType
            }
            (candidates.firstOrNull { it.parameterCount == 4 } ?: candidates.firstOrNull())
                ?.parameterTypes
                ?.toList()
        },
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec

            val uid = (param.args.getOrNull(0) as? Int) ?: return@HookSpec
            val reason = (param.args.getOrNull(2) as? String) ?: ""
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            if (prefs.freezeStats && uid >= 10000) {
                FreezeStatsRecorder.cachePackageHint(uid, pkg)
            }

            // 1. 白名单、当前默认输入法与 FGS 豁免判定
            val gateReason = GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = true)
            when (gateReason) {
                GateReason.WHITE_LIST,
                GateReason.BUILTIN_PROTECT -> {
                    if (prefs.freezeStats && uid >= 10000) {
                        FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                    }
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}在${gateReason.label}，因此无法被冻结")
                    Logger.logEvent(Logger.Level.INFO, "FAH判断白名单阻断冻结", pkg, uid, reason)
                    param.blockSafely()
                }
                GateReason.DEFAULT_IME -> {
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}为当前默认输入法，免予冻结")
                    param.blockSafely()
                }
                GateReason.ACCESSIBILITY_SERVICE -> {
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}为已启用无障碍服务，免予冻结")
                    param.blockSafely()
                }
                GateReason.UNKNOWN_SERVICE_ROLES -> param.blockSafely()
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> {
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}正处于自动填充/通行密钥会话，免予冻结")
                    param.blockSafely()
                }
                GateReason.ACTIVE_LOW_LATENCY_CODEC -> {
                    if (prefs.freezeStats && uid >= 10000) {
                        FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                    }
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}正持有低延迟硬件视频解码器,暂缓冻结")
                    param.blockSafely()
                }
                GateReason.FOREGROUND_SERVICE -> {
                    if (prefs.freezeStats && uid >= 10000) {
                        FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                    }
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}具有前台服务,禁止冻结")
                    Logger.logEvent(Logger.Level.INFO, "FAH判断具有前台服务阻断冻结", pkg, uid, reason)
                    param.blockSafely()
                }
                GateReason.ACTIVE_NETWORK_TRANSFER -> {
                    if (prefs.freezeStats && uid >= 10000) {
                        FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                    }
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}处于活跃下载传输中,暂缓冻结")
                    param.blockSafely()
                }
                GateReason.SYSTEM_PUSH_SERVICE -> {
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}是系统推送服务并已在消息应用，保持不冻结")
                    param.blockSafely()
                }
                GateReason.PUSH_WAKE_GRACE -> {
                    if (prefs.isLog) Logger.info("FAH判断:${pkg}刚被推送唤醒,宽限期内暂缓冻结")
                    param.blockSafely()
                }
                GateReason.ALLOW_FREEZE -> Unit
            }
            if (!param.isSkipped) beginStats(param, listOf(uid), reason, freeze = true)
        },
        after = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val uid = (param.args.getOrNull(0) as? Int) ?: return@HookSpec
            if (uid < 10000) return@HookSpec
            val reason = (param.args.getOrNull(2) as? String) ?: ""
            val accepted = if (param.result == true && param.throwable == null && !param.isSkipped) listOf(uid) else emptyList()
            val fromWho = (param.args.getOrNull(1) as? Int) ?: 0
            if (accepted.isNotEmpty()) {
                SystemState.clearLastToFrontIfMatches(accepted)
                OomRetentionController.onUidsFrozen(accepted)
                PostFreezeCompactor.onUidsFrozen(accepted)
                MessageAppNetworkWake.onUidsFrozen(accepted)
                FrozenSensorController.onUidsFrozen(
                    uids = accepted,
                    fromXMilletBridge = false,
                    fromFreezeAction = true,
                    fromWho = fromWho,
                    reason = reason,
                )
            }
            val prefs = PrefReader.systemPrefs
            if (!prefs.freezeStats) return@HookSpec
            if (!finishStats(param, accepted, reason) || accepted.isEmpty()) return@HookSpec
            FreezeStatsRecorder.recordFreeze(
                uid = uid,
                reason = reason,
                packageNameHint = FreezeStatsRecorder.getCachedPackageName(uid),
                onlyIfNotFrozen = true,
            )
        }
    )

    /**
     * S8（PA(2)）：AurogonImmobulusMode#checkAppStatusForFreeze(AurogonAppInfo)
     * 【最早一道冻结否决门】：
     * 真机签名：`checkAppStatusForFreeze(Lcom/miui/server/greeze/AurogonAppInfo;)Z`
     * 返回 `false` 表示当前不允许冻结该应用。白名单应用直接在此否决。
     */
    fun buildS8CheckAppStatusForFreezeHook(): HookSpec = HookSpec(
        id = "S8",
        name = "AurogonImmobulusMode#checkAppStatusForFreeze",
        targetClass = CLASS_AUROGON_MODE,
        methodName = "checkAppStatusForFreeze",
        paramTypes = listOf(CLASS_AUROGON_APP_INFO),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val appInfoObj = param.args.getOrNull(0) ?: return@HookSpec
            val pkg = try {
                XReflect.getObjectField(appInfoObj, "mPackageName") as? String
            } catch (_: Throwable) {
                null
            } ?: return@HookSpec

            val prefs = PrefReader.systemPrefs
            val uid = resolveAurogonAppUid(appInfoObj)
            // Missing UID fields cannot identify an independent policy target.
            if (!AppUidUtils.isManagedAppUid(uid)) return@HookSpec
            val gateReason = GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = false)
            if (gateReason.blocksFreeze) {
                if (gateReason.recordsProtectStat && prefs.freezeStats) {
                    FreezeStatsRecorder.recordProtect(uid, "checkAppStatusForFreeze", pkg)
                }
                param.blockSafely()
            }
        }
    )

    private fun resolveAurogonAppUid(appInfoObj: Any): Int {
        // 字段存在性已由 XReflect 正/负缓存，热路径不再触发异常构造。
        return XReflect.getIntFieldOr(appInfoObj, "mUid", "uid")
    }

    /**
     * S17（MSH(0)）：GreezeManagerService#freezeProcess(RunningProcess, long, int, String)
     * 受 `simplifyLog` 装配期门控：记录「谁冻了谁、原因」及该 UID 下冻结进程占比。
     */
    fun buildS17FreezeProcessHook(): HookSpec = HookSpec(
        id = "S17",
        name = "GreezeManagerService#freezeProcess",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "freezeProcess",
        paramTypes = listOf(
            CLASS_RUNNING_PROCESS,
            Long::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java
        ),
        mode = HookMode.AFTER,
        gate = { PrefReader.systemPrefs.simplifyLog },
        after = { param ->
            if (!PrefReader.systemPrefs.simplifyLog) return@HookSpec
            val succeeded = (param.result as? Boolean) ?: false
            if (!succeeded) return@HookSpec

            val runningProc = param.args.getOrNull(0) ?: return@HookSpec
            val reason = (param.args.getOrNull(3) as? String) ?: "unknown"

            val uid = XReflect.getIntFieldOr(runningProc, "uid")
            val pid = XReflect.getIntFieldOr(runningProc, "pid")
            val processName = try {
                XReflect.getObjectField(runningProc, "processName") as? String
            } catch (_: Throwable) {
                null
            } ?: ""

            if (uid <= 0 || pid <= 0 || processName.contains("com.google.android.webview")) {
                return@HookSpec
            }

            Logger.postIoTask {
                if (SystemState.isSystemAppUid(uid)) return@postIoTask
                SystemState.recordPidFreezeState(uid, pid, frozen = true, reason = reason)
                val (frozenCount, totalCount, mapSnapshot) = SystemState.getUidFreezeSummary(uid)
                Logger.alwaysInfo(
                    "freezeProcess由于[$reason],冻结进程[$processName],进程冻结情况:$frozenCount/$totalCount,$mapSnapshot"
                )
            }
        }
    )

    /**
     * `S20(thawUid)` 放行当前线程解冻某 UID 期间登记于此，供内层 `S18(thawProcess)` 识别：
     * 同一 `thawUid` 循环遍历该 UID 全部 PID 时必须保持原子放行，避免循环中途外部状态刷新
     * 把前几个 PID 放行、后几个 PID 拦截，造成多进程部分解冻而部分仍冻结的半解冻状态。
     * 仅使用 bootclasspath 类型（`java.util.ArrayDeque` / `Array<Any>`）并在栈空时 `remove()`，
     * 不引入全局锁竞争，也不向宿主线程驻留模块类加载器引用。
     */
    private val authorizedThawUidStacks = ThreadLocal<java.util.ArrayDeque<Array<Any>>>()

    internal fun enterAuthorizedThawUid(param: UnifiedHookParam, uid: Int) {
        if (uid < 10000) return
        val stack = authorizedThawUidStacks.get()
            ?: java.util.ArrayDeque<Array<Any>>().also { authorizedThawUidStacks.set(it) }
        stack.addLast(arrayOf(param, uid))
    }

    internal fun isAuthorizedThawUidOnCurrentThread(uid: Int): Boolean {
        if (uid < 10000) return false
        val stack = authorizedThawUidStacks.get() ?: return false
        for (entry in stack) {
            if (entry[1] == uid) return true
        }
        return false
    }

    internal fun exitAuthorizedThawUid(param: UnifiedHookParam) {
        val stack = authorizedThawUidStacks.get() ?: return
        val top = stack.peekLast()
        if (top != null && top[0] === param) {
            stack.removeLast()
        } else {
            val iter = stack.descendingIterator()
            while (iter.hasNext()) {
                if (iter.next()[0] === param) {
                    iter.remove()
                    break
                }
            }
        }
        if (stack.isEmpty()) {
            authorizedThawUidStacks.remove()
        }
    }

    /** 热重载卸载前清理反射常量缓存（在途调用的局部线程栈与弱引用表由各自 `after` 自行收尾）。 */
    fun onHotReloading() {
        policyCannotFreeze = null
        policyFreezeAble = null
    }

    /**
     * S18（MSH(1)）：GreezeManagerService#thawProcess(int pid, int fromWho, String reason)
     * `before` 拦截绕过 `thawUid` 的单进程解冻请求（同线程由 `S20` 放行的 `thawUid` 内部循环保持原子放行）；
     * `after` 在 `simplifyLog` 开启时从 `/proc/<pid>/status` 异步反查 UID 并更新进程解冻统计。
     */
    fun buildS18ThawProcessHook(): HookSpec = HookSpec(
        id = "S18",
        name = "GreezeManagerService#thawProcess",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "thawProcess",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        gate = { true },
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Boolean::class.javaPrimitiveType) return@HookSpec
            if (!SystemState.isGreezeReady) return@HookSpec
            val pid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = (param.args.getOrNull(2) as? String) ?: return@HookSpec
            val uid = uidForPid(pid)
            if (uid < 10000) return@HookSpec
            if (isAuthorizedThawUidOnCurrentThread(uid)) return@HookSpec
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            val rule = thawInterceptRule(uid, pkg, reason, prefs) ?: return@HookSpec
            if (param.blockSafely()) {
                recordThawIntercept(uid, pkg, reason, rule, prefs)
            }
        },
        after = { param ->
            if (!PrefReader.systemPrefs.simplifyLog) return@HookSpec
            val succeeded = (param.result as? Boolean) ?: false
            if (!succeeded) return@HookSpec

            val pid = (param.args.getOrNull(0) as? Int) ?: return@HookSpec
            val reason = (param.args.getOrNull(2) as? String) ?: "unknown"

            // 投递至单线程 Handler 读取 /proc/<pid>/status，不在 Hook 回调线程内执行 IO
            Logger.postIoTask {
                val uid = SystemState.readUidFromProcStatus(pid)
                if (uid <= 0 || SystemState.isSystemAppUid(uid)) return@postIoTask

                val processName = resolveProcessNameByPid(pid) ?: "pid:$pid"
                SystemState.recordPidFreezeState(uid, pid, frozen = false, reason = reason)
                if (!processName.contains("com.google.android.webview") &&
                    !reason.equals("LAUNCH_MODE", ignoreCase = true) &&
                    !reason.equals("IMMOBULUS", ignoreCase = true)
                ) {
                    val (frozenCount, totalCount, mapSnapshot) = SystemState.getUidFreezeSummary(uid)
                    Logger.alwaysInfo(
                        "thawProcess由于[$reason],解冻进程[$processName],进程冻结情况:$frozenCount/$totalCount,$mapSnapshot"
                    )
                }
            }
        }
    )

    /** Single-UID thaw gate; accounting follows a confirmed native return. */
    fun buildS20ThawUidHook(): HookSpec = HookSpec(
        id = "S20",
        name = "GreezeManagerService#thawUid",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "thawUid",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, String::class.java),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Boolean::class.javaPrimitiveType) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = param.args.getOrNull(2) as? String ?: return@HookSpec
            beginStats(param, listOf(uid), reason, freeze = false)
            val pkg = SystemState.getPackageNameForUid(uid)
            if (pkg == null) {
                enterAuthorizedThawUid(param, uid)
                return@HookSpec
            }
            val prefs = PrefReader.systemPrefs
            noteForegroundOrNotificationThaw(uid, pkg, reason)
            val rule = thawInterceptRule(uid, pkg, reason, prefs)
            if (rule == null) {
                enterAuthorizedThawUid(param, uid)
                return@HookSpec
            }
            if (param.blockSafely()) {
                recordThawIntercept(uid, pkg, reason, rule, prefs)
                finishStats(param, emptyList(), reason)
            } else {
                enterAuthorizedThawUid(param, uid)
            }
        },
        after = { param ->
            exitAuthorizedThawUid(param)
            if ((param.method as? java.lang.reflect.Method)?.returnType != Boolean::class.javaPrimitiveType) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = param.args.getOrNull(2) as? String ?: return@HookSpec
            if (param.throwable == null && !param.isSkipped && param.result == true) {
                OomRetentionController.onUidThawed(uid)
                PostFreezeCompactor.onUidThawed(uid)
                // 冻结期间被延后的 Alarm / Job / 自动同步随解冻立即交回系统调度
                FrozenAlarmDeferral.onUidThawed(uid)
                FrozenJobAndSyncDeferral.onUidThawed(uid)
                FrozenSensorController.onUidThawed(uid)
            }
            recordThawAccounting(param, intArrayOf(uid), reason)
        }
    )

    /** Batch thaw uses the same per-UID decision as the synchronous and async gates. */
    fun buildS21ThawUidsProbeHook(): HookSpec = HookSpec(
        id = "S21",
        name = "GreezeManagerService#thawUids",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "thawUids",
        paramTypes = listOf(IntArray::class.java, Int::class.javaPrimitiveType!!, String::class.java),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != List::class.java) return@HookSpec
            val uids = param.args.getOrNull(0) as? IntArray ?: return@HookSpec
            val reason = param.args.getOrNull(2) as? String ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            // 目标全都没被冻结时（如 VIBRATOR_APP 反复解冻桌面）直接放行原调用，不做统计与日志
            if (uids.none { SystemState.isUidFrozen(it) }) return@HookSpec
            beginStats(param, uids.toList(), reason, freeze = false)
            val kept = ArrayList<Int>(uids.size)
            val blocked = ArrayList<Pair<Int, InterceptRule>>()
            val updateLastToFront = uids.size == 1 && SystemState.isGreezeReady && isToFrontReason(reason)
            val isNotificationOpen = SystemState.isGreezeReady && FreezeReasonClassifier.isNotificationOpenReason(reason)
            for (uid in uids) {
                val pkg = SystemState.getPackageNameForUid(uid)
                if (updateLastToFront && !pkg.isNullOrEmpty()) {
                    noteForegroundOrNotificationThaw(uid, pkg, reason)
                } else if (isNotificationOpen) {
                    // 双开与主应用同时冻结时 PendingIntentRecordImpl 会一次传入 2 个 UID，必须全部授予 handoff 窗口。
                    SystemState.markPushHandoff(uid)
                }
                val rule = thawInterceptRule(uid, pkg, reason, prefs)
                if (rule == null) kept.add(uid) else blocked.add(uid to rule)
            }
            if (prefs.isLog) Logger.info("批量解冻入口[$reason]: uids=[${uids.joinToString(",")}]")
            if (blocked.isEmpty()) return@HookSpec
            if (kept.isEmpty()) {
                if (!param.blockSafely()) return@HookSpec
            } else {
                param.args[0] = kept.toIntArray()
            }
            for ((uid, rule) in blocked) {
                recordThawIntercept(uid, SystemState.getPackageNameForUid(uid), reason, rule, prefs)
            }
            if (param.isSkipped) finishStats(param, emptyList(), reason)
        },
        after = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != List::class.java) return@HookSpec
            val uids = param.args.getOrNull(0) as? IntArray ?: return@HookSpec
            val reason = param.args.getOrNull(2) as? String ?: return@HookSpec
            if (param.throwable == null && !param.isSkipped) {
                val thawed = resolveEffectiveIds(param.result, uids)
                if (thawed.isNotEmpty()) {
                    OomRetentionController.onUidsThawed(thawed)
                    PostFreezeCompactor.onUidsThawed(thawed)
                    FrozenAlarmDeferral.onUidsThawed(thawed)
                    FrozenJobAndSyncDeferral.onUidsThawed(thawed)
                    FrozenSensorController.onUidsThawed(thawed)
                }
            }
            recordThawAccounting(param, uids, reason)
        }
    )
    /**
     * S22（诊断探点）：GreezeManagerService#dispatchThawEvent(int uid, String reason)
     *
     * 解冻之后的通知分发，uid + reason 都在参数里，用来确认音量键解冻到底走哪条链路。
     */
    fun buildS22DispatchThawProbeHook(): HookSpec = HookSpec(
        id = "S22",
        name = "GreezeManagerService#dispatchThawEvent",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "dispatchThawEvent",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, String::class.java),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = param.args.getOrNull(1) as? String ?: "-"
            val prefs = PrefReader.systemPrefs
            if (SystemState.isGreezeReady && prefs.freezeStats && uid >= 10000) {
                beginStats(param, listOf(uid), reason, freeze = false)
            }
            if (prefs.isLog) {
                val pkg = SystemState.getPackageNameForUid(uid) ?: "uid$uid"
                Logger.info("解冻事件[$reason]: $pkg uid=$uid")
            }
        },
        after = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = param.args.getOrNull(1) as? String ?: "-"
            val success = param.throwable == null && !param.isSkipped
            if (success && uid >= 10000) {
                OomRetentionController.onUidThawed(uid)
                PostFreezeCompactor.onUidThawed(uid)
                FrozenAlarmDeferral.onUidThawed(uid)
                FrozenJobAndSyncDeferral.onUidThawed(uid)
                FrozenSensorController.onUidThawed(uid)
            }
            finishStats(param, if (success) listOf(uid) else emptyList(), reason)
            if (success && SystemState.isGreezeReady && PrefReader.systemPrefs.freezeStats) {
                FreezeStatsRecorder.recordThaw(uid, reason)
            }
        }
    )

    /**
     * S23：【冻结闸门 - 进程级】GreezeManagerService#freezePids(...)
     *
     * 澎湃 3.0 的批量冻结还有一条只按 pid 走的分支
     * （`ActionExecute.freezeNonKeyProcesses → freezePids`），它不经过 `freezeUid` /
     * `freezeProcess`，因此免冻白名单与「前台服务不冻结」在这条路径上原本是失效的：
     * 多进程应用（微信 `:push`、QQ `:MSF` 等）的子进程会被单独冻掉。
     *
     * 这里在冻结之前把属于免冻结应用的 pid 从数组里摘掉；全部摘空时直接否决本次调用。
     */
    internal data class PidIdentity(val uid: Int, val startTicks: Long)

    private val freezePidInvocations = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<UnifiedHookParam, Map<Int, PidIdentity>>()
    )

    fun buildS23FreezePidsHook(): HookSpec = HookSpec(
        id = "S23",
        name = "GreezeManagerService#freezePids",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "freezePids",
        paramTypes = listOf(
            IntArray::class.java, Long::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!, String::class.java,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            if ((param.method as? java.lang.reflect.Method)?.returnType != List::class.java) return@HookSpec
            val pidArray = param.args.getOrNull(0) as? IntArray ?: return@HookSpec
            if (pidArray.isEmpty()) return@HookSpec
            val reason = param.args.getOrNull(3) as? String ?: return@HookSpec

            val prefs = PrefReader.systemPrefs

            var blocked = false
            val kept = ArrayList<Int>(pidArray.size)
            var protectedUids: HashSet<Int>? = null
            for (pid in pidArray) {
                val uid = uidForPid(pid)
                val pkg = if (uid > 0) SystemState.getPackageNameForUid(uid) else null
                val gateReason = GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = true)
                if (gateReason.blocksFreeze) {
                    blocked = true
                    if (prefs.freezeStats && uid >= 10000 && gateReason.recordsProtectStat) {
                        val seen = protectedUids ?: HashSet<Int>().also { protectedUids = it }
                        if (seen.add(uid)) {
                            FreezeStatsRecorder.recordProtect(uid, reason, pkg)
                        }
                    }
                    if (prefs.isLog) Logger.info("freezePids 跳过受保护应用进程[${gateReason.label}]: $pkg pid=$pid")
                } else {
                    kept.add(pid)
                }
            }

            if (blocked) {
                if (kept.isEmpty()) {
                    param.blockSafely()
                    return@HookSpec
                }
                param.args[0] = kept.toIntArray()
                Logger.logEvent(Logger.Level.INFO, "freezePids 冻结闸门生效", kept.joinToString(","))
            }
            if (prefs.freezeStats) {
                val identities = kept.mapNotNull { pid ->
                    readPidIdentity(pid)?.let { pid to it }
                }.toMap()
                if (identities.isNotEmpty()) freezePidInvocations[param] = identities
                beginStats(param, identities.values.map { it.uid }, reason, freeze = true)
            }
        },
        after = { param ->
            val identities = freezePidInvocations.remove(param)
            if (!SystemState.isGreezeReady) return@HookSpec
            val argPids = (param.args.getOrNull(0) as? IntArray)?.takeIf { it.isNotEmpty() } ?: return@HookSpec
            val frozenPids = if (param.throwable == null && !param.isSkipped) {
                resolveEffectiveIds(param.result, argPids)
            } else {
                emptyList()
            }
            if (frozenPids.isNotEmpty()) {
                val uidsForMaintenance = if (identities != null) {
                    acceptedFreezeUids(identities, frozenPids, ::readPidIdentity)
                } else {
                    frozenPids.mapNotNull { pid -> uidForPid(pid).takeIf { it >= 10000 } }.distinct()
                }
                if (uidsForMaintenance.isNotEmpty()) {
                    SystemState.clearLastToFrontIfMatches(uidsForMaintenance)
                    OomRetentionController.onUidsFrozen(uidsForMaintenance)
                    MessageAppNetworkWake.onUidsFrozen(uidsForMaintenance)
                }
                PostFreezeCompactor.onPidsFrozen(frozenPids)
            }
            val prefs = PrefReader.systemPrefs
            if (!prefs.freezeStats || identities == null) return@HookSpec
            val reason = param.args.getOrNull(3) as? String ?: return@HookSpec
            val uids = if (param.throwable == null && !param.isSkipped)
                acceptedFreezeUids(identities, frozenPids, ::readPidIdentity) else emptyList()
            if (finishStats(param, uids, reason) && uids.isNotEmpty())
                FreezeStatsRecorder.recordFreezeBatch(uids, reason, onlyIfNotFrozen = true)
        }
    )

    internal fun acceptedFreezeUids(
        identities: Map<Int, PidIdentity>,
        acceptedPids: List<Int>,
        currentIdentity: (Int) -> PidIdentity?,
    ): List<Int> = acceptedPids.mapNotNull { pid ->
        val before = identities[pid] ?: return@mapNotNull null
        if (before.uid >= 10000 && currentIdentity(pid) == before) before.uid else null
    }.distinct()

    internal fun parsePidStartTicks(pid: Int, raw: String): Long? {
        if (raw.substringBefore(' ').toIntOrNull() != pid) return null
        val close = raw.lastIndexOf(')')
        if (close < 0 || close + 2 >= raw.length) return null
        val fields = raw.substring(close + 2).trim().split(' ').filter { it.isNotEmpty() }
        return fields.getOrNull(19)?.toLongOrNull()?.takeIf { it > 0L }
    }

    private fun readPidIdentity(pid: Int): PidIdentity? = runCatching {
        if (pid <= 0) return@runCatching null
        val stat = java.io.File("/proc/$pid/stat")
        val startTicks = parsePidStartTicks(pid, stat.readText()) ?: return@runCatching null
        val uid = uidForPid(pid)
        if (uid < 10000 || parsePidStartTicks(pid, stat.readText()) != startTicks) return@runCatching null
        PidIdentity(uid, startTicks)
    }.getOrNull()

    /**
     * pid → uid。`android.os.Process#getUidForPid` 属于隐藏 API，走反射调用；
     * 取不到时返回 -1，由调用方按「未知身份」放行，避免误伤系统进程。
     */
    private fun uidForPid(pid: Int): Int {
        return try {
            val method = getUidForPidMethod ?: return -1
            (method.invoke(null, pid) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private val getUidForPidMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            Class.forName("android.os.Process")
                .getDeclaredMethod("getUidForPid", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun resolveProcessNameByPid(pid: Int): String? {
        ForegroundState.processNameOf(pid)?.let { return it }
        // 快照未就绪时直接读 procfs，避免为拿进程名去等待 AMS 锁。
        return runCatching {
            java.io.File("/proc/$pid/cmdline").readText().substringBefore('\u0000').takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * S21: PowerManagerService#acquireWakeLockInternal
     * 当应用处于墓碑冻结状态时，拦截其申请 WakeLock，防止被冻结应用锁死 CPU 影响 Deep Sleep。
     */
    fun buildWakeLockHook(): HookSpec = HookSpec(
        id = "S21_WAKELOCK",
        name = "PowerManagerService#acquireWakeLockInternal",
        targetClass = "com.android.server.power.PowerManagerService",
        methodName = "acquireWakeLockInternal",
        paramTypes = listOf(
            android.os.IBinder::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            String::class.java,
            android.os.WorkSource::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            "android.os.IWakeLockCallback",
        ),
        mode = HookMode.BEFORE,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Void.TYPE) return@HookSpec
            val uid = param.args.getOrNull(7) as? Int ?: return@HookSpec
            if (uid > 10000 && SystemState.isUidFrozen(uid)) {
                param.result = null
                if (PrefReader.systemPrefs.isLog) {
                    Logger.debug("阻止已冻结应用申请 WakeLock: UID=$uid")
                }
            }
        }
    )

    /**
     * S24: GreezeManagerService#isAllowBroadcast
     *
     * 官方广播放行入口（澎湃 1.0 起存在）。系统在决定「这条广播能不能送给冻结中的应用」
     * 时会先问它。本模块的 S9/S10 挂在广播队列侧，澎湃 3.0 的推送投递会绕过队列直连，
     * 「消息应用 / 免冻白名单」的推送只在部分投递路径上放行，「禁止后台解冻」对推送
     * 仅部分生效。官方入口复用已有解冻拒绝裁决，保护白名单与系统服务优先；
     * 强冻或唤醒限制不命中模块消息/前台服务放行，其余交回系统判断。
     */
    fun buildS24AllowBroadcastHook(): HookSpec = HookSpec(
        id = "S24",
        name = "GreezeManagerService#isAllowBroadcast",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "isAllowBroadcast",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!, String::class.java,
            Int::class.javaPrimitiveType!!, String::class.java, String::class.java,
        ),
        mode = HookMode.REPLACE,
        replace = { param ->
            if (!SystemState.isGreezeReady) {
                return@HookSpec param.invokeOriginal()
            }
            val prefs = PrefReader.systemPrefs
            // 已知签名：isAllowBroadcast(int callerUid, String callerPkg, int calleeUid, String calleePkg, String action)
            val calleeUid = param.args.getOrNull(2) as? Int ?: -1
            if (!AppUidUtils.isManagedAppUid(calleeUid)) return@HookSpec param.invokeOriginal()
            val calleePkg = (param.args.getOrNull(3) as? String)?.takeIf { it.isNotEmpty() }
                ?: SystemState.getPackageNameForUid(calleeUid)
                ?: return@HookSpec param.invokeOriginal()
            // 官方推送通道（小米推送/Play 推送等）的投递：应用热态时推送侧会把消息转交给在线应用，
            // 若此时仍按「禁止后台解冻」拒绝随后的广播解冻，消息与通知会一起落空。
            // 这里只对「验证过的发送方 + 推送动作」打一个短窗口标记，让闸门放行这一次广播解冻。
            val pushAction = param.args.getOrNull(4) as? String
            val pushCaller = (param.args.getOrNull(1) as? String)?.takeIf { it.isNotEmpty() }
            if (BroadcastGovernancePolicy.isVerifiedPushBroadcast(pushAction, pushCaller)) {
                if (BroadcastGovernancePolicy.isPushNotificationClickAction(pushAction)) {
                    // 用户点击厂商/小米推送代发通知时，推送进程会下发点击回调广播拉起目标应用；
                    // 必须放行并授予短时 handoff 窗口，防止被 24 小时 proxyNotifyCovered 误拦。
                    SystemState.markPushHandoff(calleeUid)
                    SystemState.markPushWakeGrace(calleeUid)
                    if (prefs.isLog) {
                        Logger.info("推送通知点击放行解冻窗口: $pushCaller -> $calleePkg action=${pushAction ?: "-"}")
                    }
                    return@HookSpec true
                }
                if (BroadcastGovernancePolicy.isProxyNotifyPushSender(pushCaller)) {
                    // MiPush / 厂商推送会由推送服务代发通知栏消息，保持冻结即可拿到通知；
                    // 再放行应用侧唤醒会让应用自己又弹一条，出现「两条一样的通知」。
                    // 记为该应用的推送由推送服务代发通知（持久化 24 小时），后续它自身的广播唤醒持续被闸门拦下，
                    // 重启或热重载后也不会漏拦。
                    SystemState.markProxyNotifyCovered(calleeUid, pushAction)
                    if (prefs.isLog) {
                        Logger.info("系统推送代发通知，保持冻结: $pushCaller -> $calleePkg action=${pushAction ?: "-"}")
                    }
                } else {
                    SystemState.markPushHandoff(calleeUid)
                    // 解冻后前端还要建连、拉消息、构建通知；给一个宽限窗口，避免 5 秒重冻把它截断。
                    SystemState.markPushWakeGrace(calleeUid)
                    if (prefs.isLog) {
                        Logger.info("系统推送放行解冻窗口: $pushCaller -> $calleePkg action=${pushAction ?: "-"}")
                    }
                    return@HookSpec true
                }
            }
            when (val verdict = GateDecision.decideBroadcastAllow(
                buildSystemGateContext(calleeUid, calleePkg, includeGreezeLiveForeground = true),
                prefs,
            )) {
                is BroadcastGateVerdict.Intercept -> {
                    recordThawIntercept(calleeUid, calleePkg, "broadcast", verdict.rule, prefs)
                    false
                }
                BroadcastGateVerdict.DelegateToRom -> param.invokeOriginal()
                BroadcastGateVerdict.AllowExempt -> {
                    if (prefs.isLog) {
                        val action = param.args.getOrNull(4) as? String ?: "-"
                        Logger.info("isAllowBroadcast 放行消息应用广播: $calleePkg action=$action")
                    }
                    true
                }
            }
        }
    )

    /**
     * S25: GreezeManagerService#deferBroadcastForMiui
     *
     * 澎湃自己的「延后投递」入口：返回 true 表示这条广播先攒着，等应用解冻再发。
     * 该入口仅有 action，不能识别收件 UID 或用户空间，保留原生投递判断。
     */
    fun buildS25DeferBroadcastHook(): HookSpec = HookSpec(
        id = "S25",
        name = "GreezeManagerService#deferBroadcastForMiui",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "deferBroadcastForMiui",
        paramTypes = listOf(String::class.java),
        mode = HookMode.REPLACE,
        replace = { param ->
            param.invokeOriginal()
        }
    )

    /**
     * S26: GreezeManagerService#thawUidAsync
     *
     * 已知签名为 `(int uid, int caller, String reason) -> void`。
     * 与同步、批量入口共享 UID 裁决；入队请求不记为成功解冻。
     */
    fun buildS26ThawUidAsyncHook(): HookSpec = HookSpec(
        id = "S26",
        name = "GreezeManagerService#thawUidAsync",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "thawUidAsync",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, String::class.java),
        mode = HookMode.BEFORE,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Void.TYPE) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val reason = param.args.getOrNull(2) as? String ?: return@HookSpec
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            noteForegroundOrNotificationThaw(uid, pkg, reason)
            val rule = thawInterceptRule(uid, pkg, reason, prefs) ?: return@HookSpec
            if (param.blockSafely()) recordThawIntercept(uid, pkg, reason, rule, prefs)
        }
    )

    /**
     * S27: GreezeManagerService#thawAll
     *
     * 真正的「全量解冻」入口（开机完成、插电、切换省电模式时会被调用）。
     * 仅识别 `(String reason) -> boolean` 全量入口，其他签名保留原生行为。
     * 拦截后单次放行前台、白名单、当前输入法与无障碍服务等安全豁免。
     */
    fun buildS27ThawAllHook(): HookSpec = HookSpec(
        id = "S27",
        name = "GreezeManagerService#thawAll",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "thawAll",
        paramTypes = listOf(String::class.java),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Boolean::class.javaPrimitiveType) return@HookSpec
            if (!SystemState.isGreezeReady || SystemState.greezeService == null) return@HookSpec
            val prefs = PrefReader.systemPrefs
            val reason = param.args.getOrNull(0) as? String ?: return@HookSpec
            val chargeThaw = prefs.disableCharge && isChargeThawReason(reason)
            val screenOnThaw = prefs.disableScreenOnThaw && isScreenOnThawReason(reason)
            if (!chargeThaw && !screenOnThaw) return@HookSpec
            if (!param.blockSafely()) return@HookSpec
            if (prefs.freezeStats) {
                val rule = if (chargeThaw) InterceptRule.NO_CHARGE_THAW else InterceptRule.NO_SCREEN_ON_THAW
                FreezeStatsRecorder.recordSystemIntercept(rule, reason)
            }
            val label = if (chargeThaw) "禁止插电解冻" else "禁止亮屏解冻"
            if (prefs.isLog) Logger.warn("--系统[解冻uid]:$label(thawAll),拒绝[$reason]全量解冻")
            thawProtectedUidsAsync(reason, prefs)
        },
        after = { param ->
            if (!param.isSkipped && param.throwable == null && param.result == true) {
                OomRetentionController.onAllThawed()
                PostFreezeCompactor.onAllThawed()
                FrozenAlarmDeferral.onAllThawed()
                FrozenJobAndSyncDeferral.onAllThawed()
                FrozenSensorController.onAllThawed()
            }
        }
    )

    private fun thawProtectedUidsAsync(reason: String, prefs: PrefsSnapshot) {
        val greeze = SystemState.greezeService ?: return
        Logger.postIoTask {
            val frozenUids = SystemState.getFrozenUidsArray()
            for (uid in frozenUids) {
                val pkg = SystemState.getPackageNameForUid(uid)
                if (thawInterceptRule(uid, pkg, reason, prefs) == null) {
                    try { XReflect.callMethod(greeze, "thawUid", uid, 1000, reason) } catch (_: Throwable) {}
                }
            }
        }
    }

    /**
     * S22: ProcessManager#kill(ProcessConfig)
     * 当 system_server 尝试通过 ProcessManager 杀应用时，若该应用正处于墓碑冻结状态或受保护，拦截杀戮调用。
     */
    fun buildSystemProcessManagerKillHook(): HookSpec = HookSpec(
        id = "S22_KILL",
        name = "ProcessManager#kill",
        targetClass = "miui.process.ProcessManager",
        methodName = "kill",
        paramTypes = emptyList(),
        paramResolver = { _, clazz ->
            val killMethods = clazz.declaredMethods.filter { it.name == "kill" }
            val configMethod = killMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0].name == "miui.process.ProcessConfig"
            }
            (configMethod ?: killMethods.firstOrNull())?.parameterTypes?.toList()
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val config = param.args.getOrNull(0) ?: return@HookSpec
            val uid = try {
                XReflect.getIntField(config, "mUid")
            } catch (_: Throwable) {
                try {
                    XReflect.callMethod(config, "getUid") as? Int
                } catch (_: Throwable) { null }
            } ?: -1
            if (uid > 10000 && (SystemState.isUidFrozen(uid) || PrefReader.systemPrefs.disableKill)) {
                if (PrefReader.systemPrefs.freezeStats) {
                    FreezeStatsRecorder.recordKillBlocked(uid, "ProcessManager#kill")
                }
                if (param.blockSafely() && PrefReader.systemPrefs.isLog) {
                    Logger.warn("阻止系统杀戮处于墓碑状态的应用: UID=$uid")
                }
            }
        }
    )

    /**
     * S28（OS2-OS4）：AurogonImmobulusMode#isUidValid(int)
     * 绕过 OS2 机型白名单 `ENABLE_DOUBLE_APP` 与 OS3/OS4 云控总开关 `mDoubleAppCtrlCloud`，
     * 并遵循模块 `freezeDualApp` 开关控制双开（userId == 999）准入。
     */
    fun buildS28DoubleAppUidValidHook(): HookSpec = HookSpec(
        id = "S28",
        name = "AurogonImmobulusMode#isUidValid",
        targetClass = CLASS_AUROGON_MODE,
        methodName = "isUidValid",
        paramTypes = listOf(Int::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        deoptimizeCallers = listOf(
            DeoptimizeTarget(CLASS_AUROGON_MODE, "updateTargetList"),
            DeoptimizeTarget(CLASS_AUROGON_FILTER_MANAGER, "filter"),
            DeoptimizeTarget(CLASS_GREEZE_SERVICE, "initAurogonAppInfo"),
            DeoptimizeTarget(CLASS_GREEZE_SERVICE, "notifyProcessStarted"),
        ),
        before = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            if (!io.github.univers629.millet.core.AppUidUtils.isDualAppUid(uid)) return@HookSpec
            param.result = PrefReader.systemPrefs.freezeDualApp
        }
    )

    /**
     * S29（OS2-OS4）：GreezeManagerService#checkStateForScrOff(int)
     * 官方至今在此方法保留 `uid <= 19999`，导致双开应用走息屏检查路径被拒。
     */
    fun buildS29ScrOffStateHook(): HookSpec = HookSpec(
        id = "S29",
        name = "GreezeManagerService#checkStateForScrOff",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "checkStateForScrOff",
        paramTypes = listOf(Int::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            if (!io.github.univers629.millet.core.AppUidUtils.isDualAppUid(uid)) return@HookSpec
            if (!PrefReader.systemPrefs.freezeDualApp) {
                param.result = false
                return@HookSpec
            }
            val self = param.thisObject ?: return@HookSpec
            val scrOff = SystemState.isGreezeScreenOff(self) ?: return@HookSpec
            param.result = scrOff
        }
    )

    /**
     * S30（MIUI 14 / OS1 / OS2）：GreezeManagerService#notifyExcuteServices(int)
     * 1. Launch Mode 3 秒窗口内对已冻结受管 UID 的后台服务调度按 `"execute_service"` 源头拦截
     *    （先判 `isRunningLaunchMode()` 避免在 AMS 锁内高频触碰 `mFrozenPids`）；
     * 2. 补齐 OS1/OS2 单参重载直接拒掉 `uid > 19999` 的双开服务解冻缺口。
     * OS3/OS4 改为 3 参且已自带 `userId == 999` 放行，通过 gate 自动跳过并交由 S67 处理。
     */
    fun buildS30NotifyExecuteServicesHook(classLoader: ClassLoader): HookSpec = HookSpec(
        id = "S30",
        name = "GreezeManagerService#notifyExcuteServices",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "notifyExcuteServices",
        paramTypes = listOf(Int::class.javaPrimitiveType!!),
        gate = {
            val clazz = io.github.univers629.millet.core.XReflect.findClassIfExists(CLASS_GREEZE_SERVICE, classLoader)
            clazz?.declaredMethods?.any {
                it.name == "notifyExcuteServices" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } == true
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            if (SystemState.isGreezeReady &&
                AppUidUtils.isManagedAppUid(uid, prefs.freezeDualApp) &&
                SystemState.isRunningLaunchMode() &&
                !SystemState.isForegroundBinderBound(uid) &&
                SystemState.isUidFrozen(uid)
            ) {
                val pkg = SystemState.getPackageNameForUid(uid)
                val rule = thawInterceptRule(uid, pkg, "execute_service", prefs)
                if (rule != null && param.blockSafely()) {
                    recordThawIntercept(uid, pkg, "execute_service", rule, prefs)
                    return@HookSpec
                }
            }
            if (!AppUidUtils.isDualAppUid(uid)) return@HookSpec
            if (!prefs.freezeDualApp) return@HookSpec
            val self = param.thisObject ?: return@HookSpec
            SystemState.handleNotifyExecuteServiceForDualUid(self, uid)
            param.blockSafely()
        }
    )

    /**
     * S31（OS1 / MIUI 14）：AurogonImmobulusMode#updateTargetList(int)
     * 仅在目标类没有 `isUidValid` 时安装；启用双开冻结后，将双开 UID 加入
     * Aurogon `mImmobulusTargetList`，并跳过原方法。
     */
    fun buildS31AurogonUpdateTargetListHook(classLoader: ClassLoader): HookSpec = HookSpec(
        id = "S31",
        name = "AurogonImmobulusMode#updateTargetList",
        targetClass = CLASS_AUROGON_MODE,
        methodName = "updateTargetList",
        paramTypes = listOf(Int::class.javaPrimitiveType!!),
        gate = {
            !io.github.univers629.millet.core.RomCapabilities.hasMethod(
                CLASS_AUROGON_MODE,
                "isUidValid",
                classLoader
            )
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            if (!io.github.univers629.millet.core.AppUidUtils.isDualAppUid(uid)) return@HookSpec
            if (!PrefReader.systemPrefs.freezeDualApp) return@HookSpec
            val self = param.thisObject ?: return@HookSpec
            SystemState.addDualAppToAurogonTargetList(self, uid)
            param.result = null
        }
    )

    /**
     * S33（OS4 / Android 17，PowerKeeper 4.2+）：PolicyMaker#isAllowFreeze(int): int
     * 新版 PowerKeeper 已移除 FrozenAppController（P23 因此 unsupported），冻结资格判定下沉到
     * system_server 的 `com.miui.server.greeze.power.PolicyMaker`，返回 FREEZE_ABLE 才允许冻结。
     * AFTER 阶段把白名单 / 默认输入法 / 无障碍等受保护应用的结果改为 CANNOT_FREEZE。
     * 旧系统不存在该类时由安装器标记为 unsupported，不影响原有路径。
     */
    @Volatile
    private var policyCannotFreeze: Int? = null

    @Volatile
    private var policyFreezeAble: Int? = null

    private fun resolvePolicyConst(clazz: Class<*>, name: String): Int? {
        val field = XReflect.findFieldOrNull(clazz, name) ?: return null
        return try {
            field.getInt(null)
        } catch (_: Throwable) {
            null
        }
    }

    fun buildS33PolicyMakerAllowFreezeHook(): HookSpec = HookSpec(
        id = "S33_POLICY_ALLOW_FREEZE",
        name = "PolicyMaker#isAllowFreeze",
        targetClass = CLASS_POLICY_MAKER,
        methodName = "isAllowFreeze",
        paramTypes = listOf(Int::class.javaPrimitiveType!!),
        mode = HookMode.AFTER,
        after = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            if (param.throwable != null) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            if (!AppUidUtils.isManagedAppUid(uid)) return@HookSpec
            val declaring = (param.method as? java.lang.reflect.Method)?.declaringClass ?: return@HookSpec
            val freezeAble = policyFreezeAble
                ?: resolvePolicyConst(declaring, "FREEZE_ABLE")?.also { policyFreezeAble = it }
                ?: return@HookSpec
            val resultCode = param.result as? Int
            if (resultCode != freezeAble) {
                val rawReason = try {
                    (XReflect.findFieldOrNull(declaring, "mLastReason")?.get(param.thisObject) as? String)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                } catch (_: Throwable) {
                    null
                }
                if (rawReason != null) {
                    FreezeRejectionTracker.record(uid, rawReason, "PolicyMaker")
                }
                return@HookSpec
            }
            val cannotFreeze = policyCannotFreeze
                ?: resolvePolicyConst(declaring, "CANNOT_FREEZE")?.also { policyCannotFreeze = it }
                ?: return@HookSpec
            // 只读缓存；未命中时 UidPackageCache 会后台解析，下次判定即生效（不在平台锁内查 PMS）
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            val gateReason = GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = false)
            if (!gateReason.blocksFreeze) return@HookSpec
            param.result = cannotFreeze
            FreezeRejectionTracker.record(uid, gateReason.key, "ModuleGate")
            if (gateReason.recordsProtectStat && prefs.freezeStats) {
                FreezeStatsRecorder.recordProtect(uid, "isAllowFreeze", pkg)
            }
            if (prefs.isLog) {
                Logger.warn("系统侧阻止冻结受保护应用 $pkg (UID=$uid, ${gateReason.label})")
            }
        }
    )

    /**
     * S32（OS3 / OS4）：ListAppsManager#dealCloudWhiteList(String)
     * 拦截系统侧官方云墓碑白名单注入；开启 `blockCloudFrozenWhitelist` 时跳过原方法，
     * 同时记录最近一次原始串以便用户在 UI 放行后免重启热恢复。
     */
    fun buildS32CloudFrozenWhiteListHook(): HookSpec = HookSpec(
        id = "S32_CLOUD_FROZEN_WL",
        name = "ListAppsManager#dealCloudWhiteList",
        targetClass = CLASS_LIST_APPS_MANAGER,
        methodName = "dealCloudWhiteList",
        paramTypes = listOf(String::class.java),
        mode = HookMode.BEFORE,
        before = { param ->
            val declaringClass = (param.method as? java.lang.reflect.Method)?.declaringClass
            val rawValues = param.args.getOrNull(0) as? String
            SystemState.recordCloudFrozenWhiteListRaw(declaringClass, rawValues)
            val prefs = PrefReader.systemPrefs
            if (!prefs.blockCloudFrozenWhitelist) return@HookSpec
            param.result = null
            if (prefs.isLog) {
                Logger.warn("系统侧拦截官方云墓碑白名单下发")
            }
        }
    )

    /** `AurogonFilterManager.MSG_FILTER_NO_RESTRICT_CASE`（无限制/白名单原因位）。 */
    internal const val MSG_FILTER_NO_RESTRICT_CASE = 64

    /** `AurogonFilterManager` 桌面小部件保护位：亮屏时命中则 `mContinueReason = 8192` 并跳过冻结。 */
    internal const val MSG_FILTER_WIDGET_CASE = 8192

    /** `PolicyMaker#checkFilterWhitelist` 传入 `AurogonFilterManager#filter` 的不可冻结组合掩码。 */
    internal const val POLICY_CANNOT_FREEZE = 537029184

    /**
     * S43（澎湃 OS3 / OS4）：ListAppsManager#&lt;init&gt;(Context, PowerStrategyMode)
     *
     * 构造完成后记录类句柄，并将主用户免冻白名单（仅 `whiteAppSet`，不含 `messageAppSet`）
     * 差分同步进 `USE_DATA_WHITE_LIST`，必要时同步屏蔽官方云墓碑白名单。
     */
    fun buildS43ListAppsManagerInitHook(): HookSpec = HookSpec(
        id = "S43_LIST_APPS_INIT",
        name = "ListAppsManager#<init>",
        targetClass = CLASS_LIST_APPS_MANAGER,
        methodName = null,
        paramResolver = { _, clazz ->
            val ctors = clazz.declaredConstructors
            (ctors.firstOrNull { it.parameterCount == 2 } ?: ctors.minByOrNull { it.parameterCount })
                ?.parameterTypes?.toList()
        },
        mode = HookMode.AFTER,
        after = { param ->
            val host = param.thisObject?.javaClass ?: return@HookSpec
            SystemState.recordCloudFrozenWhiteListRaw(host, null)
            val delta = SystemState.syncUserWhiteListToListAppsManager(clazz = host)
            if (delta != null && (delta.first > 0 || delta.second > 0)) {
                Logger.alwaysInfo("OS4 ListAppsManager 初始化：同步免冻白名单 +${delta.first}/-${delta.second}")
            }
            if (PrefReader.systemPrefs.blockCloudFrozenWhitelist) {
                try {
                    SystemState.syncCloudFrozenWhiteListToListAppsManager(block = true, classLoader = host.classLoader)
                } catch (_: Throwable) {}
            }
        }
    )

    /**
     * 计算 `ListAppsManager#isInWhiteList(pkg)` 的最终返回值：
     * - 用户免冻白名单（主用户）优先放行返回 `true`；
     * - 官方原本返回 `true`（命中 ROM `USE_DATA_WHITE_LIST` / `BRIGHT_WHITE_LIST`）时，
     *   若目标命中用户显式配置的 `forceFreezeSet` 且不处于模块白名单或系统硬保护，改写为 `false`。
     */
    internal fun resolveWhiteListQueryOverride(
        originalResult: Boolean,
        isPrimaryWhite: Boolean,
        isPrimaryForceFreeze: Boolean,
        isProtected: Boolean,
    ): Boolean = when {
        isPrimaryWhite -> true
        originalResult && isPrimaryForceFreeze && !isProtected -> false
        else -> originalResult
    }

    /**
     * S44（澎湃 OS3 / OS4）：ListAppsManager#isInWhiteList(String)
     *
     * 查询层同时落实主用户免冻白名单补充（`whiteAppSet` → `true`）与强制冻结覆写
     * （`forceFreezeSet` 且非硬保护 → 覆写官方本地/亮屏白名单为 `false`），
     * 使 `preCheckSystemApp` 与 `checkFilterWhitelist` 的 `WHITE_APP` 裁决与模块策略一致。
     */
    fun buildS44WhiteListQueryHook(): HookSpec = HookSpec(
        id = "S44_WHITE_LIST_QUERY",
        name = "ListAppsManager#isInWhiteList",
        targetClass = CLASS_LIST_APPS_MANAGER,
        methodName = "isInWhiteList",
        paramTypes = listOf(String::class.java),
        mode = HookMode.AFTER,
        deoptimizeCallers = listOf(
            DeoptimizeTarget(CLASS_POLICY_MAKER, "isAllowFreeze"),
            DeoptimizeTarget(CLASS_POLICY_MAKER, "checkCannotFreezePolicy"),
            DeoptimizeTarget(CLASS_POLICY_MAKER, "preCheckSystemApp"),
            DeoptimizeTarget(CLASS_POLICY_MAKER, "checkFilterWhitelist"),
        ),
        after = { param ->
            val pkg = param.args.getOrNull(0) as? String ?: return@HookSpec
            val originalResult = param.result == true
            val isPrimaryWhite = SystemState.isPrimaryUserWhitePackage(pkg)
            val isPrimaryForceFreeze = !isPrimaryWhite && SystemState.isPrimaryUserForceFreezePackage(pkg)
            val isProtected = isPrimaryForceFreeze && (
                pkg in BuiltinProtect.FREEZE_EXEMPT_PACKAGES ||
                    ActiveImeTracker.isProtectedSystemServiceApp(
                        SystemState.systemContext,
                        pkg,
                        PrefReader.systemPrefs,
                    )
                )
            val resolved = resolveWhiteListQueryOverride(
                originalResult = originalResult,
                isPrimaryWhite = isPrimaryWhite,
                isPrimaryForceFreeze = isPrimaryForceFreeze,
                isProtected = isProtected,
            )
            if (resolved != originalResult) {
                param.result = resolved
            }
        }
    )

    /**
     * S66（MIUI 14 – OS4）：GreezeManagerService#reportNet(int uid, long now)
     *
     * Launch Mode 3 秒窗口内收到网络数据包时，系统不走 `thawUid(..., "packet")` 而是改投
     * `addLaunchModeQiutList(uid)`，随后由 `QuitLaunchModeAction` 以 `"launch_mode"` 原因解冻，
     * 从而绕过 `ignoreNetworkWakeSet` / `blockThawSet`。
     * 此处仅在「系统调用方且处于 Launch Mode 窗口且目标已冻结」时按 `"packet"` 复用既有
     * `GateDecision.decideThaw` 源头拦截，不影响 `messageAppSet`、非 LM 路径以及 `bf`/`signal` 关键系统通道。
     */
    fun buildS66LmReportNetHook(): HookSpec = HookSpec(
        id = "S66_LM_REPORT_NET",
        name = "GreezeManagerService#reportNet",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "reportNet",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val callingUid = android.os.Binder.getCallingUid()
            if (callingUid != android.os.Process.SYSTEM_UID && callingUid != android.os.Process.ROOT_UID) {
                return@HookSpec
            }
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            if (!AppUidUtils.isManagedAppUid(uid, prefs.freezeDualApp)) return@HookSpec
            if (!SystemState.isRunningLaunchMode() || !SystemState.isUidFrozen(uid)) return@HookSpec
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val rule = thawInterceptRule(uid, pkg, "packet", prefs) ?: return@HookSpec
            if (param.blockSafely()) {
                recordThawIntercept(uid, pkg, "packet", rule, prefs)
            }
        }
    )

    /**
     * S67（OS3 / OS4）：GreezeManagerService#notifyExcuteServices(int uid, boolean fg, String why)
     *
     * OS3/OS4 上 Launch Mode 期间的后台服务调度（`!fg`）会改投 `addLaunchModeQiutList(uid)`，
     * 借 `"launch_mode"` 绕过 `blockThawSet`。通过 3 参门控与 S30（1 参）互斥，仅在
     * `!fg && isRunningLaunchMode && isUidFrozen` 时按 `"execute_service"` 源头拦截
     * （先判 `isRunningLaunchMode()` 避免在 AMS 锁内高频触碰 `mFrozenPids`）。
     */
    fun buildS67LmExecuteServiceHook(classLoader: ClassLoader): HookSpec = HookSpec(
        id = "S67_LM_EXECUTE_SERVICE",
        name = "GreezeManagerService#notifyExcuteServices(3)",
        targetClass = CLASS_GREEZE_SERVICE,
        methodName = "notifyExcuteServices",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            String::class.java,
        ),
        gate = {
            val clazz = XReflect.findClassIfExists(CLASS_GREEZE_SERVICE, classLoader)
            clazz?.declaredMethods?.any {
                it.name == "notifyExcuteServices" &&
                    it.parameterCount == 3 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[2] == String::class.java
            } == true
        },
        deoptimizeCallers = listOf(
            DeoptimizeTarget("$CLASS_GREEZE_SERVICE\$LocalService", "notifyExcuteServices"),
            DeoptimizeTarget("com.android.server.am.ActivityManagerServiceImpl", "notifyExcuteServices"),
        ),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val fg = param.args.getOrNull(1) as? Boolean ?: return@HookSpec
            if (fg) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            if (!AppUidUtils.isManagedAppUid(uid, prefs.freezeDualApp)) return@HookSpec
            if (!SystemState.isRunningLaunchMode() || !SystemState.isUidFrozen(uid)) return@HookSpec
            val pkg = SystemState.getPackageNameForUid(uid) ?: return@HookSpec
            val rule = thawInterceptRule(uid, pkg, "execute_service", prefs) ?: return@HookSpec
            if (param.blockSafely()) {
                recordThawIntercept(uid, pkg, "execute_service", rule, prefs)
            }
        }
    )

    /**
     * S68（MIUI 14 – OS4）：AurogonImmobulusMode#addLaunchModeQiutList / addLaunchModeQuitList(AurogonAppInfo)
     *
     * 仅拦截 `AurogonAppInfo` 重载（由 `freezeActionForLaunchMode` 调用，不经过 `dealSignalEvent` /
     * `reportBinderTrans` / `reportNet` / `notifyExcuteServices`）：对国际版 `isAutoStartRestrict`
     * 等路径试图把显式配置了 `forceFreezeSet` / `blockThawSet` 的有图标第三方应用加入退出解冻列表
     * 的情况，在入队源头阻止，保留系统应用、无图标组件、前台服务与白名单的原生节奏。
     * 动态适配 OS1 部分版本将 `Qiut` 修正为 `Quit` 的拼写差异。
     */
    fun buildS68LmQuitListGuardHook(classLoader: ClassLoader): HookSpec {
        val resolvedMethodName = if (RomCapabilities.hasMethod(CLASS_AUROGON_MODE, "addLaunchModeQuitList", classLoader)) {
            "addLaunchModeQuitList"
        } else {
            "addLaunchModeQiutList"
        }
        return HookSpec(
            id = "S68_LM_QUIT_LIST_GUARD",
            name = "AurogonImmobulusMode#$resolvedMethodName",
            targetClass = CLASS_AUROGON_MODE,
            methodName = resolvedMethodName,
            paramTypes = listOf(CLASS_AUROGON_APP_INFO),
            deoptimizeCallers = listOf(
                DeoptimizeTarget(CLASS_AUROGON_MODE, "freezeActionForLaunchMode"),
                DeoptimizeTarget(CLASS_AUROGON_MODE, "triggerLaunchModeAction"),
            ),
            mode = HookMode.BEFORE,
            before = { param ->
                if (!SystemState.isGreezeReady) return@HookSpec
                val appInfo = param.args.getOrNull(0) ?: return@HookSpec
                val uid = XReflect.getIntFieldOr(appInfo, "mUid", default = -1)
                val prefs = PrefReader.systemPrefs
                if (!AppUidUtils.isManagedAppUid(uid, prefs.freezeDualApp)) return@HookSpec
                val pkg = runCatching { XReflect.getObjectField(appInfo, "mPackageName") as? String }.getOrNull()
                    ?: SystemState.getPackageNameForUid(uid)
                    ?: return@HookSpec
                val isSystemApp = runCatching {
                    XReflect.findFieldOrNull(appInfo.javaClass, "isSystemApp")?.getBoolean(appInfo) ?: false
                }.getOrDefault(false)
                val hasIcon = runCatching {
                    XReflect.findFieldOrNull(appInfo.javaClass, "hasIcon")?.getBoolean(appInfo) ?: false
                }.getOrDefault(false)
                val ctx = buildSystemGateContext(uid, pkg, includeGreezeLiveForeground = true)
                if (!GateDecision.shouldSkipLaunchModeQuitListForApp(ctx, isSystemApp, hasIcon, prefs)) {
                    return@HookSpec
                }
                if (!param.blockSafely()) return@HookSpec
                if (prefs.isLog) {
                    val merged = LogThrottle.acquire("lm-quit-guard|$uid")
                    if (merged >= 0) {
                        Logger.info("Launch Mode 跳过加入退出解冻队列: $pkg (UID=$uid)${LogThrottle.suffix(merged)}")
                    }
                }
            }
        )
    }

    /**
     * 校验 `AurogonFilterManager#filter(uid, pkg, policy)` 是否应由模块免冻白名单收紧拦截。
     *
     * 仅在 `policy` 包含 `MSG_FILTER_NO_RESTRICT_CASE(64)` 且目标按 UID 命中 `whiteAppSet`
     * 时拦截（不干扰仅查可见性 32、动态岛/下载 33554436 等不含 64 位的调用，也不把消息应用免冻）。
     */
    internal fun shouldInterceptAurogonFilter(
        uid: Int,
        pkg: String,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean = shouldInterceptAurogonFilter(uid, listOf(pkg), policy, prefs)

    internal fun shouldInterceptAurogonFilter(
        uid: Int,
        packages: Collection<String>,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean {
        if ((policy and MSG_FILTER_NO_RESTRICT_CASE) == 0) return false
        if (!AppUidUtils.isManagedAppUid(uid)) return false
        return AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, packages, uid)
    }

    /**
     * 校验 `AurogonFilterManager#filter(uid, pkg, policy)` 调用前是否应剥离 `MSG_FILTER_NO_RESTRICT_CASE(64)`：
     * 当目标按 UID 命中用户显式配置的 `forceFreezeSet` 且不处于硬保护（白名单/内置保护）时剥离 64 位，
     * 仅跳过 `NO_RESTRICT_APP` 豁免检查，其余前台/音视频/定位/输入法/动态岛等安全位保持原样生效。
     */
    internal fun shouldClearNoRestrictBitInAurogonFilter(
        uid: Int,
        pkg: String,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean = shouldClearNoRestrictBitInAurogonFilter(uid, listOf(pkg), policy, prefs)

    internal fun shouldClearNoRestrictBitInAurogonFilter(
        uid: Int,
        packages: Collection<String>,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean {
        if ((policy and MSG_FILTER_NO_RESTRICT_CASE) == 0) return false
        if (!AppUidUtils.isManagedAppUid(uid)) return false
        if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, packages, uid)) return false
        if (packages.any { it in io.github.univers629.millet.core.BuiltinProtect.FREEZE_EXEMPT_PACKAGES }) return false
        return AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, packages, uid)
    }

    /**
     * 校验 `AurogonFilterManager#filter` 调用前是否应剥离桌面小部件保护位 `MSG_FILTER_WIDGET_CASE(8192)`：
     * 官方只在亮屏且目标有运行中的桌面小部件时跳过冻结（`mContinueReason = 8192`）。
     * 对用户显式配置了强制冻结、且不处于硬保护的目标剥离这一位，让「强冻」在亮屏下也能落实；
     * 白名单/内置保护、前台可见、音频/下载/定位等安全位保持原样。
     */
    internal fun shouldClearWidgetBitInAurogonFilter(
        uid: Int,
        pkg: String,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean = shouldClearWidgetBitInAurogonFilter(uid, listOf(pkg), policy, prefs)

    internal fun shouldClearWidgetBitInAurogonFilter(
        uid: Int,
        packages: Collection<String>,
        policy: Int,
        prefs: io.github.univers629.millet.core.PrefsSnapshot
    ): Boolean {
        if ((policy and MSG_FILTER_WIDGET_CASE) == 0) return false
        if (!AppUidUtils.isManagedAppUid(uid)) return false
        if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, packages, uid)) return false
        if (packages.any { it in io.github.univers629.millet.core.BuiltinProtect.FREEZE_EXEMPT_PACKAGES }) return false
        return AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, packages, uid)
    }

    /**
     * S45（澎湃 OS3 / OS4）：AurogonFilterManager#filter(int, String, int): boolean
     *
     * - before：对按 UID 命中 `forceFreezeSet`（且非白名单/内置保护/输入法/无障碍）的目标，
     *   从 `policy` 中剥离 `MSG_FILTER_NO_RESTRICT_CASE(64)`，使其不再因系统 `MILLET_NO_RESTRICT_APP`
     *   而恒返 `NO_RESTRICT_APP`，同时完整保留其余运行态安全过滤位；
     * - after：当宿主请求包含 `MSG_FILTER_NO_RESTRICT_CASE(64)` 并放行（返回 true）时，
     *   若目标按 UID 命中用户免冻白名单（`whiteAppSet`，主用户与双开隔离），改写为 false 并写入
     *   `mContinueReason = 64`。仅对冻结主路径（`policy == 537029184`）计入冻结保护统计，
     *   避免把闲置降级或高负载限频误记为冻结拦截，也不会与 S33 重复记账。
     */
    fun buildS45AurogonFilterHook(): HookSpec = HookSpec(
        id = "S45_AUROGON_FILTER",
        name = "AurogonFilterManager#filter",
        targetClass = CLASS_AUROGON_FILTER_MANAGER,
        methodName = "filter",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(1) as? String ?: return@HookSpec
            val policy = param.args.getOrNull(2) as? Int ?: return@HookSpec
            val prefs = PrefReader.systemPrefs
            val packages = SystemState.resolvePackagesForUid(uid, pkg)
            var effective = policy
            if (shouldClearNoRestrictBitInAurogonFilter(uid, packages, policy, prefs) &&
                !GateDecision.isFreezeOrKillExempt(buildSystemGateContext(uid, pkg), prefs)
            ) {
                effective = effective and MSG_FILTER_NO_RESTRICT_CASE.inv()
                if (prefs.isLog && policy == POLICY_CANNOT_FREEZE) {
                    Logger.info("过滤层对强制冻结目标跳过 NO_RESTRICT_APP 豁免: $pkg (UID=$uid)")
                }
            }
            if (shouldClearWidgetBitInAurogonFilter(uid, packages, effective, prefs)) {
                effective = effective and MSG_FILTER_WIDGET_CASE.inv()
                if (prefs.isLog) {
                    Logger.info("过滤层对强制冻结目标跳过 WIDGET_APP 豁免: $pkg (UID=$uid)")
                }
            }
            if (effective != policy) param.args[2] = effective
        },
        after = { param ->
            if (!SystemState.isGreezeReady) return@HookSpec
            if (param.throwable != null) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(1) as? String ?: return@HookSpec
            val policy = param.args.getOrNull(2) as? Int ?: return@HookSpec
            if (param.result != true) {
                val isCannotFreezePolicy = policy == POLICY_CANNOT_FREEZE ||
                    policy == (POLICY_CANNOT_FREEZE and MSG_FILTER_NO_RESTRICT_CASE.inv())
                if (isCannotFreezePolicy && AppUidUtils.isManagedAppUid(uid)) {
                    val mask = try {
                        XReflect.getIntFieldOr(param.thisObject, "mContinueReason")
                    } catch (_: Throwable) {
                        0
                    }
                    val reasonName = io.github.univers629.millet.core.AppFreezeDiagnosisCodec.filterMaskToReasonName(mask)
                    if (reasonName.isNotEmpty()) {
                        FreezeRejectionTracker.record(uid, reasonName, "AurogonFilter")
                    }
                }
                return@HookSpec
            }
            val prefs = PrefReader.systemPrefs
            val packages = SystemState.resolvePackagesForUid(uid, pkg)
            if (!shouldInterceptAurogonFilter(uid, packages, policy, prefs)) return@HookSpec
            param.result = false
            try { XReflect.setObjectField(param.thisObject, "mContinueReason", MSG_FILTER_NO_RESTRICT_CASE) } catch (_: Throwable) {}
            if (policy == POLICY_CANNOT_FREEZE) {
                FreezeRejectionTracker.record(uid, "whiteapp", "ModuleGate")
                if (prefs.freezeStats) {
                    FreezeStatsRecorder.recordProtect(uid, "filter", pkg)
                }
                if (prefs.isLog) {
                    Logger.warn("过滤层拦截冻结 $pkg (UID=$uid, 免冻白名单)")
                }
            }
        }
    )

}
