package io.github.univers629.millet.ui.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.univers629.millet.BuildConfig
import io.github.univers629.millet.core.XposedPrefsBridge
import io.github.univers629.millet.ui.component.BottomBarDestination
import io.github.univers629.millet.ui.component.HotReloadReminderDecision
import io.github.univers629.millet.ui.component.HotReloadReminderPolicy
import io.github.univers629.millet.ui.component.HotReloadReminderUiState
import io.github.univers629.millet.ui.data.PolicyRepository
import io.github.univers629.millet.ui.data.RuntimeAndAppsRepository
import io.github.univers629.millet.ui.theme.UiThemeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 主窗口壳层 ViewModel（宿主 Activity 级作用域）：
 * - 跨配置变更 / 澎湃小窗切换保留 [themeState] 与引导完成状态；
 * - 监听 [PolicyRepository.prefsFlow] 自动同步底栏「墓碑统计」Tab 可见性；
 * - 统一调度前景按需刷新与自适应采样间隔（进程页 5 秒，其余页面 15 秒）。
 */
class MainShellViewModel(
    val themeState: UiThemeState,
    initialProvisioned: Boolean,
    policyRepo: PolicyRepository,
    private val runtimeRepo: RuntimeAndAppsRepository,
    private val startupStageDelayMs: Long = STARTUP_STAGE_DELAY_MS,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val hotReloadCheckDelayMs: Long = HotReloadReminderPolicy.INITIAL_DELAY_MS,
    private val hotReloadRecheckDelayMs: Long = HotReloadReminderPolicy.RELOADING_RECHECK_DELAY_MS,
    private val frameworkStateFlow: StateFlow<XposedPrefsBridge.XposedFrameworkState> =
        XposedPrefsBridge.frameworkState,
    private val refreshFrameworkState: suspend () -> XposedPrefsBridge.XposedFrameworkState = {
        withContext(Dispatchers.IO) { XposedPrefsBridge.refreshFrameworkState() }
    },
    private val triggerHotReload: (onResult: (succeeded: Int, total: Int, summary: String) -> Unit) -> Unit = { cb ->
        XposedPrefsBridge.hotReloadStaleTargets(allowForceAll = false, onResult = cb)
    },
) : ViewModel() {

    private val foregroundStartMutex = Mutex()
    private val hotReloadCheckMutex = Mutex()

    private val _hotReloadReminderState = MutableStateFlow(HotReloadReminderUiState())
    val hotReloadReminderState: StateFlow<HotReloadReminderUiState> = _hotReloadReminderState.asStateFlow()

    private var hasCompletedHotReloadCheck = false
    private var dismissedHotReloadSignature: String? = null

    private val _isProvisioned = MutableStateFlow(initialProvisioned)
    val isProvisioned: StateFlow<Boolean> = _isProvisioned.asStateFlow()

    private val _activeDestination = MutableStateFlow(BottomBarDestination.Home)
    val activeDestination: StateFlow<BottomBarDestination> = _activeDestination.asStateFlow()

    private val _isOnMainRoute = MutableStateFlow(true)
    val isOnMainRoute: StateFlow<Boolean> = _isOnMainRoute.asStateFlow()

    val serviceAliveFlow: StateFlow<Boolean> = runtimeRepo.runtimeStatusFlow
        .map { it.binderAlive }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = runtimeRepo.runtimeStatusFlow.value.binderAlive,
        )

    /**
     * 系统服务是否已激活：首次运行态检测完成前默认按已激活展示，避免冷启动首帧底栏与统计卡片跳变；
     * 首轮探测完成后若确认 Binder 离线或双端未就绪，再收起依赖冻结数据的入口。
     */
    val activatedFlow: StateFlow<Boolean> = combine(
        runtimeRepo.runtimeStatusFlow,
        runtimeRepo.runtimeCheckedFlow,
    ) { status, checked ->
        !checked || (status.binderAlive && (status.greezeReady || status.powerKeeperConnected))
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = !runtimeRepo.runtimeCheckedFlow.value || runtimeRepo.runtimeStatusFlow.value.let {
                it.binderAlive && (it.greezeReady || it.powerKeeperConnected)
            },
        )

    init {
        viewModelScope.launch {
            policyRepo.prefsFlow.collect { snapshot ->
                themeState.syncFromSnapshot(snapshot)
            }
        }
        viewModelScope.launch {
            frameworkStateFlow.collect { state ->
                val current = _hotReloadReminderState.value
                if (!current.visible || current.isReloading) return@collect
                if (!state.isServiceConnected || !state.canManualHotReload || state.staleTargets.isEmpty()) {
                    _hotReloadReminderState.value = HotReloadReminderUiState()
                } else {
                    _hotReloadReminderState.value = current.copy(targets = state.staleTargets)
                }
            }
        }
    }

    fun markProvisioned() {
        _isProvisioned.value = true
    }

    fun onDestinationSettled(destination: BottomBarDestination) {
        _activeDestination.value = destination
    }

    fun onRouteChanged(onMain: Boolean) {
        _isOnMainRoute.value = onMain
    }

    fun currentPollIntervalMs(): Long =
        if (isOnMainRoute.value && activeDestination.value == BottomBarDestination.Processes) {
            5_000L
        } else {
            15_000L
        }

    /**
     * 前台分阶段错峰启动（必须在 `repeatOnLifecycle(Lifecycle.State.STARTED)` 作用域内调用，
     * 退后台或息屏即自动取消，避免离界面后仍在后台扫 `/proc` 或 `PackageManager`）：
     * 1. 立即执行运行态与进程快照（首屏状态卡与冻结计数最快落地）；
     * 2. 若 `system_server` 已在线而 `PowerKeeper` 尚未握手，与后续阶段并发执行有界宽限与轻量唤醒复查；
     * 3. 错开启动过渡帧（[startupStageDelayMs]）后串行执行单飞内核/后端探针（不与进程 `/proc` 扫描重叠）；
     * 4. 最后再扫描已安装应用元数据（单飞且每进程仅全量扫一次）。
     */
    suspend fun runForegroundStart() {
        if (foregroundStartMutex.isLocked) return
        foregroundStartMutex.withLock {
            runtimeRepo.refreshRuntimeAndProcesses(
                visible = false,
                beginPowerKeeperSettle = true,
            )
            val shouldSettlePk = runtimeRepo.isPowerKeeperSettlingFlow.value
            coroutineScope {
                if (shouldSettlePk) {
                    launch { runtimeRepo.settlePowerKeeperConnection() }
                }
                if (startupStageDelayMs > 0L) delay(startupStageDelayMs)
                runtimeRepo.refreshKernelDiagnostics(force = false)
                runtimeRepo.refreshInstalledPackages(force = false, visible = false)
            }
        }
    }

    private suspend fun safeRefreshFrameworkState(): XposedPrefsBridge.XposedFrameworkState = try {
        refreshFrameworkState()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        frameworkStateFlow.value
    }

    /**
     * 启动进入前台后的单次待热重载检测（无常驻轮询）：
     * - 固定延迟 [hotReloadCheckDelayMs]（默认 6 秒）后查询一次最新框架目标状态，避开更新后的自动热重载窗口；
     * - 若恰好处于 `RELOADING`，仅再单次延迟 [hotReloadRecheckDelayMs]（默认 3 秒）复核一次；
     * - 完成一次完整判定后在本应用进程生命周期内不再重复触发；若在延迟期内退到后台（协程取消），
     *   下次回到前台时仍可正常完成这唯一一次检测。
     */
    suspend fun checkHotReloadReminderOnce() {
        if (hasCompletedHotReloadCheck || hotReloadCheckMutex.isLocked) return
        hotReloadCheckMutex.withLock {
            if (hasCompletedHotReloadCheck) return
            if (hotReloadCheckDelayMs > 0L) delay(hotReloadCheckDelayMs)
            var state = safeRefreshFrameworkState()
            var decision = HotReloadReminderPolicy.evaluate(
                frameworkState = state,
                currentVersionCode = currentVersionCode,
                dismissedSignature = dismissedHotReloadSignature,
            )
            if (decision is HotReloadReminderDecision.WaitForReloading) {
                if (hotReloadRecheckDelayMs > 0L) delay(hotReloadRecheckDelayMs)
                state = safeRefreshFrameworkState()
                decision = HotReloadReminderPolicy.evaluate(
                    frameworkState = state,
                    currentVersionCode = currentVersionCode,
                    dismissedSignature = dismissedHotReloadSignature,
                )
            }
            hasCompletedHotReloadCheck = true
            if (decision is HotReloadReminderDecision.Prompt) {
                _hotReloadReminderState.value = HotReloadReminderUiState(
                    visible = true,
                    targets = decision.targets,
                    signature = decision.signature,
                )
            }
        }
    }

    fun dismissHotReloadReminder() {
        val current = _hotReloadReminderState.value
        if (current.isReloading) return
        dismissedHotReloadSignature = current.signature ?: dismissedHotReloadSignature
        _hotReloadReminderState.value = HotReloadReminderUiState()
    }

    fun executeHotReloadFromReminder(onFinished: (succeeded: Boolean, summary: String) -> Unit) {
        val current = _hotReloadReminderState.value
        if (current.isReloading) return
        _hotReloadReminderState.value = current.copy(isReloading = true, errorMessage = null)
        try {
            triggerHotReload { succeeded, total, summary ->
                val latest = frameworkStateFlow.value
                val remainingStale = latest.staleTargets
                val resolved = remainingStale.isEmpty() || (total > 0 && succeeded >= total)
                if (resolved) {
                    _hotReloadReminderState.value = HotReloadReminderUiState()
                } else {
                    _hotReloadReminderState.value = _hotReloadReminderState.value.copy(
                        visible = true,
                        targets = remainingStale.ifEmpty { current.targets },
                        isReloading = false,
                        errorMessage = summary,
                    )
                }
                if (resolved || succeeded > 0) {
                    viewModelScope.launch {
                        runtimeRepo.refreshRuntimeAndProcesses(visible = false, beginPowerKeeperSettle = true)
                        runtimeRepo.refreshKernelDiagnostics(force = true)
                    }
                }
                onFinished(resolved, summary)
            }
        } catch (t: Throwable) {
            val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            _hotReloadReminderState.value = _hotReloadReminderState.value.copy(
                visible = true,
                isReloading = false,
                errorMessage = detail,
            )
            onFinished(false, detail)
        }
    }

    companion object {
        internal const val STARTUP_STAGE_DELAY_MS = 180L
    }

    suspend fun runForegroundPolling() {
        runtimeRepo.runForegroundPollingLoop(::currentPollIntervalMs)
    }

    fun resolveTargetUid(
        packageName: String,
        hintUid: Int,
        fallbackUidLookup: (String) -> Int,
    ): Int {
        val target = runtimeRepo.installedAppsFlow.value.find {
            it.packageName == packageName && (hintUid <= 0 || it.uid == hintUid)
        }
        return target?.uid
            ?: if (hintUid > 0) hintUid else fallbackUidLookup(packageName)
    }
}
