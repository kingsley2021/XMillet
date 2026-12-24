package io.github.univers629.millet.ui
import io.github.univers629.millet.R
import androidx.compose.ui.res.stringResource

import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults.flingBehavior
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.navigationevent.NavigationEventInfo
import android.widget.Toast
import io.github.univers629.millet.BuildConfig
import io.github.univers629.millet.core.OobeManager
import io.github.univers629.millet.ipc.PowerKeeperBinderClient
import io.github.univers629.millet.ui.component.AppUpdateDialogMiuix
import io.github.univers629.millet.ui.component.BottomBarDestination
import io.github.univers629.millet.ui.component.BottomBarMiuix
import io.github.univers629.millet.ui.component.HotReloadReminderDialogMiuix
import io.github.univers629.millet.ui.component.MainPagerState
import io.github.univers629.millet.ui.component.MiuixBasicNavigationRail
import io.github.univers629.millet.ui.component.MiuixConfirmDialog
import io.github.univers629.millet.ui.component.MiuixGlassNavigationRail
import io.github.univers629.millet.ui.component.rememberMainPagerState
import io.github.univers629.millet.ui.di.appUiContainer
import io.github.univers629.millet.ui.navigation.BackAnimationMode
import io.github.univers629.millet.ui.navigation.milletNavTransition
import io.github.univers629.millet.ui.screen.AboutKnowledgeScreenMiuix
import io.github.univers629.millet.ui.screen.AboutLicensesScreenMiuix
import io.github.univers629.millet.ui.screen.AboutRepoScreenMiuix
import io.github.univers629.millet.ui.screen.AboutScreenMiuix
import io.github.univers629.millet.ui.screen.AppProfileRoute
import io.github.univers629.millet.ui.screen.AppsRoute
import io.github.univers629.millet.ui.screen.CloudWhitelistRoute
import io.github.univers629.millet.ui.screen.HomeRoute
import io.github.univers629.millet.ui.screen.OobeScreenMiuix
import io.github.univers629.millet.ui.screen.PolicyTemplateDetailRoute
import io.github.univers629.millet.ui.screen.PolicyTemplatesRoute
import io.github.univers629.millet.ui.screen.ProcessListRoute
import io.github.univers629.millet.ui.screen.SettingsRoute
import io.github.univers629.millet.ui.screen.ThemeSettingsScreenMiuix
import io.github.univers629.millet.ui.screen.TombStatsScreenMiuix
import io.github.univers629.millet.ui.theme.LocalEnableBlur
import io.github.univers629.millet.ui.theme.LocalFloatingBottomBarStyle
import io.github.univers629.millet.ui.theme.LocalPopupMaterial
import io.github.univers629.millet.ui.theme.PopupMaterial
import io.github.univers629.millet.ui.theme.UiThemeState
import io.github.univers629.millet.ui.theme.XMilletMiuixTheme
import io.github.univers629.millet.ui.util.AppUpdateController
import io.github.univers629.millet.ui.util.AppUpdateDownloadState
import io.github.univers629.millet.ui.util.calculateDualPaneMasterWidth
import io.github.univers629.millet.ui.util.CardClickLock
import io.github.univers629.millet.ui.navigation.AppNavigation
import io.github.univers629.millet.ui.navigation.Navigator
import io.github.univers629.millet.ui.navigation.Route
import io.github.univers629.millet.ui.navigation.rememberNavigator
import io.github.univers629.millet.ui.navigation.settingsPaneRoutes
import io.github.univers629.millet.ui.page.MainPage
import io.github.univers629.millet.ui.util.DualPaneDividerWidth
import io.github.univers629.millet.ui.util.LocalCardClickLock
import io.github.univers629.millet.ui.util.LocalPopupMenuBackdrop
import io.github.univers629.millet.ui.util.LocalTopLayer
import io.github.univers629.millet.ui.util.PopupBackdropHolder
import io.github.univers629.millet.ui.util.rememberBlurBackdrop
import io.github.univers629.millet.ui.util.SettingsDualPaneMinWidth
import io.github.univers629.millet.ui.util.TopLayerHost
import io.github.univers629.millet.ui.util.TopLayerState
import io.github.univers629.millet.ui.util.txt
import io.github.univers629.millet.ui.vm.MainShellViewModel
import io.github.univers629.millet.ui.vm.ProcessListViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.NavigationRailDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.rememberGlassNavigationRailState
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.nav.core.NavBackStack
import top.yukonga.miuix.kmp.nav.core.NavCornerClipMode
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec

/**
 * XMillet 主界面宿主 Activity：仅负责导航壳层、前景生命周期编排与主题提供，
 * 业务状态与计算下沉至各页面 `ViewModel` 与响应式 `Repository`。
 */
class MainActivity : ComponentActivity() {


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        val container = appUiContainer
        migrateRemovedThemedIconAlias(container.uiPrefs)

        // 在 IO 线程异步建立跨进程双向 Binder 连接，避免阻塞冷启动主线程
        lifecycleScope.launch(Dispatchers.IO) {
            PowerKeeperBinderClient.bindFromApp(applicationContext)
        }

        setContent {
            val shellVm: MainShellViewModel = viewModel {
                MainShellViewModel(
                    themeState = UiThemeState(container.uiPrefs),
                    initialProvisioned = OobeManager.isProvisioned(this@MainActivity),
                    policyRepo = container.policyRepository,
                    runtimeRepo = container.runtimeAndAppsRepository,
                )
            }
            XMilletMiuixTheme(themeState = shellVm.themeState) {
                MainActivityContent(shellVm = shellVm)
            }
        }
    }

    /**
     * 旧版本提供过一个「桌面图标取色」开关，原理只是把启动器别名从 MainActivityAlias 切到
     * MainActivityAliasThemed。该别名已随取色开关一并删除，若用户此前开着它，升级后默认别名
     * 仍是被禁用的，桌面图标会凭空消失。这里做一次迁移：把图标补回默认别名，并清掉旧键。
     */
    private fun migrateRemovedThemedIconAlias(prefs: SharedPreferences) {
        val alias = ComponentName(this, "$packageName.ui.MainActivityAlias")
        val legacyAlias = ComponentName(this, "$packageName.ui.MainActivityAliasThemed")
        val aliasState = packageManager.getComponentEnabledSetting(alias)
        val legacyState = packageManager.getComponentEnabledSetting(legacyAlias)
        val legacyToggle = prefs.getBoolean(KEY_THEMED_ICON_LEGACY, false)
        val legacyAliasEnabled = legacyState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if ((legacyToggle || legacyAliasEnabled) &&
            aliasState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        ) {
            packageManager.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }
        if (legacyAliasEnabled) {
            packageManager.setComponentEnabledSetting(
                legacyAlias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }
        if (prefs.getBoolean(KEY_THEMED_ICON_MIGRATED, false) && !legacyToggle) return
        prefs.edit()
            .remove(KEY_THEMED_ICON_LEGACY)
            .putBoolean(KEY_THEMED_ICON_MIGRATED, true)
            .apply()
    }

    @Composable
    private fun MainActivityContent(shellVm: MainShellViewModel) {
        val container = remember { appUiContainer }
        val themeState = shellVm.themeState
        // 激活状态决定底栏 Tab 数量与几处界面的可见性，必须在使用它的 destinations 之前收集。
        val isActivated by shellVm.activatedFlow.collectAsStateWithLifecycle()
        val navigator = rememberNavigator(Route.Main, LocalCardClickLock.current)

        // 横屏适配的分栏：设置页右侧详情栈，与主返回栈互不干扰（迁移在 isDualPane 变化时完成）
        val settingsDetailStack = remember { mutableStateListOf<NavKey>() }
        val processListVm: ProcessListViewModel = viewModel {
            ProcessListViewModel(container.runtimeAndAppsRepository)
        }

        // 用 snapshotFlow 监听栈顶路由变化，避免每次 push/pop 触发整个 MainActivityContent 重组
        // 及 NavDisplay 条目注册表重建（miuix-nav 0.9.5-rc04 已内置条目级 ViewModelStore 且在退出动画结束后清理）。
        LaunchedEffect(navigator.backStack, shellVm) {
            snapshotFlow { navigator.backStack.lastOrNull() == Route.Main }
                .collect { onMain -> shellVm.onRouteChanged(onMain) }
        }

        val destinations = remember(themeState.showTombStatsTab, isActivated) {
            BottomBarDestination.visible(themeState.showTombStatsTab, isActivated)
        }
        val pagerState = rememberPagerState(initialPage = 0, pageCount = { destinations.size })
        val mainPagerState =
            rememberMainPagerState(pagerState = pagerState, animatePageChanges = true)
        val navigateTo: (BottomBarDestination) -> Unit = { dest ->
            val idx = destinations.indexOf(dest)
            if (idx >= 0) mainPagerState.animateToPage(idx)
        }

        val currentDestinations by rememberUpdatedState(destinations)
        LaunchedEffect(destinations) {
            val target = BottomBarDestination.resolvePageIndex(
                destinations = destinations,
                activeDestination = shellVm.activeDestination.value,
            )
            if (pagerState.currentPage != target) {
                pagerState.scrollToPage(target)
            }
            mainPagerState.cancelAndSyncPage()
            destinations.getOrNull(target)?.let(shellVm::onDestinationSettled)
        }
        // 通过 snapshotFlow 观察翻页进度，避免每次切 Tab 重组整个 MainActivityContent 与 NavDisplay 注册表。
        LaunchedEffect(mainPagerState, shellVm) {
            launch {
                snapshotFlow { mainPagerState.pagerState.settledPage }
                    .collect { page ->
                        currentDestinations.getOrNull(page)?.let(shellVm::onDestinationSettled)
                    }
            }
            launch {
                snapshotFlow { mainPagerState.pagerState.currentPage }
                    .collect {
                        mainPagerState.syncPage()
                    }
            }
        }

        val isProvisioned by shellVm.isProvisioned.collectAsStateWithLifecycle()
        val serviceAlive by shellVm.serviceAliveFlow.collectAsStateWithLifecycle()
        val updateNoticeDialog by PowerKeeperBinderClient.appUpdateNoticeFlow.collectAsStateWithLifecycle()
        val hotReloadReminder by shellVm.hotReloadReminderState.collectAsStateWithLifecycle()
        val updateUiState by AppUpdateController.uiState.collectAsStateWithLifecycle()
        val lifecycleOwner = LocalLifecycleOwner.current
        val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
        val isForegroundStarted = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

        LaunchedEffect(updateUiState.pendingAutoInstall) {
            if (updateUiState.pendingAutoInstall) {
                AppUpdateController.consumeAutoInstall(this@MainActivity)
            }
        }

        // 仅在完成开箱向导且处于前台（STARTED）时刷新应用列表、检查更新与运行态采样；
        // 退到后台或熄屏（ON_STOP）自动取消采样循环，严格遵守零后台轮询约束。
        LaunchedEffect(lifecycleOwner, isProvisioned) {
            if (!isProvisioned) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { shellVm.runForegroundStart() }
                // 延迟触发更新检查，避免冷启动首帧动画与 Binder/PackageManager 初始化期间叠加 HTTPS/TLS 建连开销。
                launch {
                    delay(800L)
                    AppUpdateController.checkOnAppLaunch(
                        prefs = container.uiPrefs,
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        currentVersionName = BuildConfig.VERSION_NAME,
                    )
                }
                launch { shellVm.checkHotReloadReminderOnce() }
                shellVm.runForegroundPolling()
            }
        }

        val openProfileByTarget: (String, Int) -> Unit = { pkg, targetUid ->
            val resolvedUid = shellVm.resolveTargetUid(pkg, targetUid) { p ->
                runCatching { packageManager.getApplicationInfo(p, 0).uid }.getOrNull() ?: 0
            }
            navigator.push(Route.AppProfile(pkg, resolvedUid))
        }

        val enableBlur = LocalEnableBlur.current
        val shaderSupported = isRuntimeShaderSupported()
        // 底部面板与对话框严格跟随「背景模糊」；玻璃弹出菜单独立使用 LocalPopupMenuBackdrop，
        // 两者共用同一个底层 LayerBackdrop 实例，避免开启时多付一层离屏渲染，同时确保关闭背景模糊后底部面板退回纯色。
        val popupGlass = LocalPopupMaterial.current == PopupMaterial.Glass
        val rootBackdropNeeded = shaderSupported && (enableBlur || popupGlass)
        val sheetBackdropNeeded = shaderSupported && enableBlur
        val floatingBottomBarStyle = LocalFloatingBottomBarStyle.current
        val surfaceColor = MiuixTheme.colorScheme.surface

        val bottomNavPadding =
            WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                WindowInsets.captionBar.asPaddingValues().calculateBottomPadding() +
                if (floatingBottomBarStyle != 0) 96.dp else 72.dp

        // 底栏与悬浮底栏共用单一采样源，避免在 HorizontalPager 上叠加两层全屏离屏 LayerBackdrop。
        val bottomBarBackdrop = rememberBlurBackdrop(enableBlur)
        val fallbackBackdrop = rememberLayerBackdrop(backgroundColor = surfaceColor)
        val popupBackdrop = rememberLayerBackdrop(backgroundColor = surfaceColor)
        val menuBackdrop = if (rootBackdropNeeded) popupBackdrop else null
        DisposableEffect(popupBackdrop, sheetBackdropNeeded) {
            PopupBackdropHolder.current = if (sheetBackdropNeeded) popupBackdrop else null
            onDispose {
                if (PopupBackdropHolder.current === popupBackdrop) {
                    PopupBackdropHolder.current = null
                }
            }
        }

        val topLayer = remember { TopLayerState() }

        CompositionLocalProvider(
            LocalPopupMenuBackdrop provides menuBackdrop,
            LocalTopLayer provides topLayer,
        ) {
            // 根级 Miuix Scaffold 承载最外层 MiuixPopupHost，确保所有 Tab 的 Dialog / BottomSheet / ListPopup
            // 及其暗色遮罩统一渲染在 BottomBarMiuix 之上，且共享 insets 不重复叠加
            // TopLayerHost 必须放在 Scaffold 之外：miuix Scaffold 先摆 body，再摆 topBar/bottomBar/根级弹窗，
            // 挂在 content 里的弹层排在顶栏之前，顶栏按钮会盖住玻璃面板。
            Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
            ) {
            if (updateNoticeDialog) {
                MiuixConfirmDialog(
                    show = true,
                    title = stringResource(R.string.shell_module_updated_title),
                    message = stringResource(R.string.shell_module_updated_message),
                    confirmText = stringResource(R.string.shell_got_it),
                    dismissText = null,
                    onConfirm = { PowerKeeperBinderClient.consumeAppUpdateNotice() },
                    onDismiss = { PowerKeeperBinderClient.consumeAppUpdateNotice() }
                )
            }

            HotReloadReminderDialogMiuix(
                show = !updateNoticeDialog && hotReloadReminder.visible,
                targets = hotReloadReminder.targets,
                currentVersionCode = BuildConfig.VERSION_CODE,
                isReloading = hotReloadReminder.isReloading,
                errorMessage = hotReloadReminder.errorMessage,
                onDismiss = shellVm::dismissHotReloadReminder,
                onConfirmHotReload = {
                    shellVm.executeHotReloadFromReminder { _, summary ->
                        Toast.makeText(this@MainActivity, txt(summary), Toast.LENGTH_SHORT).show()
                    }
                },
            )

            var cachedRelease by remember { mutableStateOf(updateUiState.availableRelease) }
            if (updateUiState.availableRelease != null) {
                cachedRelease = updateUiState.availableRelease
            }
            val displayRelease = updateUiState.availableRelease ?: cachedRelease
            if (displayRelease != null) {
                AppUpdateDialogMiuix(
                    show = !updateNoticeDialog && !hotReloadReminder.visible && updateUiState.dialogVisible && updateUiState.availableRelease != null,
                    currentVersionName = BuildConfig.VERSION_NAME,
                    release = displayRelease,
                    downloadState = updateUiState.downloadState,
                    onDismiss = { AppUpdateController.dismissDialog() },
                    onIgnoreVersion = { AppUpdateController.ignoreCurrentRelease(container.uiPrefs) },
                    onOpenReleasePage = {
                        AppUpdateController.openReleasePage(this@MainActivity, displayRelease.htmlUrl)
                    },
                    onPrimaryAction = {
                        when (updateUiState.downloadState) {
                            is AppUpdateDownloadState.Ready ->
                                AppUpdateController.installReadyApk(this@MainActivity)
                            else ->
                                AppUpdateController.startDownload(this@MainActivity)
                        }
                    },
                    onCancelDownload = { AppUpdateController.cancelDownload() },
                )
            }

            Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (rootBackdropNeeded) Modifier.layerBackdrop(popupBackdrop) else Modifier)
                ) {

                    AppNavigation(
                        shellVm = shellVm,
                        activity = this@MainActivity,
                        themeState = themeState,
                        navigator = navigator,
                        isProvisioned = isProvisioned,
                        isActivated = isActivated,
                        isForegroundStarted = isForegroundStarted,
                        serviceAlive = serviceAlive,
                        destinations = destinations,
                        mainPagerState = mainPagerState,
                        navigateTo = navigateTo,
                        openProfileByTarget = openProfileByTarget,
                        processListVm = processListVm,
                        bottomBarBackdrop = bottomBarBackdrop,
                        fallbackBackdrop = fallbackBackdrop,
                        enableBlur = enableBlur,
                        bottomNavPadding = bottomNavPadding,
                        settingsDetailStack = settingsDetailStack,
                        onOobeComplete = {
                            OobeManager.setProvisioned(this@MainActivity, true)
                            shellVm.markProvisioned()
                        },
                    )
                }
            }
        }
        // 玻璃弹出菜单提升到根层：放在 Scaffold 之外，弹层不会被顶栏、底栏和根级弹窗覆盖。
        TopLayerHost(topLayer)
        }
        }
    }
}

/** 旧版「桌面图标取色」开关的持久化键，仅用于一次性迁移。 */
private const val KEY_THEMED_ICON_LEGACY = "ui_themed_icon_enabled"
private const val KEY_THEMED_ICON_MIGRATED = "ui_themed_icon_migration_done"