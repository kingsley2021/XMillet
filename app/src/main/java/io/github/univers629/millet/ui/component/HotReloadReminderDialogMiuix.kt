package io.github.univers629.millet.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.univers629.millet.R
import io.github.univers629.millet.core.XposedPrefsBridge
import io.github.univers629.millet.ui.util.LazySheetMount
import io.github.univers629.millet.ui.util.PopupBackdropHolder
import io.github.univers629.millet.ui.util.txt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

/** 待热重载提醒评估结论（纯状态判定，无 Android 依赖）。 */
internal sealed interface HotReloadReminderDecision {
    data object Skip : HotReloadReminderDecision
    data object WaitForReloading : HotReloadReminderDecision
    data class Prompt(
        val targets: List<XposedPrefsBridge.HookTargetSnapshot>,
        val signature: String,
    ) : HotReloadReminderDecision
}

/**
 * 模块更新后未热重载的一次性提醒策略：
 * - 固定在进入前台 [INITIAL_DELAY_MS]（6 秒）后检测一次，避开自动热重载与冷启动绑定竞态；
 * - 若恰好命中框架正在热重载（`RELOADING`），仅额外复核一次（[RELOADING_RECHECK_DELAY_MS]），不循环轮询；
 * - 同一版本与待重载目标组合在本次会话内点「稍后」后不再重复弹出。
 */
internal object HotReloadReminderPolicy {

    const val INITIAL_DELAY_MS = 6_000L
    const val RELOADING_RECHECK_DELAY_MS = 3_000L

    fun buildSignature(
        currentVersionCode: Int,
        targets: List<XposedPrefsBridge.HookTargetSnapshot>,
    ): String {
        val normalized = targets
            .sortedWith(compareBy({ it.processName }, { it.uid }, { it.pid }))
            .joinToString(",") { "${it.processName}:${it.state.name}:${it.loadedVersionCode}" }
        return "$currentVersionCode|$normalized"
    }

    fun evaluate(
        frameworkState: XposedPrefsBridge.XposedFrameworkState,
        currentVersionCode: Int,
        dismissedSignature: String?,
    ): HotReloadReminderDecision {
        if (!frameworkState.isServiceConnected || !frameworkState.canManualHotReload) {
            return HotReloadReminderDecision.Skip
        }
        if (frameworkState.coreTargets.any { it.state == XposedPrefsBridge.HookTargetState.RELOADING }) {
            return HotReloadReminderDecision.WaitForReloading
        }
        val stale = frameworkState.staleTargets
        if (stale.isEmpty()) {
            return HotReloadReminderDecision.Skip
        }
        val signature = buildSignature(currentVersionCode, stale)
        if (signature == dismissedSignature) {
            return HotReloadReminderDecision.Skip
        }
        return HotReloadReminderDecision.Prompt(
            targets = stale,
            signature = signature,
        )
    }

    fun formatVersionDelta(loadedVersionCode: Long, currentVersionCode: Int): String? = when {
        loadedVersionCode > 0L && loadedVersionCode != currentVersionCode.toLong() ->
            "v$loadedVersionCode → v$currentVersionCode"
        loadedVersionCode > 0L -> "v$loadedVersionCode"
        else -> null
    }
}

@Immutable
data class HotReloadReminderUiState(
    val visible: Boolean = false,
    val targets: List<XposedPrefsBridge.HookTargetSnapshot> = emptyList(),
    val signature: String? = null,
    val isReloading: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * 模块更新后未热重载提醒对话框（基于 Miuix `GlassDialog`）。
 *
 * 背景材质跟随「背景模糊」设定：开启模糊时采样全局弹窗背景源呈现液态玻璃，
 * 关闭模糊或不支持 RuntimeShader 时自动回退为不透明纯色面板。
 */
@Composable
fun HotReloadReminderDialogMiuix(
    show: Boolean,
    targets: List<XposedPrefsBridge.HookTargetSnapshot>,
    currentVersionCode: Int,
    isReloading: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirmHotReload: () -> Unit,
) {
    LazySheetMount(show = show) { onDismissFinished ->
        HotReloadReminderDialogMounted(
            show = show,
            targets = targets,
            currentVersionCode = currentVersionCode,
            isReloading = isReloading,
            errorMessage = errorMessage,
            onDismiss = onDismiss,
            onDismissFinished = onDismissFinished,
            onConfirmHotReload = onConfirmHotReload,
        )
    }
}

@Composable
private fun HotReloadReminderDialogMounted(
    show: Boolean,
    targets: List<XposedPrefsBridge.HookTargetSnapshot>,
    currentVersionCode: Int,
    isReloading: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
    onConfirmHotReload: () -> Unit,
) {
    var cachedTargets by remember { mutableStateOf(targets) }
    if (targets.isNotEmpty()) {
        cachedTargets = targets
    }
    val displayTargets = targets.ifEmpty { cachedTargets }
    val hasFailed = displayTargets.any { it.state == XposedPrefsBridge.HookTargetState.FAILED }
    val allFailed = displayTargets.isNotEmpty() &&
        displayTargets.all { it.state == XposedPrefsBridge.HookTargetState.FAILED }

    val backdrop = PopupBackdropHolder.current
    val isDark = colorScheme.background.luminance() < 0.5f
    val rowContainerColor = colorScheme.onBackground.copy(alpha = if (isDark) 0.08f else 0.05f)
    val warnTint = if (isDark) Color(0xFFE5A93B) else Color(0xFFB4690E)
    val errorTint = colorScheme.error

    GlassDialog(
        show = show,
        backdrop = backdrop,
        title = stringResource(R.string.shell_hot_reload_reminder_title),
        summary = stringResource(
            if (hasFailed) {
                R.string.shell_hot_reload_reminder_summary_failed
            } else {
                R.string.shell_hot_reload_reminder_summary
            },
        ),
        onDismissRequest = { if (!isReloading) onDismiss() },
        onDismissFinished = onDismissFinished,
    ) {
        if (displayTargets.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (target in displayTargets) {
                    val isFailed = target.state == XposedPrefsBridge.HookTargetState.FAILED
                    val badgeColor = if (isFailed) errorTint else warnTint
                    val displayName = when (target.processName) {
                        "system", "android" -> stringResource(R.string.shell_hot_reload_target_system)
                        "com.miui.powerkeeper" -> stringResource(R.string.shell_hot_reload_target_powerkeeper)
                        else -> target.processName
                    }
                    val versionDelta = HotReloadReminderPolicy.formatVersionDelta(
                        loadedVersionCode = target.loadedVersionCode,
                        currentVersionCode = currentVersionCode,
                    )
                    val subtitle = if (versionDelta != null) {
                        "${target.processName} · $versionDelta"
                    } else {
                        target.processName
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(rowContainerColor)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = displayName,
                                color = colorScheme.onBackground,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = subtitle,
                                color = colorScheme.onSurfaceVariantSummary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = stringResource(
                                if (isFailed) {
                                    R.string.shell_hot_reload_state_failed
                                } else {
                                    R.string.shell_hot_reload_state_stale
                                },
                            ),
                            color = badgeColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(badgeColor.copy(alpha = if (isDark) 0.18f else 0.12f))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = txt(errorMessage),
                color = errorTint,
                fontSize = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
            )
        }

        val primaryLabel = when {
            isReloading -> stringResource(R.string.shell_hot_reload_reloading)
            errorMessage != null || allFailed -> stringResource(R.string.shell_hot_reload_retry)
            else -> stringResource(R.string.shell_hot_reload_now)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = onDismiss,
                enabled = !isReloading,
                role = GlassDialogButtonRole.Normal,
                insideMargin = PaddingValues(horizontal = 12.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = stringResource(R.string.shell_update_later),
                    style = MiuixTheme.textStyles.button,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            GlassDialogButton(
                onClick = onConfirmHotReload,
                enabled = !isReloading,
                role = GlassDialogButtonRole.Primary,
                insideMargin = PaddingValues(horizontal = 12.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = primaryLabel,
                    style = MiuixTheme.textStyles.button,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
