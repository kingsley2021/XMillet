package io.github.univers629.millet.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.univers629.millet.core.ConflictReport
import io.github.univers629.millet.core.ConflictSeverity
import io.github.univers629.millet.core.HookInstallRegistry
import io.github.univers629.millet.core.RomCapabilities
import io.github.univers629.millet.core.RootHelper
import io.github.univers629.millet.core.Tx
import io.github.univers629.millet.core.TxInline
import io.github.univers629.millet.core.VersionGate
import io.github.univers629.millet.core.XposedPrefsBridge
import io.github.univers629.millet.R
import io.github.univers629.millet.ipc.HookCoverage
import io.github.univers629.millet.ipc.PowerKeeperBinderClient
import io.github.univers629.millet.ui.theme.isInDarkTheme
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close2
import top.yukonga.miuix.kmp.icon.symbol.Error1
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter

/**
 * Hook 点位与系统环境状态等级。
 */
enum class HookDiagnosticLevel {
    PASSED,
    WARNING,
    FAILED
}

/**
 * 单个 Hook 点位或运行环境的检测条目模型。
 */
data class HookDiagnosticEntry(
    val id: String,
    val title: String,
    val targetClassOrMethod: String,
    val level: HookDiagnosticLevel,
    val summaryText: String,
    val detailText: String,
    val suggestion: String? = null,
    /**
     * 是否属于辅助信息。可选项不计入顶部通过数与整体状态；
     * 官方策略链路、安装账本与真实冻结证据不能作为可选项排除。
     */
    val optional: Boolean = false,
    /**
     * 面向流式检测日志与用户截图反馈的紧凑技术明细行（如两侧覆盖比、能力位、缺失/失败点位 ID）。
     */
    val consoleLines: List<String> = emptyList(),
    /**
     * 通过项也需要显示建议时置 true（如 Doze：观测点齐备，但上次深睡被系统拒绝）。
     * 默认 false，避免通过项堆满建议文案。
     */
    val suggestionWhenPassed: Boolean = false,
)

private fun triFlag(value: Boolean?): String = when (value) {
    true -> "1"
    false -> "0"
    null -> "?"
}

/**
 * 检测明细行（consoleLines）中可翻译的键名与取值片段（内联 [TxInline] 片段）。
 *
 * 生成端与 [parseConsoleDetailRows] 解析端共用同一组片段：解析时按片段比对而不是按中文字面量比对，
 * 保证任意界面语言下明细行的结构（` | ` 分段、`=` / `:` 键值）保持一致。
 */
internal object HookCheckTokens {
    private fun k(name: String): String = TxInline.of("hookcheck_label_$name")
    private fun v(name: String): String = TxInline.of("hookcheck_value_$name")

    val SYS_SIDE = k("sys_side")
    val PK_SIDE = k("pk_side")
    val FAILED = k("failed")
    val UNSUPPORTED = k("unsupported")
    val GATED = k("gated")
    val GAP = k("gap")
    val HOST_MISSING = k("host_missing")
    val FAILED_TARGETS = k("failed_targets")
    val TARGET_PROCESSES = k("target_processes")
    val SCOPE = k("scope")
    val CLOUD_LISTS = k("cloud_lists")
    val NOTE = k("note")
    val DETAIL = k("detail")
    val PROCESS = k("process")
    val STATUS = k("status")
    val FRAMEWORK = k("framework")
    val INFO = k("info")
    val TIER = k("tier")
    val PROPS = k("props")
    val REMOTE_PREFS = k("remote_prefs")
    val SYSTEM_SCOPE = k("system_scope")
    val THIRD_PARTY_MODULES = k("third_party_modules")
    val ROOT_MODULE_SCAN = k("root_module_scan")
    val HANDSHAKE = k("handshake")
    val CAPS = k("caps")
    val REGISTRATION = k("registration")
    val BACKEND_STATE = k("backend_state")
    val BACKEND_DETAIL = k("backend_detail")
    val INTERFACE = k("interface")
    val EVIDENCE_SOURCE = k("evidence_source")
    val CONFIRMED = k("confirmed")
    val LEDGER_UIDS = k("ledger_uids")
    val SEV_CRITICAL = k("sev_critical")
    val SEV_WARNING = k("sev_warning")
    val SEV_INFO = k("sev_info")

    val NOT_REPORTED = v("not_reported")
    val SUPPORTED = v("supported")
    val NOT_SUPPORTED = v("not_supported")
    val EMPTY = v("empty")
    val NORMAL = v("normal")
    val NONE = v("none")
    val SCANNED = v("scanned")
    val SKIPPED_NO_ROOT = v("skipped_no_root")
    val ONLINE = v("online")
    val OFFLINE = v("offline")
    val READY = v("ready")
    val NOT_READY = v("not_ready")
    val CONNECTED = v("connected")
    val DISCONNECTED = v("disconnected")
}

private fun formatWireBrief(label: String, wire: HookInstallRegistry.Wire): String {
    if (!wire.hasData) return "$label: ${HookCheckTokens.NOT_REPORTED}"
    return buildString {
        append(label).append(": ").append(wire.installed).append('/').append(wire.total)
        if (wire.failed.isNotEmpty()) {
            append(" | ").append(HookCheckTokens.FAILED).append('=')
                .append(wire.failed.joinToString(",") { describeHookId(it) })
        }
        if (wire.unsupported.isNotEmpty()) {
            append(" | ").append(HookCheckTokens.UNSUPPORTED).append('=')
                .append(wire.unsupported.joinToString(",") { describeHookId(it) })
        }
        if (wire.gated.isNotEmpty()) {
            append(" | ").append(HookCheckTokens.GATED).append('=')
                .append(wire.gated.joinToString(",") { describeHookId(it) })
        }
    }
}

/**
 * 点位编号到宿主方法名的对照表。
 *
 * 覆盖列表原始值仅含 `S22`、`P28_NO_RESTRICT` 等编号；此处将 73 个点位映射为
 * 「编号(类#方法)」，便于诊断页在未支持/失败项中直接显示对应的宿主类与方法。
 * 新增点位时同步补一行即可，缺条目会退化成裸编号。
 */
internal val HOOK_ID_TARGET_HINTS: Map<String, String> = mapOf(
    "P1" to "PowerKeeperApplication#onCreate",
    "P2" to "MilletPolicy#<init>",
    "P3" to "MilletPolicy#dealCloudWhiteList",
    "P4" to "MilletPolicy#onCloudWhiteListChanged",
    "P5" to "MilletPolicy#dealNoRestrictApp",
    "P6" to "MilletPolicy#dealSleepModeWhiteList",
    "P7" to "CommonAdapter#addPowerSaveWhitelistApps",
    "P8" to "CommonAdapter#removePowerSaveWhitelistApps",
    "P9" to "MilletHandler#handleMessage",
    "P10" to "MilletBrightHandler#handleMessage",
    "P11" to "PowerCheckerController#clearApp",
    "P12" to "PowerStateMachine#clearAppWhenScreenOffTimeOut",
    "P13" to "PowerStateMachine#clearAppWhenScreenOffTimeOutInNight",
    "P14" to "PowerStateMachine#clearUnactiveApps",
    "P17" to "FreezeBinder#<init>",
    "P18" to "PowerKeeperManager#<init>",
    "P20" to "BrightScenarioBase#<init>",
    "P21_KILL" to "ProcessManager#kill",
    "P22_KILL_POLICY" to "KillProcessController#shouldKillByCheckerPolicy",
    "P23_FROZEN_DECISION" to "FrozenAppController#appIsAllowToFrozen",
    "P24_NO_CHARGE_THAW" to "EventsAggregator#notifyForCharging",
    "P25_AUTO_KILL" to "PowerCheckerController#autoKillApp",
    "P26_AUDIO_KILL" to "AudioDisguiseController#killApp",
    "P27" to "GlobalFeatureConfigureHelper#updateGlobalConfigure",
    "P28_NO_RESTRICT" to "ActiveStateController#dealNoRestrictApp",
    "P29" to "MilletUtils#isAppUid",
    "P30_CLOUD_DOZE_READ" to "GlobalFeatureConfigureHelper#getDozeWhiteListApps",
    "P31_USER_POWER_SAVE_CONFIG" to "PowerSaveConfigureManager#setPowerSaveAppConfigure",
    "P32_GET_POWER_SAVE_CONFIG" to "PowerSaveConfigureManager#getPowerSaveAppConfigure",
    "P33_CHARGE_STRATEGY" to "FrozenAppController#setChangeFrozenStrategy",
    "P34" to "AppClusterController#isControlApp",
    "P35_FAST_SCREEN_OFF_FREEZE" to "AppStateFrozenControl#frozenAppLater",
    "P36_BRIGHT_FROZEN_THAW" to "BrightController#frozenThaw",
    "P37_FORCE_DOZE_WHITELIST" to "ForceDozeController#removeWhiteListAppsIfEnterForceIdle",
    "P38_PK_BG_SERVICE_START" to "PowerKeeperBackgroundService#onStartCommand",
    "S1" to "ActivityManagerService#registerReceiverWithFeature",
    "S2" to "GreezeManagerService#<init>",
    "S2_Gate" to "GreezeManagerService#<init>_Lifecycle",
    "S3" to "AurogonImmobulusMode#<init>",
    "S4" to "ProcessList#addProcessNameLocked",
    "S5" to "ProcessErrorStateRecord#appNotResponding",
    "S6" to "GreezeManagerService#freezeUids",
    "S7" to "GreezeManagerService#freezeAction",
    "S8" to "AurogonImmobulusMode#checkAppStatusForFreeze",
    "S9" to "BroadcastSkipPolicy#shouldSkipMessage",
    "S9_STATIC" to "BroadcastSkipPolicy#shouldSkipMessage(static)",
    "S10" to "BroadcastQueue#deliverToRegisteredReceiverLocked",
    "S11" to "ActivityManagerService#setSystemProcess",
    "S12" to "DeviceIdleController#onStart",
    "S13" to "DeviceIdleController#motionLocked",
    "S14" to "DeviceIdleController#moveToStateLocked",
    "S15" to "ProcessList#removeProcessNameLocked",
    "S16" to "ProcessList#handleProcessStartedLocked",
    "S17" to "GreezeManagerService#freezeProcess",
    "S18" to "GreezeManagerService#thawProcess",
    "S19" to "AnrHelper#appNotResponding/deferAppNotResponding",
    "S20" to "GreezeManagerService#thawUid",
    "S21" to "GreezeManagerService#thawUids",
    "S21_WAKELOCK" to "PowerManagerService#acquireWakeLockInternal",
    "S22" to "GreezeManagerService#dispatchThawEvent",
    "S22_KILL" to "ProcessManager#kill",
    "S23" to "GreezeManagerService#freezePids",
    "S24" to "GreezeManagerService#isAllowBroadcast",
    "S25" to "GreezeManagerService#deferBroadcastForMiui",
    "S26" to "GreezeManagerService#thawUidAsync",
    "S27" to "GreezeManagerService#thawAll",
    "S28" to "AurogonImmobulusMode#isUidValid",
    "S29" to "GreezeManagerService#checkStateForScrOff",
    "S30" to "GreezeManagerService#notifyExcuteServices",
    "S31" to "AurogonImmobulusMode#updateTargetList",
    "S32_CLOUD_FROZEN_WL" to "ListAppsManager#dealCloudWhiteList",
    "S33_POLICY_ALLOW_FREEZE" to "PolicyMaker#isAllowFreeze",
    "S43_LIST_APPS_INIT" to "ListAppsManager#<init>",
    "S44_WHITE_LIST_QUERY" to "ListAppsManager#isInWhiteList",
    "S45_AUROGON_FILTER" to "AurogonFilterManager#filter",
    "S66_LM_REPORT_NET" to "GreezeManagerService#reportNet",
    "S67_LM_EXECUTE_SERVICE" to "GreezeManagerService#notifyExcuteServices(3)",
    "S68_LM_QUIT_LIST_GUARD" to "AurogonImmobulusMode#addLaunchModeQiutList",
    "S34" to "DeviceIdleController#isUpcomingAlarmClock",
    "S38_DOZE_BECOME_ACTIVE" to "DeviceIdleController#becomeActiveLocked",
    "S39_DOZE_STEP_IDLE" to "DeviceIdleController#stepIdleStateLocked",
    "S40_DOZE_EVENT" to "DeviceIdleController#addEvent",
    "S41_ALARM_ADJUST_IDLE_UNTIL" to "AlarmManagerService#adjustIdleUntilTime",
    "S42_DOZE_CONSTRAINTS" to "DeviceIdleController#updateActiveConstraintsLocked",
    "S46_DOZE_WHITELIST_APPIDS" to "DeviceIdleController#updateWhitelistAppIdsLocked",
    "S47_OOM_ADJUSTER" to "OomAdjuster#applyOomAdjLSP",
    "S48_CACHED_APP_OPTIMIZER" to "CachedAppOptimizer#<init>",
    "S49_START_SERVICE" to "ActiveServices#startServiceLocked",
    "S50_BIND_SERVICE" to "ActiveServices#bindServiceLocked",
    "S51_ALARM_DELIVER" to "AlarmManagerService#deliverAlarmsLocked",
    "S52_ALARM_SET_IMPL" to "AlarmManagerService#setImplLocked",
    "S53_JOB_READY" to "JobSchedulerService#isReadyToBeExecutedLocked",
    "S54_JOB_COMPLETED" to "JobSchedulerService#onJobCompletedLocked",
    "S55_FROZEN_SOCKET_RETENTION" to "ConnectivityService#destroySockets",
    "S56_NOTIFICATION_POSTED" to "NotificationManagerService#enqueueNotificationInternal",
    "S57_AUTOFILL_START" to "AutofillManagerServiceImpl#startSessionLocked",
    "S58_AUTOFILL_END" to "AutofillManagerServiceImpl#finishSessionLocked",
    "S59_CREDENTIAL_START" to "CredentialManagerServiceImpl#startSession",
    "S60_CREDENTIAL_END" to "RequestSession#finishSession",
)

private fun describeHookId(id: String): String {
    val hint = HOOK_ID_TARGET_HINTS[id]
    return if (hint != null) "$id($hint)" else id
}

/** 整串可翻译文案（界面侧经 txt()/resolveRichText 解析）。 */
private fun tx(name: String, vararg args: Any?): String = Tx.of(name, *args)

/** 可拼接的内联可翻译片段。 */
private fun inl(name: String, vararg args: Any?): String = TxInline.of(name, *args)

private fun inlPlural(name: String, count: Int, vararg args: Any?): String = TxInline.plural(name, count, *args)

/** 把可能为整串 Tx 的外部文案转为可拼接片段。 */
private fun wrap(s: String): String = TxInline.wrap(s)

/**
 * 依据当前运行时状态快照与系统环境构建诊断条目列表。
 *
 * 条目中的文案均为 [Tx] 编码串或含 [TxInline] 内联片段的富文本，展示前需经
 * `resolveRichText`（或仅整串时 `txt()`）按当前语言解析；`title` 始终为整串 [Tx]。
 */
fun generateHookDiagnostics(
    runtimeStatus: PowerKeeperBinderClient.RuntimeStatusSnapshot,
    kernelFreezer: RootHelper.KernelFreezer = RootHelper.KernelFreezer.UNKNOWN,
    frameworkState: XposedPrefsBridge.XposedFrameworkState = XposedPrefsBridge.XposedFrameworkState(),
    kernelEvidenceConfirmed: Boolean = false,
    kernelEvidenceSource: String = "UNCONFIRMED",
    milletBackendState: String = "UNCONFIRMED",
    milletBackendDetail: String = "",
    conflictReport: ConflictReport = ConflictReport.EMPTY,
): List<HookDiagnosticEntry> {
    val tk = HookCheckTokens
    val entries = ArrayList<HookDiagnosticEntry>()
    val coverage = runtimeStatus.hookCoverage
    // 注册结果与宿主类能力位分开；旧模块未上报时保持未确认。
    val greezeRegistered = coverage.capability("greeze_registered")
    val milletRegistered = coverage.capability("millet_registered")
    val controllerRegistered = coverage.capability("controller_registered")
    val bothSidesReported = hasPositiveCoverage(coverage.sys) && hasPositiveCoverage(coverage.pk)

    // 0. 运行环境：宿主 ROM 决定了哪些点位本来就存在，必须先摆出来，
    //    否则用户会把「本版本没有这个子系统」误读成「模块装坏了」。
    val romTierLabel = VersionGate.romTier?.name ?: "UNKNOWN"
    entries.add(
        HookDiagnosticEntry(
            id = "run_env",
            title = tx("hookcheck_run_env_title"),
            targetClassOrMethod = "ro.mi.os.version.name / ro.miui.ui.version.name",
            level = if (VersionGate.romTier == null) {
                HookDiagnosticLevel.WARNING
            } else {
                HookDiagnosticLevel.PASSED
            },
            summaryText = VersionGate.describeRom(),
            detailText = when (VersionGate.romTier) {
                VersionGate.RomTier.MIUI14 -> inl("hookcheck_run_env_detail_miui14")
                VersionGate.RomTier.OS1, VersionGate.RomTier.OS2 -> inl("hookcheck_run_env_detail_os12")
                VersionGate.RomTier.OS3 -> inl("hookcheck_run_env_detail_os3")
                VersionGate.RomTier.OS4 -> inl("hookcheck_run_env_detail_os4")
                null -> inl("hookcheck_run_env_detail_unknown")
            } + inl("hookcheck_run_env_detail_suffix"),
            consoleLines = listOf("${tk.TIER}=$romTierLabel | ${tk.PROPS}: miOs=${VersionGate.miOsVersionName.ifBlank { "-" }}, miui=${VersionGate.miuiVersionName.ifBlank { "-" }}"),
        )
    )

    // 0.5 LibXposed 框架服务能力、作用域与热重载状态
    if (frameworkState.isServiceConnected) {
        val missingScopes = frameworkState.missingScopes
        val staleTargets = frameworkState.staleTargets
        val failedTargets = frameworkState.failedTargets
        val fwLevel = when {
            !frameworkState.supportsRemotePrefs -> HookDiagnosticLevel.FAILED
            missingScopes.isNotEmpty() || staleTargets.isNotEmpty() -> HookDiagnosticLevel.WARNING
            else -> HookDiagnosticLevel.PASSED
        }
        val displayTargets = frameworkState.coreTargets.ifEmpty { frameworkState.runningTargets }
        val targetLine = if (displayTargets.isNotEmpty()) {
            "${tk.TARGET_PROCESSES}: " + displayTargets.joinToString(", ") { t ->
                "${t.processName}=${t.state.name}(v${t.loadedVersionCode})"
            }
        } else {
            null
        }
        val capsSummary = buildString {
            append("${frameworkState.frameworkName} ${frameworkState.frameworkVersion} (API ${frameworkState.apiVersion})")
            append(" | ${tk.REMOTE_PREFS}=${if (frameworkState.supportsRemotePrefs) tk.SUPPORTED else tk.NOT_SUPPORTED}")
            append(", ${tk.SYSTEM_SCOPE}=${if (frameworkState.supportsSystemHook) tk.SUPPORTED else tk.NOT_SUPPORTED}")
            append(", ${tk.SCOPE}=${if (frameworkState.scope.isEmpty()) tk.EMPTY else frameworkState.scope.joinToString(",")}")
            if (targetLine != null) append(" | ").append(targetLine)
        }
        val fwSuggestion = when {
            !frameworkState.supportsRemotePrefs -> tx("hookcheck_fw_suggestion_update_lsposed")
            missingScopes.isNotEmpty() -> tx("hookcheck_fw_suggestion_missing_scopes", missingScopes.joinToString(", "))
            failedTargets.isNotEmpty() -> Tx.plural("hookcheck_fw_suggestion_reload_failed", failedTargets.size)
            staleTargets.isNotEmpty() -> Tx.plural("hookcheck_fw_suggestion_stale", staleTargets.size)
            else -> null
        }
        entries.add(
            HookDiagnosticEntry(
                id = "libxposed_service",
                title = tx("hookcheck_fw_title"),
                targetClassOrMethod = "XposedService (API ${frameworkState.apiVersion})",
                level = fwLevel,
                summaryText = when {
                    !frameworkState.supportsRemotePrefs -> tx("hookcheck_fw_summary_no_remote_prefs")
                    missingScopes.isNotEmpty() -> Tx.plural("hookcheck_fw_summary_missing_scopes", missingScopes.size)
                    failedTargets.isNotEmpty() -> Tx.plural("hookcheck_fw_summary_reload_failed", failedTargets.size)
                    staleTargets.isNotEmpty() -> Tx.plural("hookcheck_fw_summary_stale", staleTargets.size)
                    else -> tx("hookcheck_fw_summary_ok")
                },
                detailText = capsSummary,
                suggestion = fwSuggestion,
                optional = fwLevel == HookDiagnosticLevel.PASSED,
                consoleLines = buildList {
                    add("${frameworkState.frameworkName} ${frameworkState.frameworkVersion} (API ${frameworkState.apiVersion}) | ${tk.REMOTE_PREFS}=${if (frameworkState.supportsRemotePrefs) "1" else "0"} | ${tk.SCOPE}=[${frameworkState.scope.joinToString(",")}]")
                    if (targetLine != null) add(targetLine)
                },
            )
        )
    }

    // 0.8 冲突模块与系统属性自动检测
    val conflictLevel = when {
        conflictReport.hasCritical -> HookDiagnosticLevel.FAILED
        conflictReport.hasWarning -> HookDiagnosticLevel.WARNING
        else -> HookDiagnosticLevel.PASSED
    }
    val criticalConflicts = conflictReport.items.filter { it.severity == ConflictSeverity.CRITICAL }
    val warningConflicts = conflictReport.items.filter { it.severity == ConflictSeverity.WARNING }
    val infoConflicts = conflictReport.items.filter { it.severity == ConflictSeverity.INFO }
    entries.add(
        HookDiagnosticEntry(
            id = "conflict_env",
            title = tx("hookcheck_conflict_title"),
            targetClassOrMethod = tx("hookcheck_conflict_target"),
            level = conflictLevel,
            summaryText = when {
                criticalConflicts.isNotEmpty() -> inlPlural("hookcheck_conflict_summary_critical", criticalConflicts.size) +
                    if (warningConflicts.isNotEmpty()) inlPlural("hookcheck_conflict_summary_concurrent_suffix", warningConflicts.size) else ""
                warningConflicts.isNotEmpty() -> Tx.plural("hookcheck_conflict_summary_warning", warningConflicts.size)
                infoConflicts.isNotEmpty() -> Tx.plural("hookcheck_conflict_summary_info", infoConflicts.size)
                else -> tx("hookcheck_conflict_summary_clean")
            },
            detailText = if (conflictReport.isClean) {
                inl("hookcheck_conflict_detail_clean") +
                    if (conflictReport.scannedRootModules) inl("hookcheck_conflict_detail_scanned_root")
                    else inl("hookcheck_conflict_detail_scanned_no_root")
            } else {
                conflictReport.items.joinToString("\n") { item ->
                    "[${wrap(item.category.label)}] ${wrap(item.title)}: ${wrap(item.detail)}"
                }
            },
            suggestion = when {
                criticalConflicts.isNotEmpty() -> criticalConflicts.first().suggestion
                warningConflicts.isNotEmpty() -> warningConflicts.first().suggestion
                infoConflicts.isNotEmpty() -> infoConflicts.first().suggestion
                else -> null
            },
            optional = conflictLevel == HookDiagnosticLevel.PASSED,
            suggestionWhenPassed = infoConflicts.isNotEmpty(),
            consoleLines = buildList {
                if (conflictReport.isClean) {
                    add(
                        "${tk.PROPS}=${tk.NORMAL} | ${tk.THIRD_PARTY_MODULES}=${tk.NONE} | ${tk.ROOT_MODULE_SCAN}=" +
                            if (conflictReport.scannedRootModules) tk.SCANNED else tk.SKIPPED_NO_ROOT
                    )
                } else {
                    for (item in conflictReport.items) {
                        val tag = when (item.severity) {
                            ConflictSeverity.CRITICAL -> tk.SEV_CRITICAL
                            ConflictSeverity.WARNING -> tk.SEV_WARNING
                            ConflictSeverity.INFO -> tk.SEV_INFO
                        }
                        add("$tag[${wrap(item.category.label)}]: ${wrap(item.title)}")
                        add("${tk.NOTE}: ${wrap(item.detail)}")
                    }
                }
            },
        )
    )

    // 1. System Server 核心服务
    val sysLevel = when {
        runtimeStatus.binderAlive && runtimeStatus.greezeReady && greezeRegistered == true &&
            hasPositiveCoverage(coverage.sys) -> HookDiagnosticLevel.PASSED
        runtimeStatus.binderAlive -> HookDiagnosticLevel.WARNING
        else -> HookDiagnosticLevel.FAILED
    }
    val sysGapReason = when {
        !runtimeStatus.binderAlive -> "${tk.GAP}: " + inl("hookcheck_gap_sys_binder")
        !runtimeStatus.greezeReady -> "${tk.GAP}: " + inl("hookcheck_gap_sys_greeze_not_ready")
        greezeRegistered != true -> "${tk.GAP}: " + inl("hookcheck_gap_sys_greeze_unconfirmed", triFlag(greezeRegistered))
        !hasPositiveCoverage(coverage.sys) ->
            "${tk.GAP}: " + inl("hookcheck_gap_sys_ledger") + " (${formatWireBrief("sys", coverage.sys)})"
        else -> null
    }
    entries.add(
        HookDiagnosticEntry(
            id = "system_server",
            title = tx("hookcheck_sys_title"),
            targetClassOrMethod = "android / ActivityManagerService & GreezeManagerService",
            level = sysLevel,
            summaryText = when (sysLevel) {
                HookDiagnosticLevel.PASSED -> tx("hookcheck_sys_summary_passed")
                HookDiagnosticLevel.WARNING -> tx("hookcheck_sys_summary_warning")
                HookDiagnosticLevel.FAILED -> tx("hookcheck_sys_summary_failed")
            },
            detailText = when (sysLevel) {
                HookDiagnosticLevel.PASSED -> tx("hookcheck_sys_detail_passed")
                HookDiagnosticLevel.WARNING -> tx("hookcheck_sys_detail_warning")
                HookDiagnosticLevel.FAILED -> when {
                    frameworkState.isServiceConnected && !frameworkState.hasSystemScope ->
                        tx("hookcheck_sys_detail_failed_no_scope")
                    !frameworkState.isServiceConnected ->
                        tx("hookcheck_sys_detail_failed_no_service")
                    else ->
                        tx("hookcheck_sys_detail_failed_not_injected")
                }
            },
            suggestion = if (sysLevel == HookDiagnosticLevel.FAILED) {
                when {
                    frameworkState.isServiceConnected && !frameworkState.hasSystemScope ->
                        tx("hookcheck_sys_suggestion_grant_scope")
                    !frameworkState.isServiceConnected ->
                        tx("hookcheck_sys_suggestion_enable")
                    frameworkState.staleTargets.isNotEmpty() ->
                        tx("hookcheck_sys_suggestion_hot_reload")
                    else ->
                        tx("hookcheck_sys_suggestion_check_log")
                }
            } else null,
            consoleLines = buildList {
                add(
                    "Binder=${if (runtimeStatus.binderAlive) tk.ONLINE else tk.OFFLINE} | " +
                        "Greeze=${if (runtimeStatus.greezeReady) tk.READY else tk.NOT_READY} | " +
                        "Aurogon=${if (runtimeStatus.aurogonReady) tk.READY else tk.NOT_READY} | " +
                        "Doze=${if (runtimeStatus.dozeReady) tk.READY else tk.NOT_READY} | " +
                        "greezeReg=${triFlag(greezeRegistered)}"
                )
                if (sysGapReason != null) add(sysGapReason)
            },
        )
    )

    // 2. 电量与性能 PowerKeeper 策略
    //    目标子系统随 ROM 版本不同：OS3 起 millet 已移除，OS4 进一步移除 FrozenAppController / PowerCheckerController。
    val capMillet = coverage.capability(HookCoverage.CAP_MILLET)
    val capController = coverage.capability(HookCoverage.CAP_CONTROLLER)
    val capFrozenCtrl = coverage.capability(HookCoverage.CAP_FROZEN_CTRL)
    val capMigard = coverage.capability(HookCoverage.CAP_MIGARD)
    val policyRegistered = when {
        milletRegistered == true || controllerRegistered == true -> true
        milletRegistered == false && controllerRegistered == false -> false
        else -> null
    }
    val officialChainConfirmed = bothSidesReported && greezeRegistered == true &&
        policyRegistered == true && runtimeStatus.greezeReady && runtimeStatus.powerKeeperConnected
    val pkTarget = when {
        milletRegistered == true -> "com.miui.powerkeeper.millet.MilletPolicy & FreezeBinder"
        controllerRegistered == true && capFrozenCtrl == false ->
            "com.miui.powerkeeper.controller.KillProcessController & ActiveStateController"
        controllerRegistered == true ->
            "com.miui.powerkeeper.controller.FrozenAppController & KillProcessController"
        capMillet == true -> "com.miui.powerkeeper.millet.MilletPolicy & FreezeBinder"
        capMillet == false && capController == true && capFrozenCtrl == false ->
            "com.miui.powerkeeper.controller.KillProcessController & ActiveStateController"
        capMillet == false && capController == true ->
            "com.miui.powerkeeper.controller.KillProcessController & FrozenAppController"
        capMillet == false -> tx("hookcheck_pk_target_no_hooks")
        else -> tx("hookcheck_pk_target_caps_unreported")
    }
    val pkLevel = when {
        runtimeStatus.binderAlive && officialChainConfirmed -> HookDiagnosticLevel.PASSED
        runtimeStatus.powerKeeperConnected -> HookDiagnosticLevel.WARNING
        runtimeStatus.binderAlive -> HookDiagnosticLevel.WARNING
        else -> HookDiagnosticLevel.FAILED
    }
    val pkCapLine = "${tk.HANDSHAKE}=${if (runtimeStatus.powerKeeperConnected) tk.CONNECTED else tk.DISCONNECTED} | " +
        "${tk.CAPS}: millet=${triFlag(capMillet)} ctrl=${triFlag(capController)} frozenCtrl=${triFlag(capFrozenCtrl)} migard=${triFlag(capMigard)} | " +
        "${tk.REGISTRATION}: milletReg=${triFlag(milletRegistered)} ctrlReg=${triFlag(controllerRegistered)}"
    val pkGapLine = when {
        pkLevel == HookDiagnosticLevel.PASSED -> null
        !runtimeStatus.binderAlive -> "${tk.GAP}: " + inl("hookcheck_gap_pk_no_system_server")
        !runtimeStatus.powerKeeperConnected ->
            if (frameworkState.isServiceConnected && !frameworkState.hasPowerKeeperScope) {
                "${tk.GAP}: " + inl("hookcheck_gap_pk_scope")
            } else {
                "${tk.GAP}: " + inl("hookcheck_gap_pk_no_handshake")
            }
        !bothSidesReported ->
            "${tk.GAP}: " + inl(
                "hookcheck_gap_pk_ledgers",
                if (coverage.sys.hasData) "${coverage.sys.installed}/${coverage.sys.total}" else tx("hookcheck_value_not_reported"),
                if (coverage.pk.hasData) "${coverage.pk.installed}/${coverage.pk.total}" else tx("hookcheck_value_not_reported"),
            )
        greezeRegistered != true ->
            "${tk.GAP}: " + inl("hookcheck_gap_pk_greeze_unregistered", triFlag(greezeRegistered))
        policyRegistered == false -> buildString {
            append(tk.GAP).append(": ").append(inl("hookcheck_gap_pk_policy_unregistered"))
            if (coverage.pk.failed.isNotEmpty()) {
                append(" | ").append(tk.FAILED).append('=')
                    .append(coverage.pk.failed.joinToString(",") { describeHookId(it) })
            }
            val keyMissing = coverage.pk.unsupported.filter {
                it in setOf("P2", "P22_KILL_POLICY", "P23_FROZEN_DECISION", "P28_NO_RESTRICT", "P25_AUTO_KILL")
            }
            if (keyMissing.isNotEmpty()) {
                append(" | ").append(tk.HOST_MISSING).append('=').append(keyMissing.joinToString(","))
            }
        }
        else -> "${tk.GAP}: " + inl(
            "hookcheck_gap_pk_other",
            runtimeStatus.greezeReady.toString(),
            triFlag(policyRegistered),
        )
    }
    entries.add(
        HookDiagnosticEntry(
            id = "powerkeeper",
            title = tx("hookcheck_pk_title"),
            targetClassOrMethod = pkTarget,
            level = pkLevel,
            summaryText = when (pkLevel) {
                HookDiagnosticLevel.PASSED -> when {
                    milletRegistered == true -> tx("hookcheck_pk_summary_millet")
                    controllerRegistered == true && capFrozenCtrl == false -> tx("hookcheck_pk_summary_controller_os4")
                    controllerRegistered == true -> tx("hookcheck_pk_summary_controller")
                    else -> tx("hookcheck_pk_summary_official")
                }
                HookDiagnosticLevel.WARNING -> if (runtimeStatus.powerKeeperConnected) {
                    tx("hookcheck_pk_summary_handshake_unconfirmed")
                } else {
                    tx("hookcheck_pk_summary_waiting_handshake")
                }
                HookDiagnosticLevel.FAILED -> tx("hookcheck_pk_summary_not_connected")
            },
            detailText = when (pkLevel) {
                HookDiagnosticLevel.PASSED -> when {
                    milletRegistered == true -> tx("hookcheck_pk_detail_millet")
                    controllerRegistered == true && capFrozenCtrl == false -> tx("hookcheck_pk_detail_controller_os4")
                    controllerRegistered == true -> tx("hookcheck_pk_detail_controller")
                    else -> tx("hookcheck_pk_detail_official")
                }
                HookDiagnosticLevel.WARNING -> if (runtimeStatus.powerKeeperConnected) {
                    when {
                        !bothSidesReported -> tx("hookcheck_pk_detail_ledgers_incomplete")
                        greezeRegistered == false || policyRegistered == false ->
                            tx("hookcheck_pk_detail_hooks_unregistered")
                        else -> tx("hookcheck_pk_detail_chain_unconfirmed")
                    }
                } else if (frameworkState.isServiceConnected && !frameworkState.hasPowerKeeperScope) {
                    tx("hookcheck_pk_detail_no_scope")
                } else {
                    tx("hookcheck_pk_detail_no_callback")
                }
                HookDiagnosticLevel.FAILED -> tx("hookcheck_pk_detail_failed")
            },
            suggestion = when (pkLevel) {
                HookDiagnosticLevel.WARNING -> if (runtimeStatus.powerKeeperConnected) {
                    if (policyRegistered == false && coverage.pk.failed.isEmpty() && coverage.pk.unsupported.isNotEmpty()) {
                        tx("hookcheck_pk_suggestion_unadapted")
                    } else {
                        tx("hookcheck_pk_suggestion_recheck")
                    }
                } else if (frameworkState.isServiceConnected && !frameworkState.hasPowerKeeperScope) {
                    tx("hookcheck_pk_suggestion_grant_scope")
                } else {
                    tx("hookcheck_pk_suggestion_toggle_screen")
                }
                HookDiagnosticLevel.FAILED -> tx("hookcheck_pk_suggestion_check_scope")
                else -> null
            },
            consoleLines = buildList {
                add(pkCapLine)
                if (pkGapLine != null) add(pkGapLine)
            },
        )
    )

    // 3. Hook 安装点覆盖：两侧进程各自记账、汇总后展示真实数量
    entries.add(buildCoverageEntry(runtimeStatus))

    // 4. 小米 Greeze 墓碑驱动服务
    val greezeLevel = when {
        runtimeStatus.greezeReady && greezeRegistered == true && hasPositiveCoverage(coverage.sys) -> HookDiagnosticLevel.PASSED
        runtimeStatus.binderAlive -> HookDiagnosticLevel.WARNING
        else -> HookDiagnosticLevel.FAILED
    }
    entries.add(
        HookDiagnosticEntry(
            id = "greeze_service",
            title = tx("hookcheck_greeze_title"),
            targetClassOrMethod = "com.miui.server.greeze.GreezeManagerService",
            level = greezeLevel,
            summaryText = if (greezeLevel == HookDiagnosticLevel.PASSED) {
                tx("hookcheck_greeze_summary_passed")
            } else {
                tx("hookcheck_greeze_summary_unconfirmed")
            },
            detailText = if (greezeLevel == HookDiagnosticLevel.PASSED) {
                tx("hookcheck_greeze_detail_passed")
            } else {
                tx("hookcheck_greeze_detail_unconfirmed")
            },
        )
    )

    // 5. Aurogon 神隐模式监听
    val aurogonLevel = if (runtimeStatus.aurogonReady) {
        HookDiagnosticLevel.PASSED
    } else if (runtimeStatus.binderAlive) {
        HookDiagnosticLevel.WARNING
    } else {
        HookDiagnosticLevel.FAILED
    }
    entries.add(
        HookDiagnosticEntry(
            id = "aurogon_mode",
            title = tx("hookcheck_aurogon_title"),
            targetClassOrMethod = "com.miui.server.greeze.AurogonImmobulusMode",
            level = aurogonLevel,
            summaryText = if (aurogonLevel == HookDiagnosticLevel.PASSED) {
                tx("hookcheck_summary_ready")
            } else {
                tx("hookcheck_summary_pending_capture")
            },
            detailText = if (aurogonLevel == HookDiagnosticLevel.PASSED) {
                tx("hookcheck_aurogon_detail_passed")
            } else {
                tx("hookcheck_aurogon_detail_pending")
            },
        )
    )

    // 6. Doze 深度睡眠状态机与省电白名单
    val dozeLevel = if (runtimeStatus.dozeReady) {
        HookDiagnosticLevel.PASSED
    } else if (runtimeStatus.binderAlive) {
        HookDiagnosticLevel.WARNING
    } else {
        HookDiagnosticLevel.FAILED
    }
    val dozeObservation = runtimeStatus.hookCoverage.capability(HookCoverage.CAP_DOZE_OBS)
    val dozeMissing = runtimeStatus.hookCoverage.missingOf(RomCapabilities.DOZE_OBSERVATION_HOOKS)
    val dozeObservationText = when (dozeObservation) {
        true -> inl("hookcheck_doze_observation_complete")
        false -> inl("hookcheck_doze_observation_missing", dozeMissing.joinToString(", ") { describeHookId(it) })
        null -> inl("hookcheck_doze_observation_unreported")
    }
    val dozeSummary = when {
        dozeLevel != HookDiagnosticLevel.PASSED -> inl("hookcheck_summary_pending_capture")
        dozeObservation == false -> inlPlural("hookcheck_doze_summary_missing", dozeMissing.size)
        dozeObservation == true -> inl("hookcheck_doze_summary_complete")
        else -> inl("hookcheck_doze_summary_captured")
    }
    // 最近一次主动深睡的结果由 system_server 经运行状态事务带回，
    // 失败时直接在检查页展示原因，无需读取 /data/system/XMillet/log。
    val dozeFailureHint = runtimeStatus.dozeDiagnostics
        ?.takeIf { it.lastAttemptFailed }
        ?.let { diagnostics ->
            val detail = wrap(diagnostics.failureDetail.ifBlank { tx("hookcheck_doze_failure_rejected") })
            val age = diagnostics.failureAgeText(System.currentTimeMillis())
            if (age == null) detail else "$detail (${wrap(age)})"
        }
    // 仅在熄屏状态或存在阻塞约束时展示实时状态，亮屏且无阻塞时不追加提示。
    val liveDoze = runtimeStatus.liveDoze
    val liveDozeHint = liveDoze
        ?.takeIf { !it.screenOn || it.blockingConstraints > 0 }
        ?.summarySuffix()
    val liveDozeDetail = liveDoze?.let {
        buildString {
            append(inl("hookcheck_doze_live_prefix", it.stateName))
            if (it.forced) append(" · ").append(inl("hookcheck_doze_live_forced"))
            append(" · ").append(if (it.screenOn) inl("hookcheck_doze_live_screen_on") else inl("hookcheck_doze_live_screen_off"))
            append(" · ").append(if (it.charging) inl("hookcheck_doze_live_charging") else inl("hookcheck_doze_live_not_charging"))
            append(" · ").append(inl("hookcheck_doze_live_blocking", it.blockingConstraints))
            if (it.blockerNames.isNotEmpty()) append(" (").append(it.blockerNames.joinToString(", ")).append(")")
        }
    }
    val dozeSummaryText = buildList {
        add(dozeSummary)
        liveDozeHint?.let { add(wrap(it)) }
        if (dozeFailureHint != null) add(inl("hookcheck_doze_summary_last_failed"))
    }.joinToString(" · ")
    entries.add(
        HookDiagnosticEntry(
            id = "doze_controller",
            title = tx("hookcheck_doze_title"),
            targetClassOrMethod = "com.android.server.DeviceIdleController",
            level = dozeLevel,
            summaryText = dozeSummaryText,
            detailText = buildString {
                if (dozeLevel == HookDiagnosticLevel.PASSED) {
                    append(inl("hookcheck_doze_detail_captured")).append(dozeObservationText)
                    append(inl("hookcheck_doze_detail_disclaimer"))
                } else {
                    append(inl("hookcheck_doze_detail_pending"))
                }
                liveDozeDetail?.let { append(it) }
                if (dozeFailureHint != null) {
                    append(inl("hookcheck_doze_detail_last_failure_prefix")).append(dozeFailureHint)
                }
            },
            suggestion = when {
                dozeLevel != HookDiagnosticLevel.PASSED ->
                    tx("hookcheck_doze_suggestion_pending")
                dozeFailureHint != null ->
                    inl("hookcheck_doze_suggestion_failure_prefix") + dozeFailureHint +
                        inl("hookcheck_doze_suggestion_failure_suffix")
                liveDoze != null && liveDoze.blockingConstraints > 0 ->
                    inlPlural("hookcheck_doze_suggestion_blocking", liveDoze.blockingConstraints) +
                        if (liveDoze.blockerNames.isEmpty()) {
                            inl("hookcheck_doze_suggestion_blocking_unnamed")
                        } else {
                            inl("hookcheck_doze_suggestion_blocking_named", liveDoze.blockerNames.joinToString(", "))
                        }
                else -> null
            },
            suggestionWhenPassed = dozeFailureHint != null || (liveDoze?.blockingConstraints ?: 0) > 0,
        )
    )

    // 后端运行状态独立于模块 Hook 安装结果和启动加速冻结证据，始终是必要项。
    entries.add(
        HookDiagnosticEntry(
            id = "millet_backend",
            title = tx("hookcheck_backend_title"),
            targetClassOrMethod = tx("hookcheck_backend_target"),
            level = when (milletBackendState) {
                "READY" -> HookDiagnosticLevel.PASSED
                "DISABLED", "MONITORS_UNREADY" -> HookDiagnosticLevel.FAILED
                else -> HookDiagnosticLevel.WARNING
            },
            summaryText = when (milletBackendState) {
                "READY" -> tx("hookcheck_backend_summary_ready")
                "DISABLED" -> tx("hookcheck_backend_summary_disabled")
                "MONITORS_UNREADY" -> tx("hookcheck_backend_summary_monitors_unready")
                else -> tx("hookcheck_backend_summary_unconfirmed")
            },
            detailText = tx("hookcheck_backend_detail"),
            suggestion = when (milletBackendState) {
                "DISABLED" -> if (
                    milletBackendDetail.contains("milletEnable=false") &&
                    milletBackendDetail.contains("powerMillet=true")
                ) {
                    tx("hookcheck_backend_suggestion_kernel")
                } else {
                    tx("hookcheck_backend_suggestion_enable")
                }
                "MONITORS_UNREADY" -> tx("hookcheck_backend_suggestion_monitors")
                else -> null
            },
            consoleLines = buildList {
                add("${tk.BACKEND_STATE}=$milletBackendState")
                if (milletBackendDetail.isNotBlank()) add("${tk.BACKEND_DETAIL}=$milletBackendDetail")
            },
        )
    )

    // 7. 内核证据须由检测器关联官方记账中的同一应用 PID；类型字段与注册结果不能替代证据。
    val confirmedKernelFreezer = kernelEvidenceConfirmed && when (kernelFreezer) {
        RootHelper.KernelFreezer.CGROUP_V2 -> kernelEvidenceSource in setOf("CGROUP_V2_FROZEN", "WCHAN_V2")
        RootHelper.KernelFreezer.CGROUP_V1 -> kernelEvidenceSource in setOf("CGROUP_V1_FROZEN", "WCHAN_V1")
        else -> false
    }
    val cgroupLevel = if (confirmedKernelFreezer) HookDiagnosticLevel.PASSED else HookDiagnosticLevel.WARNING
    entries.add(
        HookDiagnosticEntry(
            id = "kernel_freezer",
            title = tx("hookcheck_kernel_title"),
            targetClassOrMethod = when (kernelFreezer) {
                RootHelper.KernelFreezer.CGROUP_V2 -> "cgroup.events:frozen / do_freezer_trap"
                RootHelper.KernelFreezer.CGROUP_V1 -> "freezer.state:FROZEN / __refrigerator"
                else -> tx("hookcheck_kernel_target_generic")
            },
            level = cgroupLevel,
            summaryText = when {
                confirmedKernelFreezer -> tx("hookcheck_kernel_summary_confirmed", kernelEvidenceSource)
                kernelFreezer == RootHelper.KernelFreezer.NONE -> tx("hookcheck_kernel_summary_no_interface")
                else -> tx("hookcheck_kernel_summary_unconfirmed")
            },
            detailText = when {
                confirmedKernelFreezer -> tx("hookcheck_kernel_detail_confirmed", kernelEvidenceSource)
                kernelFreezer == RootHelper.KernelFreezer.NONE -> tx("hookcheck_kernel_detail_no_interface")
                else -> tx("hookcheck_kernel_detail_unconfirmed")
            },
            suggestion = if (confirmedKernelFreezer) null else tx("hookcheck_kernel_suggestion"),
            consoleLines = listOf("${tk.INTERFACE}=${kernelFreezer.name} | ${tk.EVIDENCE_SOURCE}=$kernelEvidenceSource | ${tk.CONFIRMED}=$confirmedKernelFreezer"),
        )
    )

    // 8. 当前墓碑冻结 UID 监测
    val frozenCount = runtimeStatus.frozenUids.distinct().size
    val cloudSummary = runtimeStatus.cloudLists?.let {
        "${tk.CLOUD_LISTS}=${it.dozeWhiteList.size}/${it.frozenNewWhiteList.size}/${it.launchRestrict.size}"
    } ?: "${tk.CLOUD_LISTS}=${tk.NOT_REPORTED}"
    entries.add(
        HookDiagnosticEntry(
            id = "frozen_monitor",
            title = tx("hookcheck_frozen_title"),
            targetClassOrMethod = "GreezeManagerService#getFrozenUids",
            level = if (runtimeStatus.greezeReady) HookDiagnosticLevel.PASSED else HookDiagnosticLevel.WARNING,
            summaryText = Tx.plural("hookcheck_frozen_summary", frozenCount),
            detailText = if (frozenCount > 0) {
                Tx.plural("hookcheck_frozen_detail_some", frozenCount)
            } else {
                tx("hookcheck_frozen_detail_empty")
            },
            consoleLines = listOf("${tk.LEDGER_UIDS}=$frozenCount | $cloudSummary"),
        )
    )

    return entries
}

private fun hasPositiveCoverage(wire: HookInstallRegistry.Wire): Boolean {
    val uninstalled = wire.unsupported + wire.gated + wire.failed
    return wire.hasData && wire.installed > 0 && wire.total >= wire.installed &&
        uninstalled.size == uninstalled.toSet().size &&
        wire.installed.toLong() + uninstalled.size == wire.total.toLong()
}

/**
 * 生成「Hook 安装点覆盖」条目。
 *
 * 数量来自两侧进程的真实账本（[io.github.univers629.millet.core.HookInstallRegistry]），
 * 而不是写死的常量。要求模块与 App 都较新才会两者齐备：缺数据时显示「未上报」，
 * 不把 0 当作结果。
 */
private fun buildCoverageEntry(
    runtimeStatus: PowerKeeperBinderClient.RuntimeStatusSnapshot
): HookDiagnosticEntry {
    val tk = HookCheckTokens
    val coverage = runtimeStatus.hookCoverage
    if (!coverage.hasData) {
        return HookDiagnosticEntry(
            id = "hook_coverage",
            title = tx("hookcheck_coverage_title"),
            targetClassOrMethod = "HookInstallRegistry (system_server + powerkeeper)",
            level = HookDiagnosticLevel.WARNING,
            summaryText = tx("hookcheck_value_not_reported"),
            detailText = tx("hookcheck_coverage_detail_no_data"),
            suggestion = tx("hookcheck_coverage_suggestion_no_data"),
        )
    }

    val total = coverage.totalCount
    val installed = coverage.installedCount
    val failed = coverage.failedIds
    val bothSidesReported = hasPositiveCoverage(coverage.sys) && hasPositiveCoverage(coverage.pk)
    val level = if (bothSidesReported && failed.isEmpty()) HookDiagnosticLevel.PASSED else HookDiagnosticLevel.WARNING

    val detail = buildString {
        append(
            inl(
                "hookcheck_coverage_detail_sys",
                if (coverage.sys.hasData) "${coverage.sys.installed}/${coverage.sys.total}" else tx("hookcheck_value_not_reported"),
            )
        )
        append(
            inl(
                "hookcheck_coverage_detail_pk",
                if (coverage.pk.hasData) "${coverage.pk.installed}/${coverage.pk.total}" else tx("hookcheck_value_not_reported"),
            )
        )
        val unsupported = coverage.unsupportedIds
        if (unsupported.isNotEmpty()) {
            append(inl("hookcheck_coverage_detail_unsupported", unsupported.joinToString(", ") { describeHookId(it) }))
        }
        val gated = coverage.gatedIds
        if (gated.isNotEmpty()) {
            append(inl("hookcheck_coverage_detail_gated", gated.joinToString(", ") { describeHookId(it) }))
        }
        if (failed.isNotEmpty()) {
            append(inl("hookcheck_coverage_detail_failed", failed.joinToString(", ") { describeHookId(it) }))
        }
        if (bothSidesReported && installed == total && unsupported.isEmpty() && gated.isEmpty() && failed.isEmpty()) {
            append(inl("hookcheck_coverage_detail_all_registered"))
        }
        if (!bothSidesReported) {
            append(inl("hookcheck_coverage_detail_incomplete"))
        }
    }

    val coverageLines = buildList {
        add(formatWireBrief(tk.SYS_SIDE, coverage.sys))
        add(formatWireBrief(tk.PK_SIDE, coverage.pk))
        if (failed.isNotEmpty()) {
            add("${tk.FAILED_TARGETS}: " + failed.joinToString(", ") { describeHookId(it) })
        }
    }

    return HookDiagnosticEntry(
        id = "hook_coverage",
        title = tx("hookcheck_coverage_title"),
        targetClassOrMethod = "HookInstallRegistry (system_server + powerkeeper)",
        level = level,
        summaryText = tx("hookcheck_coverage_summary", installed, total),
        detailText = detail,
        suggestion = when {
            failed.isNotEmpty() -> tx("hookcheck_coverage_suggestion_failed", failed.joinToString(", ") { describeHookId(it) })
            !bothSidesReported -> tx("hookcheck_coverage_suggestion_incomplete")
            else -> null
        },
        consoleLines = coverageLines,
    )
}

@Composable
internal fun OverallStatusHeader(
    level: HookDiagnosticLevel,
    passedCount: Int,
    totalCount: Int,
    modifier: Modifier = Modifier,
) {
    val dark = isInDarkTheme()
    val containerColor = when (level) {
        HookDiagnosticLevel.PASSED -> if (dark) Color(0xFF1B3B24) else Color(0xFFE4F8E9)
        HookDiagnosticLevel.WARNING -> if (dark) Color(0xFF3E2F1B) else Color(0xFFFFF2DC)
        HookDiagnosticLevel.FAILED -> if (dark) Color(0xFF381515) else Color(0xFFFDE4E4)
    }

    val iconColor = when (level) {
        HookDiagnosticLevel.PASSED -> Color(0xFF34C759)
        HookDiagnosticLevel.WARNING -> Color(0xFFFF9500)
        HookDiagnosticLevel.FAILED -> Color(0xFFFF3B30)
    }

    // 浅色模式下深色卡片会显得突兀，正文改用与底色配套的深色调。
    val titleColor = if (dark) {
        Color.White
    } else {
        when (level) {
            HookDiagnosticLevel.PASSED -> Color(0xFF164A29)
            HookDiagnosticLevel.WARNING -> Color(0xFF7A4A00)
            HookDiagnosticLevel.FAILED -> Color(0xFF8C1D18)
        }
    }
    val subtitleColor = titleColor.copy(alpha = 0.75f)

    val titleText = when (level) {
        HookDiagnosticLevel.PASSED -> stringResource(R.string.hookcheck_overall_title_passed)
        HookDiagnosticLevel.WARNING -> stringResource(R.string.hookcheck_overall_title_warning)
        HookDiagnosticLevel.FAILED -> stringResource(R.string.hookcheck_overall_title_failed)
    }

    val tagText = when (level) {
        HookDiagnosticLevel.PASSED -> stringResource(R.string.hookcheck_overall_tag_passed)
        HookDiagnosticLevel.WARNING -> stringResource(R.string.hookcheck_overall_tag_warning)
        HookDiagnosticLevel.FAILED -> stringResource(R.string.hookcheck_overall_tag_failed)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(containerColor)
            .border(1.dp, iconColor.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = rememberSymbolPainter(
                    when (level) {
                        HookDiagnosticLevel.PASSED -> MiuixIcons.Symbol.Ok
                        HookDiagnosticLevel.WARNING -> MiuixIcons.Symbol.Error1
                        HookDiagnosticLevel.FAILED -> MiuixIcons.Symbol.Close2
                    },
                ),
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(32.dp)
            )

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = titleText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    StatusTagMiuix(
                        label = tagText,
                        backgroundColor = iconColor.copy(alpha = 0.25f),
                        contentColor = iconColor
                    )
                }

                Spacer(Modifier.height(2.dp))

                Text(
                    text = stringResource(R.string.hookcheck_overall_subtitle, totalCount, passedCount),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
