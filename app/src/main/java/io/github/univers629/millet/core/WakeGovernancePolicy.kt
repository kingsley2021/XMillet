package io.github.univers629.millet.core

/**
 * 无效唤醒源头治理纯 JVM 策略。
 *
 * 严格遵循 XMillet 定位：作为小米官方 Millet / Greeze 的源头减噪增强层，
 * 不接管核心冻结执行，所有策略开关默认关闭（零破坏性升级），并对消息推送、闹钟、
 * 前台服务与系统关键通道施加硬性豁免。
 */
object BroadcastGovernancePolicy {

    /** 核心网络切换广播：消息应用在严格模式下仍放行，避免断网重连延迟。 */
    private val CORE_NETWORK_ACTIONS: Set<String> = setOf(
        "android.net.conn.CONNECTIVITY_CHANGE",
        "android.net.wifi.STATE_CHANGE",
        "android.net.wifi.WIFI_STATE_CHANGED",
        "android.net.conn.INET_CONDITION_ACTION",
        "android.intent.action.ANY_DATA_STATE",
        "android.net.nsd.STATE_CHANGED",
    )

    /** 任何时候都不应跳过的关键静态广播（系统启动、微件、媒体按键、闹钟、短信/通话、下载、包安装更新）。 */
    private val CRITICAL_STATIC_ACTIONS: Set<String> = setOf(
        "android.intent.action.BOOT_COMPLETED",
        "android.intent.action.LOCKED_BOOT_COMPLETED",
        "android.intent.action.MY_PACKAGE_REPLACED",
        "android.intent.action.PACKAGE_REPLACED",
        "android.intent.action.PACKAGE_ADDED",
        "android.intent.action.PACKAGE_REMOVED",
        "android.intent.action.PACKAGE_CHANGED",
        "android.intent.action.PACKAGE_RESTARTED",
        "android.intent.action.ACTION_SHUTDOWN",
        "android.appwidget.action.APPWIDGET_UPDATE",
        "android.appwidget.action.APPWIDGET_ENABLED",
        "android.appwidget.action.APPWIDGET_DISABLED",
        "android.appwidget.action.APPWIDGET_DELETED",
        "android.appwidget.action.APPWIDGET_OPTIONS_CHANGED",
        "android.intent.action.MEDIA_BUTTON",
        "android.media.AUDIO_BECOMING_NOISY",
        "android.intent.action.TIME_SET",
        "android.intent.action.TIMEZONE_CHANGED",
        "android.intent.action.LOCALE_CHANGED",
        "android.app.action.NEXT_ALARM_CLOCK_CHANGED",
        "android.intent.action.ALARM_CHANGED",
        "android.accounts.LOGIN_ACCOUNTS_CHANGED",
        "android.provider.Telephony.SMS_RECEIVED",
        "android.provider.Telephony.WAP_PUSH_RECEIVED",
        "android.intent.action.NEW_OUTGOING_CALL",
        "android.intent.action.PHONE_STATE",
        "android.intent.action.DOWNLOAD_COMPLETE",
        "android.intent.action.DOWNLOAD_NOTIFICATION_CLICKED",
    )

    /** 官方系统/厂商推送通道发送方包名。 */
    private val VERIFIED_PUSH_SENDERS: Set<String> = setOf(
        "com.xiaomi.xmsf",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.heytap.mcs",
        "com.coloros.mcs",
        "com.huawei.android.pushagent",
        "com.hihonor.pushagent",
        "com.vivo.pushservice",
        "com.meizu.cloud",
    )

    /** 官方推送投递动作精确集合。 */
    private val VERIFIED_PUSH_ACTIONS: Set<String> = setOf(
        "com.xiaomi.mipush.RECEIVE_MESSAGE",
        "com.xiaomi.mipush.MESSAGE_ARRIVED",
        "com.xiaomi.mipush.ERROR",
        "com.xiaomi.mipush.COMMAND_RESULT",
        "com.google.android.c2dm.intent.RECEIVE",
        "com.google.android.c2dm.intent.REGISTRATION",
        "com.google.firebase.MESSAGING_EVENT",
        "com.heytap.mcs.action.RECEIVE_MCS_MESSAGE",
        "com.coloros.mcs.action.RECEIVE_MCS_MESSAGE",
        "com.huawei.android.push.intent.RECEIVE",
        "com.huawei.intent.action.PUSH",
        "com.vivo.pushclient.action.RECEIVE",
        "com.meizu.flyme.push.intent.MESSAGE",
    )

    /** 典型自保活/心跳/第三方推送 SDK 广播动作特征。 */
    private val KEEPALIVE_ACTION_MARKERS: List<String> = listOf(
        "ALARM_ACTION(",
        "com.tencent.mobileqq:MSF_",
        "com.tencent.tim:MSF_",
        "com.tencent.qqlite:MSF_",
        "com.tencent.mm.TrafficStatsReceiver",
        "ACTION_HEARTBEAT",
        "HEART_BEAT",
        "HEARTBEAT",
        "YYIM_JUMP_CONNECTION_DEAMON_ALARM",
        "com.igexin.sdk.action.",
        "com.getui.",
        "com.umeng.message.",
        "com.taobao.accs.",
        "org.agoo.android.intent.",
    )

    /**
     * 由推送服务在应用冻结时**代发通知栏消息**的发送方。
     *
     * 这类渠道（MiPush、厂商推送）在目标应用冻结时会由推送进程自己渲染并投递通知，
     * 再放行应用侧唤醒只会让应用再弹一条同样内容的通知，因此不需要「推送放行解冻窗口」。
     * FCM 不在此列：它只做投递，通知必须由应用进程构建。
     */
    private val PUSH_PROXY_NOTIFY_SENDERS: Set<String> = setOf(
        "com.xiaomi.xmsf",
        "com.heytap.mcs",
        "com.coloros.mcs",
        "com.huawei.android.pushagent",
        "com.hihonor.pushagent",
        "com.vivo.pushservice",
        "com.meizu.cloud",
    )

    fun isProxyNotifyPushSender(callerPackage: String?): Boolean =
        callerPackage != null && callerPackage in PUSH_PROXY_NOTIFY_SENDERS

    /**
     * 判定推送广播动作是否属于用户主动点击通知触发的回调
     * （如 MiPush `MESSAGE_CLICKED` / `CLICK_MESSAGE`、HMS `.CLICK`）。
     * 点击回调属于用户显式打开应用，不应被归入代发通知拦截或 `proxyNotifyCovered` 压制。
     */
    fun isPushNotificationClickAction(action: String?): Boolean {
        if (action.isNullOrEmpty()) return false
        val lower = action.lowercase()
        return lower.contains("message_clicked") ||
            lower.contains("click_message") ||
            lower.contains("notification_click") ||
            lower.contains("notify_click") ||
            lower.contains("click_notification") ||
            lower.endsWith(".click")
    }

    fun isVerifiedPushBroadcast(action: String?, callerPackage: String?): Boolean {
        if (action.isNullOrEmpty()) return false
        if (callerPackage != null && callerPackage in VERIFIED_PUSH_SENDERS) {
            if (action in VERIFIED_PUSH_ACTIONS) return true
            val lower = action.lowercase()
            return lower.contains("mipush") ||
                lower.contains("c2dm") ||
                lower.contains("firebase") ||
                lower.contains(".push.") ||
                lower.contains("mcs_message")
        }
        return false
    }

    fun isCoreNetworkAction(action: String?): Boolean =
        !action.isNullOrEmpty() && action in CORE_NETWORK_ACTIONS

    fun isCriticalStaticAction(action: String?): Boolean =
        !action.isNullOrEmpty() && action in CRITICAL_STATIC_ACTIONS

    fun isKnownKeepaliveAction(action: String?): Boolean {
        if (action.isNullOrEmpty()) return false
        return KEEPALIVE_ACTION_MARKERS.any { action.contains(it, ignoreCase = false) }
    }

    /**
     * 严格广播过滤开启后，判定动态接收器（`BroadcastFilter`）上的消息应用广播是否应被跳过。
     *
     * 仅在 `strictEnabled == true` 且目标为已冻结的消息应用时调用：
     * - 放行官方推送发送方（MiPush / FCM 等）、核心网络切换、SystemUI 通知交互、跨应用前台交互；
     * - 跳过自发心跳/定时器广播及被动系统群发广播。
     */
    fun shouldSkipFrozenMessageDynamicBroadcast(
        strictEnabled: Boolean,
        action: String?,
        callerUid: Int,
        targetUid: Int,
        callerPackage: String?,
        callerIsForeground: Boolean,
    ): Boolean {
        if (!strictEnabled) return false
        if (callerPackage == "com.android.systemui") return false
        if (isVerifiedPushBroadcast(action, callerPackage)) return false
        if (isCoreNetworkAction(action)) return false
        if (isKnownKeepaliveAction(action)) return true
        if (callerUid == targetUid) return true
        if (callerIsForeground && callerUid != targetUid) return false
        return true
    }

    /**
     * 判定静态清单接收器（`ResolveInfo`）上的广播是否应被跳过（`S9_STATIC`）。
     */
    fun shouldSkipFrozenStaticBroadcast(
        strictEnabled: Boolean,
        action: String?,
        callerUid: Int,
        targetUid: Int,
        callerPackage: String?,
        callerIsForeground: Boolean,
        targetIsFrozen: Boolean,
        targetIsProtected: Boolean,
        targetIsMessageApp: Boolean,
        targetIsActiveIme: Boolean,
    ): Boolean {
        if (!strictEnabled) return false
        if (!targetIsFrozen || targetIsProtected || targetIsActiveIme) return false
        if (callerPackage == "com.android.systemui") return false
        if (isVerifiedPushBroadcast(action, callerPackage)) return false
        if (isCriticalStaticAction(action)) return false
        if (isKnownKeepaliveAction(action)) return true
        if (targetIsMessageApp && isCoreNetworkAction(action)) return false
        if (callerIsForeground && callerUid != targetUid) return false
        return true
    }
}

/**
 * 后台第三方跨包 `Service` 互拉拦截策略。
 */
object BackgroundServiceWakePolicy {

    const val FIRST_APPLICATION_UID = 10000

    private val TRUSTED_CALLER_EXACT: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.shell",
        "com.android.settings",
        "com.android.phone",
        "com.android.nfc",
        "com.android.bluetooth",
        "com.miui.home",
        "com.miui.securitycenter",
        "com.miui.powerkeeper",
        "com.miui.systemAdSolution",
        "com.lbe.security.miui",
        "com.xiaomi.xmsf",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.ext.services",
        PrefsKeys.MODULE_PACKAGE,
    )

    fun isTrustedCallerPackage(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        if (pkg in TRUSTED_CALLER_EXACT) return true
        return pkg.startsWith("com.android.providers.") ||
            pkg.startsWith("com.xiaomi.mipush")
    }

    /**
     * 仅拦截「已确认处于后台的第三方应用」对「已冻结托管目标」的普通跨包 `startService`/`bindService` 互拉。
     *
     * 以下情形一律放行：
     * - 开关关闭或目标未处于官方冻结态；
     * - `fgRequired == true`（前台服务启动）；
     * - 携带 URI 授权 / `data` / `clipData` / `selector`（文档分享、跨应用文件传递等）；
     * - 系统/核心/桌面/推送通道调用方，或同 UID 自身调用；
     * - 调用方未明确确认在后台（`callerIsConfirmedBackground == false` 包含前台与未知态）；
     * - 目标属于免冻白名单、系统核心、活跃输入法或消息应用（避免影响 IM 插件/通知桥接）。
     */
    fun shouldBlockCrossAppServiceCall(
        enabled: Boolean,
        fgRequired: Boolean,
        hasUriGrantOrData: Boolean,
        callerUid: Int,
        callerPackage: String?,
        callerIsSystemOrCore: Boolean,
        callerIsConfirmedBackground: Boolean,
        targetUid: Int,
        targetIsSystemOrCore: Boolean,
        targetIsFrozen: Boolean,
        targetIsExempt: Boolean,
    ): Boolean {
        if (!enabled) return false
        if (!targetIsFrozen || targetIsExempt || targetIsSystemOrCore) return false
        if (fgRequired || hasUriGrantOrData) return false
        if (callerUid < FIRST_APPLICATION_UID || callerUid == targetUid) return false
        if (callerIsSystemOrCore || isTrustedCallerPackage(callerPackage)) return false
        if (!callerIsConfirmedBackground) return false
        return true
    }
}

/**
 * 息屏未充电冻结态 Alarm 延迟与自重排心跳识别器（纯 JVM，容量有界）。
 */
object FrozenAlarmPolicy {

    const val MAX_TRACKED_KEYS = 128
    const val MAX_DEFERRED_ALARMS = 64

    /** 回调结束后 5 秒内再次注册同一闹钟视为潜在自重排。 */
    const val REARM_CALLBACK_WINDOW_MS = 5_000L

    /** 重排触发延迟 <= 60 秒视为高频心跳自重排。 */
    const val RAPID_REARM_MAX_DELAY_MS = 60_000L

    /** 3 分钟内同键触发 >= 3 次也视为高频轮询闹钟。 */
    const val HIGH_FREQ_WINDOW_MS = 180_000L
    const val HIGH_FREQ_MIN_DELIVERIES = 3

    /** 自重排证据保留 30 分钟，避免陈旧记录永久生效。 */
    const val EVIDENCE_TTL_MS = 30 * 60_000L

    fun shouldDeferAlarmDelivery(
        enabled: Boolean,
        isScreenOff: Boolean,
        isCharging: Boolean,
        isAlarmClock: Boolean,
        targetIsFrozen: Boolean,
        targetIsSystemOrCore: Boolean,
        targetIsExempt: Boolean,
        repeatIntervalMs: Long,
        isRapidSelfRearm: Boolean,
        deferSingleShot: Boolean = false,
        alwaysDeferWhenFrozen: Boolean = false,
    ): Boolean {
        if (isAlarmClock) return false
        if (!targetIsFrozen || targetIsSystemOrCore || targetIsExempt) return false
        if (alwaysDeferWhenFrozen) return true
        if (!enabled || !isScreenOff || isCharging) return false
        if (repeatIntervalMs > 0L || isRapidSelfRearm) return true
        return deferSingleShot
    }
}

/**
 * 有界容量（默认 128 项）的闹钟自重排历史追踪器（纯 JVM，线程安全由调用方同步或自身锁保护）。
 */
class AlarmRearmHistory<K : Any>(
    private val maxEntries: Int = FrozenAlarmPolicy.MAX_TRACKED_KEYS,
) {
    private data class Entry(
        var lastDeliveredElapsedMs: Long = -1L,
        var windowStartElapsedMs: Long = -1L,
        var deliveriesInWindow: Int = 0,
        var rapidRearmDetectedAtMs: Long = -1L,
    )

    private val entries = LinkedHashMap<K, Entry>(32, 0.75f, true)

    @Synchronized
    fun recordDelivery(key: K, nowElapsedMs: Long) {
        val entry = getOrCreate(key)
        entry.lastDeliveredElapsedMs = nowElapsedMs
        if (entry.windowStartElapsedMs < 0L ||
            nowElapsedMs - entry.windowStartElapsedMs > FrozenAlarmPolicy.HIGH_FREQ_WINDOW_MS
        ) {
            entry.windowStartElapsedMs = nowElapsedMs
            entry.deliveriesInWindow = 1
        } else {
            entry.deliveriesInWindow += 1
            if (entry.deliveriesInWindow >= FrozenAlarmPolicy.HIGH_FREQ_MIN_DELIVERIES) {
                entry.rapidRearmDetectedAtMs = nowElapsedMs
            }
        }
    }

    /**
     * 在 `AlarmManagerService#setImplLocked` 回调中记录新注册的同键闹钟，判断是否构成回调内快速自重排。
     */
    @Synchronized
    fun recordSet(key: K, triggerElapsedMs: Long, nowElapsedMs: Long): Boolean {
        val entry = entries[key] ?: return false
        val sinceLastDelivery = nowElapsedMs - entry.lastDeliveredElapsedMs
        val nextDelay = triggerElapsedMs - nowElapsedMs
        val isCallbackRearm = entry.lastDeliveredElapsedMs >= 0L &&
            sinceLastDelivery in 0L..FrozenAlarmPolicy.REARM_CALLBACK_WINDOW_MS &&
            nextDelay in 1L..FrozenAlarmPolicy.RAPID_REARM_MAX_DELAY_MS
        if (isCallbackRearm) {
            entry.rapidRearmDetectedAtMs = nowElapsedMs
            return true
        }
        return false
    }

    @Synchronized
    fun isKnownRapidSelfRearm(key: K, nowElapsedMs: Long): Boolean {
        val entry = entries[key] ?: return false
        if (entry.rapidRearmDetectedAtMs < 0L) return false
        val age = nowElapsedMs - entry.rapidRearmDetectedAtMs
        if (age < 0L || age > FrozenAlarmPolicy.EVIDENCE_TTL_MS) {
            entry.rapidRearmDetectedAtMs = -1L
            return false
        }
        return true
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    private fun getOrCreate(key: K): Entry {
        entries[key]?.let { return it }
        while (entries.size >= maxEntries) {
            val eldest = entries.entries.iterator().next()
            entries.remove(eldest.key)
        }
        val created = Entry()
        entries[key] = created
        return created
    }
}

/**
 * 息屏未充电冻结态周期/链式 Job 与自动账号同步延后策略（纯 JVM）。
 */
object FrozenJobAndSyncPolicy {

    const val MAX_TRACKED_JOBS = 128
    const val MAX_HELD_JOBS = 128

    /** JobInfo.PRIORITY_HIGH (400) 及以上任务视为高优，不延后。 */
    const val PRIORITY_HIGH = 400

    /** SyncStorageEngine.SOURCE_USER = 3（用户手动触发同步）。 */
    const val SYNC_SOURCE_USER = 3

    /** 完成完成后 30 秒内再次入队同 (uid, jobId) 视为链式自重排（如 WorkManager 保活链）。 */
    const val CHAIN_RESCHEDULE_WINDOW_MS = 30_000L

    /** 链式自重排证据保留 30 分钟。 */
    const val CHAIN_EVIDENCE_TTL_MS = 30 * 60_000L

    const val SYNC_JOB_SERVICE_CLASS = "com.android.server.content.SyncJobService"

    /**
     * 判定一个 `SyncJobService` 任务是否为「手动/加急同步」（手动/加急同步始终放行）。
     */
    fun isManualOrExpeditedSync(
        syncExemptionFlag: Int,
        syncSource: Int,
        extraForce: Boolean,
        extraExpedited: Boolean,
        extraIgnoreBackoff: Boolean,
    ): Boolean {
        return syncExemptionFlag > 0 ||
            syncSource == SYNC_SOURCE_USER ||
            extraForce ||
            extraExpedited ||
            extraIgnoreBackoff
    }

    /**
     * 判定 Job / 自动账号同步在当前息屏未充电冻结态下是否应延后执行。
     */
    fun shouldDeferJob(
        enabled: Boolean,
        isScreenOff: Boolean,
        isCharging: Boolean,
        targetIsFrozen: Boolean,
        targetIsSystemOrCore: Boolean,
        targetIsExempt: Boolean,
        isExpedited: Boolean,
        isUserInitiated: Boolean,
        priority: Int,
        numFailures: Int,
        isPeriodic: Boolean,
        isChainedSelfReschedule: Boolean,
        isAutomaticAccountSync: Boolean,
        isManualOrExpeditedSync: Boolean,
    ): Boolean {
        if (!enabled || !isScreenOff || isCharging) return false
        if (!targetIsFrozen || targetIsSystemOrCore || targetIsExempt) return false
        if (isExpedited || isUserInitiated || priority >= PRIORITY_HIGH || numFailures > 0) return false
        if (isManualOrExpeditedSync) return false
        return isPeriodic || isChainedSelfReschedule || isAutomaticAccountSync
    }
}

/**
 * 有界容量（默认 128 项）的链式自重排 Job 追踪器（纯 JVM）。
 */
class SelfRescheduledJobHistory(
    private val maxEntries: Int = FrozenJobAndSyncPolicy.MAX_TRACKED_JOBS,
) {
    private data class Key(val uid: Int, val jobId: Int)

    private val completedAtElapsedMs = LinkedHashMap<Key, Long>(32, 0.75f, true)

    @Synchronized
    fun recordCompleted(uid: Int, jobId: Int, nowElapsedMs: Long) {
        val key = Key(uid, jobId)
        if (!completedAtElapsedMs.containsKey(key)) {
            while (completedAtElapsedMs.size >= maxEntries) {
                val eldest = completedAtElapsedMs.entries.iterator().next()
                completedAtElapsedMs.remove(eldest.key)
            }
        }
        completedAtElapsedMs[key] = nowElapsedMs
    }

    @Synchronized
    fun isChainedSelfReschedule(
        uid: Int,
        jobId: Int,
        enqueueElapsedMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        val key = Key(uid, jobId)
        val completedAt = completedAtElapsedMs[key] ?: return false
        val age = nowElapsedMs - completedAt
        if (age < 0L || age > FrozenJobAndSyncPolicy.CHAIN_EVIDENCE_TTL_MS) {
            completedAtElapsedMs.remove(key)
            return false
        }
        val gap = enqueueElapsedMs - completedAt
        return gap in 0L..FrozenJobAndSyncPolicy.CHAIN_RESCHEDULE_WINDOW_MS
    }

    @Synchronized
    fun clear() {
        completedAtElapsedMs.clear()
    }

    @Synchronized
    fun size(): Int = completedAtElapsedMs.size
}
