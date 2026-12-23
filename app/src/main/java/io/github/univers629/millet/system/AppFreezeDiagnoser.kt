package io.github.univers629.millet.system

import android.os.BatteryManager
import android.os.SystemClock
import io.github.univers629.millet.core.ActiveImeTracker
import io.github.univers629.millet.core.AppFreezeDiagnosisCodec
import io.github.univers629.millet.core.AppFreezeDiagnosisItem
import io.github.univers629.millet.core.AppFreezeDiagnosisReport
import io.github.univers629.millet.core.AppGateContext
import io.github.univers629.millet.core.AppUidUtils
import io.github.univers629.millet.core.DiagnosisSeverity
import io.github.univers629.millet.core.GateDecision
import io.github.univers629.millet.core.GateReason
import io.github.univers629.millet.core.PrefReader
import io.github.univers629.millet.core.ServiceRoleProtection
import io.github.univers629.millet.core.Tx
import io.github.univers629.millet.core.XReflect
import io.github.univers629.millet.ipc.SystemBinderService

/**
 * system_server 侧单应用「为什么未冻结」按需实时诊断器。
 *
 * 仅在用户在「应用策略配置」页点击未冻结应用的雪花诊断按钮时通过 `TX_DIAGNOSE_APP_FREEZE` 触发，
 * 全程只读系统与模块内存状态，绝不主动冻结/解冻、绝不修改系统配置、绝不阻塞平台锁。
 */
object AppFreezeDiagnoser {

    private const val CLASS_GREEZE_SERVICE_UTILS = "com.miui.server.greeze.GreezeServiceUtils"
    private const val CLASS_LIST_APPS_MANAGER = "com.miui.server.greeze.power.ListAppsManager"

    fun diagnose(uid: Int, packageName: String): AppFreezeDiagnosisReport {
        val blockingPackages = SystemState.getPackagesForUidBlocking(uid)
        val pkg = packageName.trim().ifEmpty { blockingPackages.firstOrNull() ?: SystemState.getPackageNameForUid(uid).orEmpty() }
        val allPackages = when {
            blockingPackages.isEmpty() -> if (pkg.isEmpty()) emptyList() else listOf(pkg)
            pkg.isEmpty() || pkg in blockingPackages -> blockingPackages
            else -> buildList(blockingPackages.size + 1) {
                add(pkg)
                addAll(blockingPackages)
            }
        }
        val greezeReady = SystemState.isGreezeReady && SystemState.greezeService != null
        val uidFrozen = greezeReady && SystemState.isUidFrozen(uid)
        val prefs = PrefReader.systemPrefs
        val items = ArrayList<AppFreezeDiagnosisItem>()

        // 0. 底层服务状态
        if (!greezeReady) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "greeze_unready",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_greeze_unready_title"),
                    detail = Tx.of("diag_greeze_unready_detail"),
                    suggestion = Tx.of("diag_greeze_unready_suggestion"),
                )
            )
            return AppFreezeDiagnosisReport(
                uid = uid,
                packageName = pkg,
                greezeReady = false,
                uidInGreezeFrozen = false,
                items = items,
            )
        }

        // 1. 若 Greeze 记账已冻结，但进程快照仍显示运行中/未确认（如部分子进程未冻或快照滞后）
        if (uidFrozen) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "greeze_frozen_mismatch",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_frozen_mismatch_title"),
                    detail = Tx.of("diag_frozen_mismatch_detail"),
                    suggestion = Tx.of("diag_frozen_mismatch_suggestion"),
                )
            )
        }

        // 2. 双开应用未开启双开冻结开关
        val isDualApp = AppUidUtils.isDualAppUid(uid)
        if (isDualApp && !prefs.freezeDualApp) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "dual_app_disabled",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_dual_app_disabled_title"),
                    detail = Tx.of("diag_dual_app_disabled_detail"),
                    suggestion = Tx.of("diag_dual_app_disabled_suggestion"),
                )
            )
        }

        // 3. 模块自身冻结闸门（白名单 / 内置保护 / 默认输入法 / 无障碍 / 活跃前台服务保护）
        // 诊断运行在 Binder 线程，不在平台锁内：使用同步角色读取与严格前景判断，
        // 绝不复用钩子热路径的「缓存过期按可能在前台/未知角色保守阻断」兜底，防止诊断结果抖动。
        val liveForeground = SystemState.isUidGreezeForegroundForThaw(uid) ||
            probeIsAppShowOnWindows(uid) == true ||
            allPackages.any { ForegroundState.isForeground(it) == true }
        val liveCodecSnapshot = HardwareCodecGuard.probeLiveSnapshotForUid(uid)
        val hasLowLatencyCodec = liveCodecSnapshot?.hasLowLatencyCodec == true
        val gateCtx = AppGateContext(
            uid = uid,
            packageName = pkg,
            packageNames = allPackages,
            isGreezeReady = true,
            isUidFrozen = { uidFrozen },
            isCurrentlyForeground = { liveForeground },
            serviceRoleProvider = {
                var resolved = ServiceRoleProtection.NONE
                for (candidate in allPackages) {
                    val role = ActiveImeTracker.resolveServiceRoleProtectionSync(SystemState.systemContext, candidate, uid)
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
                OnDemandDownloadShield.isProtectionActiveReadOnly(uid)
            },
            hasActiveLowLatencyCodec = { hasLowLatencyCodec },
            isForegroundBinderBound = { SystemState.isForegroundBinderBound(uid) },
            isWidgetApp = { allPackages.any { SystemState.isWidgetApp(uid, it) } },
        )
        val gateReason = GateDecision.decideFreeze(gateCtx, prefs, checkFgs = true)
        if (gateReason.blocksFreeze && gateReason != GateReason.UNKNOWN_SERVICE_ROLES) {
            val suggestion = when (gateReason) {
                GateReason.WHITE_LIST -> Tx.of("diag_gate_suggestion_white_list")
                GateReason.FOREGROUND_SERVICE -> Tx.of("diag_gate_suggestion_foreground_service")
                GateReason.ACTIVE_LOW_LATENCY_CODEC -> Tx.of("diag_gate_suggestion_low_latency_codec")
                GateReason.ACTIVE_NETWORK_TRANSFER -> Tx.of("diag_gate_suggestion_network_transfer")
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> Tx.of("diag_gate_suggestion_autofill_session")
                GateReason.DEFAULT_IME, GateReason.ACCESSIBILITY_SERVICE, GateReason.BUILTIN_PROTECT ->
                    Tx.of("diag_gate_suggestion_core_protect")
                else -> null
            }
            val detail = when (gateReason) {
                GateReason.ACTIVE_LOW_LATENCY_CODEC -> {
                    if (liveCodecSnapshot != null) {
                        val codecList = liveCodecSnapshot.lowLatencyCodecs.joinToString(", ")
                        Tx.of("diag_gate_detail_low_latency_codec", codecList)
                    } else {
                        Tx.of("diag_gate_detail_intercepted", gateReason.labelTx)
                    }
                }
                GateReason.ACTIVE_NETWORK_TRANSFER -> Tx.of("diag_gate_detail_network_transfer")
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> Tx.of("diag_gate_detail_autofill_session")
                else -> Tx.of("diag_gate_detail_intercepted", gateReason.labelTx)
            }
            val severity = when (gateReason) {
                GateReason.ACTIVE_LOW_LATENCY_CODEC,
                GateReason.ACTIVE_NETWORK_TRANSFER,
                GateReason.AUTOFILL_CREDENTIAL_SESSION -> DiagnosisSeverity.ACTIVE
                else -> DiagnosisSeverity.BLOCKER
            }
            items.add(
                AppFreezeDiagnosisItem(
                    code = "module_gate_${gateReason.key}",
                    severity = severity,
                    title = Tx.of("diag_gate_title", gateReason.labelTx),
                    detail = detail,
                    suggestion = suggestion,
                )
            )
        }

        // 4. 系统省电「无限制 (MILLET_NO_RESTRICT_APP)」
        val inForceFreeze = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, allPackages, uid)
        val inNoRestrict = allPackages.any { SystemBinderService.isPackageInNoRestrictSnapshot(it) }
        if (inNoRestrict) {
            if (inForceFreeze) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "no_restrict_bypassed",
                        severity = DiagnosisSeverity.INFO,
                        title = Tx.of("diag_no_restrict_bypassed_title"),
                        detail = Tx.of("diag_no_restrict_bypassed_detail"),
                    )
                )
            } else {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "no_restrict_app",
                        severity = DiagnosisSeverity.BLOCKER,
                        title = Tx.of("diag_no_restrict_title"),
                        detail = Tx.of("diag_no_restrict_detail"),
                        suggestion = Tx.of("diag_no_restrict_suggestion"),
                    )
                )
            }
        }

        // 5. 官方云墓碑白名单 / 系统免冻白名单（只读反射，覆盖共享 UID 同组包，不存在时静默跳过）
        if (allPackages.isNotEmpty()) {
            val cloudWhite = allPackages.any { candidate ->
                probeListAppsStaticSetContains(
                    fieldNames = LIST_APPS_CLOUD_FIELDS,
                    fallbackGetter = null,
                    pkg = candidate,
                ) == true
            }
            if (cloudWhite) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "official_cloud_white",
                        severity = DiagnosisSeverity.BLOCKER,
                        title = Tx.of("diag_cloud_white_title"),
                        detail = Tx.of("diag_cloud_white_detail"),
                        suggestion = if (prefs.blockCloudFrozenWhitelist) {
                            Tx.of("diag_cloud_white_suggestion_blocked")
                        } else {
                            Tx.of("diag_cloud_white_suggestion")
                        },
                    )
                )
            }
            val officialWhite = allPackages.any { candidate ->
                probeListAppsStaticSetContains(
                    fieldNames = LIST_APPS_DATA_WHITE_FIELDS,
                    fallbackGetter = "getUseDataWhiteList",
                    pkg = candidate,
                ) == true
            }
            val overriddenByS44 = !isDualApp && inForceFreeze && !gateReason.blocksFreeze
            if (officialWhite && gateReason != GateReason.WHITE_LIST && !overriddenByS44) {
                items.add(
                    AppFreezeDiagnosisItem(
                        code = "official_system_white",
                        severity = DiagnosisSeverity.BLOCKER,
                        title = Tx.of("diag_system_white_title"),
                        detail = Tx.of("diag_system_white_detail"),
                    )
                )
            }
        }

        // 6. 实时运行态活跃信号（前台可见 / FGS / 音频 / 定位 / 特殊系统角色 / 充电）
        if (liveForeground) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_foreground",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_foreground_title"),
                    detail = Tx.of("diag_active_foreground_detail"),
                )
            )
        }
        val hasFgs = gateCtx.hasForegroundService()
        if (hasFgs && gateReason != GateReason.FOREGROUND_SERVICE) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_fgs",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_fgs_title"),
                    detail = Tx.of("diag_active_fgs_detail"),
                    suggestion = if (!inForceFreeze) Tx.of("diag_active_fgs_suggestion") else null,
                )
            )
        }
        if (probeGreezeAudioActive(uid) == true) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_audio",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_audio_title"),
                    detail = Tx.of("diag_active_audio_detail"),
                )
            )
        }
        if (probeGreezeServiceUtilBoolean("isUidGpsActive", uid) == true) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_gps",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_gps_title"),
                    detail = Tx.of("diag_active_gps_detail"),
                )
            )
        }
        if (SystemState.isUseDynamicIsLand(uid)) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_dynamic_island",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_active_dynamic_island_title"),
                    detail = Tx.of("diag_active_dynamic_island_detail"),
                )
            )
        }
        if (hasLowLatencyCodec && gateReason != GateReason.ACTIVE_LOW_LATENCY_CODEC) {
            val codecList = liveCodecSnapshot.lowLatencyCodecs.joinToString(", ")
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_low_latency_codec",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_low_latency_codec_title"),
                    detail = Tx.of("diag_low_latency_codec_detail", codecList),
                    suggestion = Tx.of("diag_low_latency_codec_suggestion"),
                )
            )
        } else if (liveCodecSnapshot != null && liveCodecSnapshot.hwVideoCodecs.isNotEmpty()) {
            val codecList = liveCodecSnapshot.hwVideoCodecs.joinToString(", ")
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_hw_video_codec",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_hw_video_codec_title"),
                    detail = Tx.of("diag_hw_video_codec_detail", codecList),
                )
            )
        }
        val activeSensors = FrozenSensorController.activeSensorCount(uid)
        if (FrozenSensorController.isControlledByModule(uid)) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "sensor_freeze_linked",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_sensor_linked_title"),
                    detail = Tx.of("diag_sensor_linked_detail"),
                )
            )
        } else if (activeSensors > 0) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_hardware_sensors",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.plural("diag_active_sensors_title", activeSensors),
                    detail = Tx.of("diag_active_sensors_detail"),
                )
            )
        }
        if (gateCtx.isActiveLiveWallpaper()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "role_live_wallpaper",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = Tx.of("diag_role_live_wallpaper_title"),
                    detail = Tx.of("diag_role_live_wallpaper_detail"),
                )
            )
        }
        if (gateCtx.isActiveAutofillService()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "role_autofill",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_role_autofill_title"),
                    detail = Tx.of("diag_role_autofill_detail"),
                )
            )
        }
        if (gateCtx.isForegroundBinderBound()) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "active_fg_binder",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_fg_binder_title"),
                    detail = Tx.of("diag_fg_binder_detail"),
                )
            )
        }
        if (isDeviceCharging() && !prefs.disableCharge) {
            items.add(
                AppFreezeDiagnosisItem(
                    code = "device_charging",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_charging_title"),
                    detail = Tx.of("diag_charging_detail"),
                    suggestion = Tx.of("diag_charging_suggestion"),
                )
            )
        }

        // 7. 读取最近一次官方拒冻记录（优先模块被动缓存，其次官方 AurogonAppInfo.mCheckReason）
        val tracked = FreezeRejectionTracker.get(uid)
        val aurogonReason = probeAurogonCheckReason(uid)
        val rawReason: String
        val reasonSource: String
        val reasonAgeMs: Long
        if (tracked != null) {
            rawReason = tracked.reason
            reasonSource = tracked.source
            reasonAgeMs = (SystemClock.elapsedRealtime() - tracked.elapsedRealtimeMs).coerceAtLeast(0L)
        } else if (!aurogonReason.isNullOrBlank()) {
            rawReason = aurogonReason
            reasonSource = "AurogonAppInfo"
            reasonAgeMs = -1L
        } else {
            rawReason = ""
            reasonSource = ""
            reasonAgeMs = -1L
        }

        if (rawReason.isNotBlank() && !rawReason.equals("freeze_able", ignoreCase = true)) {
            // ageText 本身是 Tx 编码串：只能作为一层嵌套参数，因此按「来源 / 时间」组合选择扁平资源键，
            // 不再把它拼进中间字符串后二次嵌套。
            val ageText = AppFreezeDiagnosisCodec.formatAge(reasonAgeMs)
            val hasSource = reasonSource.isNotEmpty()
            val hasAge = ageText.isNotEmpty()
            fun withSuffix(baseKey: String, head: String): String = when {
                hasSource && hasAge -> Tx.of("${baseKey}_source_age", head, reasonSource, ageText)
                hasSource -> Tx.of("${baseKey}_source", head, reasonSource)
                hasAge -> Tx.of("${baseKey}_age", head, ageText)
                else -> Tx.of(baseKey, head)
            }
            if (reasonSource == "ModuleGate") {
                val matchedGate = GateReason.entries.firstOrNull {
                    it.key.equals(rawReason, ignoreCase = true) || it.label == rawReason
                }
                val dedupCode = matchedGate?.let { "module_gate_${it.key}" }
                if (dedupCode == null || items.none { it.code == dedupCode }) {
                    val label = matchedGate?.labelTx ?: rawReason
                    val fullDetail = withSuffix("diag_recent_gate_detail", label)
                    items.add(
                        0,
                        AppFreezeDiagnosisItem(
                            code = "recent_module_gate_${(matchedGate?.key ?: rawReason).lowercase()}",
                            severity = DiagnosisSeverity.ACTIVE,
                            title = Tx.of("diag_recent_gate_title", label),
                            detail = fullDetail,
                        )
                    )
                }
            } else {
                val (title, detail, severity) = AppFreezeDiagnosisCodec.translateOfficialReason(rawReason)
                val fullDetail = if (hasSource || hasAge) withSuffix("diag_detail", detail) else detail
                // 若与上方已检出的完全同类硬原因不重复，则前置展示官方一手原因
                if (items.none { isEquivalentReason(it.code, rawReason) }) {
                    items.add(
                        0,
                        AppFreezeDiagnosisItem(
                            code = "official_reason_${rawReason.lowercase()}",
                            severity = severity,
                            title = Tx.of("diag_recent_official_title", title),
                            detail = fullDetail,
                        )
                    )
                }
            }
        }

        // 8. 无明确阻断/活跃项时的解释（刚切后台、处于亮屏/息屏延迟冷却期）
        if (items.none { it.severity != DiagnosisSeverity.INFO }) {
            items.add(
                0,
                AppFreezeDiagnosisItem(
                    code = "waiting_schedule",
                    severity = DiagnosisSeverity.INFO,
                    title = Tx.of("diag_waiting_schedule_title"),
                    detail = Tx.of("diag_waiting_schedule_detail"),
                )
            )
        }

        return AppFreezeDiagnosisReport(
            uid = uid,
            packageName = pkg,
            greezeReady = true,
            uidInGreezeFrozen = uidFrozen,
            lastOfficialReasonRaw = rawReason,
            lastOfficialReasonSource = reasonSource,
            lastOfficialReasonAgeMs = reasonAgeMs,
            items = items,
        )
    }

    private fun isEquivalentReason(itemCode: String, rawOfficial: String): Boolean {
        val norm = rawOfficial.trim().lowercase()
        return when {
            itemCode in setOf("no_restrict_app", "no_restrict_bypassed") && norm == "no_restrict_app" -> true
            itemCode == "official_cloud_white" && norm == "cloudwhite" -> true
            itemCode == "official_system_white" && norm == "whiteapp" -> true
            itemCode == "active_audio" && norm in setOf("active audio", "audio_app") -> true
            itemCode == "active_gps" && norm in setOf("active gps", "gps_app") -> true
            itemCode == "active_foreground" && norm in setOf("visible_app", "top_app") -> true
            itemCode == "active_fgs" && norm in setOf("fgservice", "foreground_service_app", "fgservice_sys", "sys_fgservice") -> true
            itemCode == "active_dynamic_island" && norm == "dynamic_island" -> true
            else -> false
        }
    }

    private fun probeAurogonCheckReason(uid: Int): String? {
        val aurogon = SystemState.aurogonService ?: return null
        return runCatching {
            val appInfo = XReflect.callMethod(aurogon, "getAurogonAppInfo", uid) ?: return@runCatching null
            (XReflect.findFieldOrNull(appInfo.javaClass, "mCheckReason")?.get(appInfo) as? String)
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: (runCatching { XReflect.callMethod(appInfo, "getCheckReason") as? String }.getOrNull())
                    ?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private val LIST_APPS_CLOUD_FIELDS = listOf("USE_CLOUD_WHITE_LIST", "mCloudWhiteList")
    private val LIST_APPS_DATA_WHITE_FIELDS = listOf("USE_DATA_WHITE_LIST", "mUseDataWhiteList")

    /**
     * 音频活跃探测：OS3/OS4 优先调用 `GreezeServiceUtils.isUidAudioActive(uid)`，
     * MIUI 14 / OS1 / OS2 回退至全版本通用的 `GreezeServiceUtils.getAudioUid()` 集合。
     */
    private fun probeGreezeAudioActive(uid: Int): Boolean? {
        probeGreezeServiceUtilBoolean("isUidAudioActive", uid)?.let { return it }
        val loader = SystemState.greezeService?.javaClass?.classLoader ?: return null
        val clazz = XReflect.findClassIfExists(CLASS_GREEZE_SERVICE_UTILS, loader) ?: return null
        return runCatching {
            val method = clazz.getDeclaredMethod("getAudioUid")
            method.isAccessible = true
            val uids = method.invoke(null) as? Collection<*> ?: return@runCatching null
            uid in uids
        }.getOrNull()
    }

    private fun probeGreezeServiceUtilBoolean(methodName: String, uid: Int): Boolean? {
        val loader = SystemState.greezeService?.javaClass?.classLoader ?: return null
        val clazz = XReflect.findClassIfExists(CLASS_GREEZE_SERVICE_UTILS, loader) ?: return null
        return runCatching {
            val m = clazz.getDeclaredMethod(methodName, Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(null, uid) as? Boolean
        }.getOrNull()
    }

    private fun probeIsAppShowOnWindows(uid: Int): Boolean? {
        val greeze = SystemState.greezeService ?: return null
        return runCatching {
            XReflect.callMethod(greeze, "isAppShowOnWindows", uid) as? Boolean
        }.getOrNull()
    }

    /**
     * 读取 OS3/OS4 `ListAppsManager` 的静态白名单集合（OS3 为 `mCloudWhiteList` / `mUseDataWhiteList`，
     * OS4 为 `USE_CLOUD_WHITE_LIST` / `USE_DATA_WHITE_LIST`），避免依赖不存在的单例字段。
     */
    private fun probeListAppsStaticSetContains(
        fieldNames: List<String>,
        fallbackGetter: String?,
        pkg: String,
    ): Boolean? {
        val greeze = SystemState.greezeService ?: return null
        val loader = greeze.javaClass.classLoader ?: return null
        val clazz = XReflect.findClassIfExists(CLASS_LIST_APPS_MANAGER, loader) ?: return null
        for (fieldName in fieldNames) {
            val field = XReflect.findFieldOrNull(clazz, fieldName) ?: continue
            val set = runCatching { field.get(null) as? Collection<*> }.getOrNull() ?: continue
            return pkg in set
        }
        if (fallbackGetter != null) {
            val set = runCatching {
                val method = clazz.getDeclaredMethod(fallbackGetter)
                method.isAccessible = true
                method.invoke(null) as? Collection<*>
            }.getOrNull()
            if (set != null) return pkg in set
        }
        return null
    }

    private fun isDeviceCharging(): Boolean {
        val ctx = SystemState.systemContext ?: return false
        return runCatching {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            bm?.isCharging == true
        }.getOrDefault(false)
    }
}
