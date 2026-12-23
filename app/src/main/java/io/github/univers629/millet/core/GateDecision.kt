package io.github.univers629.millet.core

/**
 * 冻结闸门的三层结构化裁决原因。
 *
 * 优先级由高到低：
 * 1. 硬安全层：用户免冻白名单、内置核心保护（指纹支付/音效）、当前默认输入法、无障碍服务及服务角色未就绪保守保护；
 * 2. 软豁免层：未配置强制冻结时的「活跃前台服务不冻结」（消息应用仍正常冻结，仅在收到推送/广播时短暂解冻）；
 * 3. 默认放行层：允许官方链路执行墓碑冻结。
 */
enum class GateReason(
    val key: String,
    val label: String,
    val blocksFreeze: Boolean,
    val recordsProtectStat: Boolean,
) {
    WHITE_LIST("white_list", "免冻白名单", blocksFreeze = true, recordsProtectStat = true),
    BUILTIN_PROTECT("builtin_protect", "内置核心保护", blocksFreeze = true, recordsProtectStat = true),
    DEFAULT_IME("default_ime", "当前默认输入法", blocksFreeze = true, recordsProtectStat = false),
    ACCESSIBILITY_SERVICE("accessibility", "已启用无障碍服务", blocksFreeze = true, recordsProtectStat = false),
    UNKNOWN_SERVICE_ROLES("unknown_service_roles", "服务角色未就绪保守保护", blocksFreeze = true, recordsProtectStat = false),
    AUTOFILL_CREDENTIAL_SESSION("autofill_credential_session", "自动填充/通行密钥会话", blocksFreeze = true, recordsProtectStat = false),
    ACTIVE_LOW_LATENCY_CODEC("low_latency_codec", "低延迟硬件视频解码保护", blocksFreeze = true, recordsProtectStat = true),
    FOREGROUND_SERVICE("foreground_service", "活跃前台服务保护", blocksFreeze = true, recordsProtectStat = true),
    ACTIVE_NETWORK_TRANSFER("active_network_transfer", "下载传输防误冻", blocksFreeze = true, recordsProtectStat = true),
    SYSTEM_PUSH_SERVICE("system_push_service", "系统推送服务免冻", blocksFreeze = true, recordsProtectStat = false),
    PUSH_WAKE_GRACE("push_wake_grace", "推送唤醒运行宽限", blocksFreeze = true, recordsProtectStat = false),
    ALLOW_FREEZE("allow_freeze", "允许冻结", blocksFreeze = false, recordsProtectStat = false);

    /**
     * 面向 UI 的本地化标签（[Tx] 编码，资源名 `diag_gate_reason_<key>`）。
     * [label] 仍保留中文，仅用于日志与兼容旧版记录的匹配。
     */
    val labelTx: String
        get() = Tx.of("diag_gate_reason_$key")
}

/**
 * 解冻闸门放行的细分原因。
 */
enum class ThawAllowReason {
    UNMANAGED_OR_UNREADY,
    NOT_FROZEN,
    USER_OPEN,
    CURRENTLY_FOREGROUND,
    WHITE_LIST,
    PROTECTED_SYSTEM_SERVICE,
    SCREEN_ON_EXEMPT,
    ALLOWED_BY_POLICY,
}

/**
 * 解冻闸门裁决结果。
 */
sealed interface ThawGateVerdict {
    data class Allow(val reason: ThawAllowReason) : ThawGateVerdict
    data class Intercept(val rule: InterceptRule) : ThawGateVerdict
}

/**
 * 广播投递闸门（`GreezeManagerService#isAllowBroadcast`）裁决结果。
 */
sealed interface BroadcastGateVerdict {
    data class Intercept(val rule: InterceptRule) : BroadcastGateVerdict
    data object AllowExempt : BroadcastGateVerdict
    data object DelegateToRom : BroadcastGateVerdict
}

/**
 * 单次冻结/解冻/广播判定的纯上下文快照与惰性探针。
 *
 * 所有可能触发反射或系统缓存读取的信号均以惰性函数传入并做单次求值缓存：
 * 例如 `hasForegroundService` 仅在开启 `checkFgs`、命中 `notFreezeWhenHasFgsSet` 且不在 `forceFreezeSet` 时才调用，
 * 避免在 `S8` / `S33` / `P23` 等无 FGS 诉求或已被白名单短路的入口上做多余反射。
 */
internal class AppGateContext(
    val uid: Int,
    val packageName: String?,
    val packageNames: List<String> = if (packageName.isNullOrEmpty()) emptyList() else listOf(packageName),
    val isGreezeReady: Boolean = true,
    private val isUidFrozen: () -> Boolean = { false },
    private val isCurrentlyForeground: () -> Boolean = { false },
    private val serviceRoleProvider: () -> ServiceRoleProtection = { ServiceRoleProtection.NONE },
    private val hasForegroundService: () -> Boolean = { false },
    private val isActiveLiveWallpaper: () -> Boolean = { false },
    private val isActiveAutofillService: () -> Boolean = { false },
    private val isInActiveAutofillOrCredentialSession: () -> Boolean = { false },
    private val isActiveNetworkTransfer: () -> Boolean = { false },
    private val hasActiveLowLatencyCodec: () -> Boolean = { false },
    private val isForegroundBinderBound: () -> Boolean = { false },
    private val isWidgetApp: () -> Boolean = { false },
    private val isPushWakeGrace: () -> Boolean = { false },
) {
    val allPackages: List<String> = when {
        packageNames.isEmpty() -> if (packageName.isNullOrEmpty()) emptyList() else listOf(packageName)
        packageName.isNullOrEmpty() || packageName in packageNames -> packageNames
        else -> buildList(packageNames.size + 1) {
            add(packageName)
            addAll(packageNames)
        }
    }
    private var cachedUidFrozen: Boolean? = null
    private var cachedForeground: Boolean? = null
    private var cachedServiceRole: ServiceRoleProtection? = null
    private var cachedFgs: Boolean? = null
    private var cachedLiveWallpaper: Boolean? = null
    private var cachedAutofillService: Boolean? = null
    private var cachedAutofillOrCredentialSession: Boolean? = null
    private var cachedNetworkTransfer: Boolean? = null
    private var cachedLowLatencyCodec: Boolean? = null
    private var cachedForegroundBinder: Boolean? = null
    private var cachedWidgetApp: Boolean? = null
    private var cachedPushWakeGrace: Boolean? = null

    fun isUidFrozen(): Boolean =
        cachedUidFrozen ?: isUidFrozen.invoke().also { cachedUidFrozen = it }

    fun isCurrentlyForeground(): Boolean =
        cachedForeground ?: isCurrentlyForeground.invoke().also { cachedForeground = it }

    fun serviceRoleProtection(): ServiceRoleProtection =
        cachedServiceRole ?: serviceRoleProvider.invoke().also { cachedServiceRole = it }

    fun hasForegroundService(): Boolean =
        cachedFgs ?: hasForegroundService.invoke().also { cachedFgs = it }

    fun isActiveLiveWallpaper(): Boolean =
        cachedLiveWallpaper ?: isActiveLiveWallpaper.invoke().also { cachedLiveWallpaper = it }

    fun isActiveAutofillService(): Boolean =
        cachedAutofillService ?: isActiveAutofillService.invoke().also { cachedAutofillService = it }

    fun isInActiveAutofillOrCredentialSession(): Boolean =
        cachedAutofillOrCredentialSession
            ?: isInActiveAutofillOrCredentialSession.invoke().also { cachedAutofillOrCredentialSession = it }

    fun isActiveNetworkTransfer(): Boolean =
        cachedNetworkTransfer ?: isActiveNetworkTransfer.invoke().also { cachedNetworkTransfer = it }

    fun hasActiveLowLatencyCodec(): Boolean =
        cachedLowLatencyCodec ?: hasActiveLowLatencyCodec.invoke().also { cachedLowLatencyCodec = it }

    fun isForegroundBinderBound(): Boolean =
        cachedForegroundBinder ?: isForegroundBinderBound.invoke().also { cachedForegroundBinder = it }

    fun isWidgetApp(): Boolean =
        cachedWidgetApp ?: isWidgetApp.invoke().also { cachedWidgetApp = it }

    /** 该 UID 是否刚被系统推送唤醒、仍处于「允许应用完成建连与通知构建」的宽限窗口内。 */
    fun isPushWakeGrace(): Boolean =
        cachedPushWakeGrace ?: isPushWakeGrace.invoke().also { cachedPushWakeGrace = it }
}

/**
 * 跨 OS1–OS4 共用的纯函数闸门裁决引擎（零反射、零 Android 服务句柄，支持 100% JVM 单元测试）。
 *
 * 统一收口 `system_server`（S6/S7/S8/S20/S21/S23/S24/S26/S27/S33）与
 * `com.miui.powerkeeper`（P9/P10/P22/P23/P25/P26）的免冻、解冻拦截与广播放行优先级，
 * 消除双进程各自手写判定分支造成的语义漂移。
 */
internal object GateDecision {

    /**
     * 冻结闸门三层判定。
     *
     * 注意：`messageAppSet` 应用设计语义是「平时照常墓碑冻结省电，收到推送包/广播时短暂解冻」，
     * 因此此处对单纯消息应用始终返回 [GateReason.ALLOW_FREEZE]；仅当消息应用里的条目属于系统推送服务
     * （[BuiltinProtect.SYSTEM_PUSH_PACKAGES]）时改为 [GateReason.SYSTEM_PUSH_SERVICE] 免冻——
     * 冻结推送服务会掐断 FCM 套接字，息屏推送只能等亮屏补投。
     */
    fun decideFreeze(
        ctx: AppGateContext,
        prefs: PrefsSnapshot,
        checkFgs: Boolean,
    ): GateReason {
        val pkgs = ctx.allPackages
        if (pkgs.isEmpty()) return GateReason.ALLOW_FREEZE
        // 强制冻结是用户显式选择：以下软保护只对非强制冻结生效，
        // 强制冻结目标仅受白名单、内置保护、系统关键角色与前台可见硬闸约束。
        // 无条件生效的只有：白名单（用户显式豁免）、内置保护、系统关键角色，以及调用方的前台可见硬闸。
        val inForceFreeze = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, pkgs, ctx.uid)
        if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, pkgs, ctx.uid)) {
            return GateReason.WHITE_LIST
        }
        // 系统推送服务（GMS/GSF）被列入消息应用时视为「需要保持长连接」：冻结它会掐断 FCM 套接字，
        // 息屏期间的推送只能等亮屏后补投。此处保持其免冻，等价于用户手动加白名单，但不需要额外开关；
        // 用户显式把它加入「强制冻结」时仍尊重其选择。
        if (AppUidUtils.containsAnyPolicyTarget(prefs.messageAppSet, pkgs, ctx.uid) &&
            pkgs.any { it in BuiltinProtect.SYSTEM_PUSH_PACKAGES } &&
            !inForceFreeze
        ) {
            return GateReason.SYSTEM_PUSH_SERVICE
        }
        // 刚被系统推送唤醒的应用需要时间完成建连、拉消息与构建通知；Greeze 默认 5 秒重冻会把它截断，
        // 通知延迟与推送反复重试，因此宽限窗口内不执行冻结。宽限只对「消息应用」且非强制冻结生效：
        // 其他应用（尤其是强制冻结/省电优先）解冻后仍按系统 5 秒重冻，不替用户推翻其冻结选择。
        if (ctx.uid >= 10000 &&
            !inForceFreeze &&
            AppUidUtils.containsAnyPolicyTarget(prefs.messageAppSet, pkgs, ctx.uid) &&
            ctx.isPushWakeGrace()
        ) {
            return GateReason.PUSH_WAKE_GRACE
        }
        if (pkgs.any { it in BuiltinProtect.FREEZE_EXEMPT_PACKAGES }) {
            return GateReason.BUILTIN_PROTECT
        }
        when (ctx.serviceRoleProtection()) {
            ServiceRoleProtection.DEFAULT_IME -> return GateReason.DEFAULT_IME
            ServiceRoleProtection.ACCESSIBILITY -> return GateReason.ACCESSIBILITY_SERVICE
            ServiceRoleProtection.UNKNOWN -> return GateReason.UNKNOWN_SERVICE_ROLES
            ServiceRoleProtection.NONE -> Unit
        }
        if (ctx.isInActiveAutofillOrCredentialSession()) {
            return GateReason.AUTOFILL_CREDENTIAL_SESSION
        }
        if (ctx.uid >= 10000 && !inForceFreeze && ctx.hasActiveLowLatencyCodec()) {
            return GateReason.ACTIVE_LOW_LATENCY_CODEC
        }
        if (checkFgs &&
            ctx.uid >= 10000 &&
            !inForceFreeze &&
            AppUidUtils.containsAnyPolicyTarget(prefs.notFreezeWhenHasFgsSet, pkgs, ctx.uid) &&
            ctx.hasForegroundService()
        ) {
            return GateReason.FOREGROUND_SERVICE
        }
        if (ctx.uid >= 10000 &&
            !inForceFreeze &&
            AppUidUtils.containsAnyPolicyTarget(prefs.downloadProtectSet, pkgs, ctx.uid) &&
            ctx.isActiveNetworkTransfer()
        ) {
            return GateReason.ACTIVE_NETWORK_TRANSFER
        }
        return GateReason.ALLOW_FREEZE
    }

    /**
     * 免冻结/免查杀硬保护快速判定（供 PowerKeeper P9/P10/P22/P23/guardKill 共用）。
     */
    fun isFreezeOrKillExempt(ctx: AppGateContext, prefs: PrefsSnapshot): Boolean =
        decideFreeze(ctx, prefs, checkFgs = false).blocksFreeze

    /**
     * 亮屏解冻豁免判断：
     * - 核心系统 UID（`< 10000`）与用户免冻白名单始终随亮屏放行；
     * - 当前正处于屏幕前台/可见的应用放行；
     * - 系统默认输入法、无障碍服务（含未就绪保守态）放行；
     * - 当前动态壁纸、当前自动填充服务与前台 Binder 关联 UID 放行；
     * - 未配置后台解冻压制且未强制冻结的桌面小组件应用及拥有活跃前台服务的 `notFreezeWhenHasFgsSet` 应用放行。
     */
    fun decideScreenOnThawExempt(ctx: AppGateContext, prefs: PrefsSnapshot): Boolean {
        if (AppUidUtils.appIdOf(ctx.uid) in 0 until 10000) return true
        val pkgs = ctx.allPackages
        if (pkgs.isEmpty()) return false
        if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, pkgs, ctx.uid)) return true
        if (ctx.isCurrentlyForeground()) return true
        if (ctx.serviceRoleProtection().blocksFreeze) return true
        if (ctx.isActiveLiveWallpaper() || ctx.isActiveAutofillService() || ctx.isForegroundBinderBound()) {
            return true
        }
        if (AppUidUtils.containsAnyPolicyTarget(prefs.blockThawSet, pkgs, ctx.uid) ||
            AppUidUtils.containsAnyPolicyTarget(prefs.ignoreNetworkWakeSet, pkgs, ctx.uid)
        ) {
            return false
        }
        if (ctx.uid >= 10000 &&
            !AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, pkgs, ctx.uid) &&
            ctx.isWidgetApp()
        ) {
            return true
        }
        return ctx.uid >= 10000 &&
            !AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, pkgs, ctx.uid) &&
            AppUidUtils.containsAnyPolicyTarget(prefs.notFreezeWhenHasFgsSet, pkgs, ctx.uid) &&
            ctx.hasForegroundService()
    }

    /**
     * 解冻闸门统一裁决（供 S18/S20/S21/S24/S26/S27/S30/S66/S67 共用）。
     *
     * @param pushHandoffActive 系统推送刚投递过「需要应用自己构建通知」的广播，窗口内放行一次广播解冻
     * @param proxyNotifyCovered 系统推送刚替该应用代发过通知，窗口内继续拦截它自身的广播唤醒以免重复通知
     */
    fun decideThaw(
        ctx: AppGateContext,
        reason: String,
        prefs: PrefsSnapshot,
        pushHandoffActive: Boolean = false,
        proxyNotifyCovered: Boolean = false,
    ): ThawGateVerdict {
        val pkgs = ctx.allPackages
        if (!ctx.isGreezeReady ||
            !AppUidUtils.isManagedAppUid(ctx.uid) ||
            pkgs.isEmpty() ||
            reason.isBlank()
        ) {
            return ThawGateVerdict.Allow(ThawAllowReason.UNMANAGED_OR_UNREADY)
        }
        if (FreezeReasonClassifier.isUserOpenReason(reason) ||
            FreezeReasonClassifier.isNotificationOpenReason(reason)
        ) {
            return ThawGateVerdict.Allow(ThawAllowReason.USER_OPEN)
        }
        if (ctx.isCurrentlyForeground()) {
            return ThawGateVerdict.Allow(ThawAllowReason.CURRENTLY_FOREGROUND)
        }
        if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, pkgs, ctx.uid)) {
            return ThawGateVerdict.Allow(ThawAllowReason.WHITE_LIST)
        }
        if (ctx.serviceRoleProtection().blocksFreeze) {
            return ThawGateVerdict.Allow(ThawAllowReason.PROTECTED_SYSTEM_SERVICE)
        }
        if (FreezeReasonClassifier.isScreenOnThawReason(reason) && decideScreenOnThawExempt(ctx, prefs)) {
            return ThawGateVerdict.Allow(ThawAllowReason.SCREEN_ON_EXEMPT)
        }
        if (!ctx.isUidFrozen()) {
            return ThawGateVerdict.Allow(ThawAllowReason.NOT_FROZEN)
        }
        val isActiveMessageApp = !AppUidUtils.containsAnyPolicyTarget(prefs.ignoreNetworkWakeSet, pkgs, ctx.uid) &&
            AppUidUtils.containsAnyPolicyTarget(prefs.messageAppSet, pkgs, ctx.uid)
        val normReason = FreezeReasonClassifier.normalizeReason(reason)
        val allowedForActiveMessage = isActiveMessageApp && (normReason == "mipush" || normReason == "alarm")
        val isPushDeliveryOrBroadcast = FreezeReasonClassifier.isBroadcastThawReason(reason) || normReason == "mipush"
        val rule = when {
            FreezeReasonClassifier.isSyncBinderThawReason(reason) &&
                AppUidUtils.containsAnyPolicyTarget(prefs.forbidSyncBinderSet, pkgs, ctx.uid) ->
                InterceptRule.FORBID_SYNC_BINDER
            FreezeReasonClassifier.isNetworkWakeReason(reason) &&
                AppUidUtils.containsAnyPolicyTarget(prefs.ignoreNetworkWakeSet, pkgs, ctx.uid) ->
                InterceptRule.IGNORE_NETWORK
            prefs.disableCharge && FreezeReasonClassifier.isChargeThawReason(reason) ->
                InterceptRule.NO_CHARGE_THAW
            prefs.disableScreenOnThaw && FreezeReasonClassifier.isScreenOnThawReason(reason) ->
                InterceptRule.NO_SCREEN_ON_THAW
            AppUidUtils.containsAnyPolicyTarget(prefs.blockThawSet, pkgs, ctx.uid) &&
                !allowedForActiveMessage &&
                !(pushHandoffActive && isPushDeliveryOrBroadcast) &&
                // 广播类解冻维持历史语义（消息应用靠自身广播/长连接唤醒收消息）；
                // 仅当该应用的推送由推送服务代发通知时继续拦截其自身广播唤醒，避免重复通知。
                (!FreezeReasonClassifier.isAllowedThawReason(reason) ||
                    (proxyNotifyCovered && FreezeReasonClassifier.isBroadcastThawReason(reason))) ->
                InterceptRule.BLOCK_THAW
            else -> null
        }
        return if (rule != null) {
            ThawGateVerdict.Intercept(rule)
        } else {
            ThawGateVerdict.Allow(ThawAllowReason.ALLOWED_BY_POLICY)
        }
    }

    /**
     * 广播投递闸门裁决（供 S24 `GreezeManagerService#isAllowBroadcast` 调用）。
     */
    fun decideBroadcastAllow(
        ctx: AppGateContext,
        prefs: PrefsSnapshot,
    ): BroadcastGateVerdict {
        val pkgs = ctx.allPackages
        if (!ctx.isGreezeReady || !AppUidUtils.isManagedAppUid(ctx.uid) || pkgs.isEmpty()) {
            return BroadcastGateVerdict.DelegateToRom
        }
        val thawVerdict = decideThaw(ctx, "broadcast", prefs)
        if (thawVerdict is ThawGateVerdict.Intercept) {
            return BroadcastGateVerdict.Intercept(thawVerdict.rule)
        }
        val suppressMessageExemption = AppUidUtils.containsAnyPolicyTarget(prefs.ignoreNetworkWakeSet, pkgs, ctx.uid)
        val suppressFgsExemption = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, pkgs, ctx.uid) ||
            AppUidUtils.containsAnyPolicyTarget(prefs.blockThawSet, pkgs, ctx.uid) ||
            suppressMessageExemption
        val exempt = AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, pkgs, ctx.uid) ||
            ctx.serviceRoleProtection().blocksFreeze ||
            (!suppressMessageExemption && AppUidUtils.containsAnyPolicyTarget(prefs.messageAppSet, pkgs, ctx.uid)) ||
            (!suppressFgsExemption &&
                AppUidUtils.containsAnyPolicyTarget(prefs.notFreezeWhenHasFgsSet, pkgs, ctx.uid) &&
                ctx.hasForegroundService())
        return if (exempt) {
            BroadcastGateVerdict.AllowExempt
        } else {
            BroadcastGateVerdict.DelegateToRom
        }
    }

    /**
     * Launch Mode（`AurogonImmobulusMode#addLaunchModeQiutList(AurogonAppInfo)`）入队源头过滤。
     *
     * 仅针对具备桌面图标的非系统应用且用户显式配置了 `forceFreezeSet` 或 `blockThawSet` 的目标，
     * 阻止国际版 `isAutoStartRestrict` 等路径将其加入退出后自动解冻队列；
     * 系统应用、无图标组件、未开启双开冻结的 user 999 实例以及所有受冻结保护目标均原样放行。
     */
    fun shouldSkipLaunchModeQuitListForApp(
        ctx: AppGateContext,
        isSystemApp: Boolean,
        hasIcon: Boolean,
        prefs: PrefsSnapshot,
    ): Boolean {
        if (isSystemApp || !hasIcon) return false
        if (!AppUidUtils.isManagedAppUid(ctx.uid, prefs.freezeDualApp)) return false
        if (ctx.isCurrentlyForeground()) return false
        val pkgs = ctx.allPackages
        if (pkgs.isEmpty()) return false
        val explicitlyRestricted = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, pkgs, ctx.uid) ||
            AppUidUtils.containsAnyPolicyTarget(prefs.blockThawSet, pkgs, ctx.uid)
        if (!explicitlyRestricted) return false
        return !decideFreeze(ctx, prefs, checkFgs = true).blocksFreeze
    }
}
