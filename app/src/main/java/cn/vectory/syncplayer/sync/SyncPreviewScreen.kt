package cn.vectory.syncplayer.sync

import androidx.activity.compose.BackHandler
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.ui.util.formatFileSize
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import cn.vectory.syncplayer.ui.theme.MotionTokens
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.ui.glass.GlassScaffold
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.currentGlassSource
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.glass.GlassAlertDialog
import cn.vectory.syncplayer.ui.glass.GlassDropdownMenu
import cn.vectory.syncplayer.ui.components.DetailCard
import cn.vectory.syncplayer.ui.components.ErrorBanner
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.util.groupSha256Fingerprint
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * D1（ora-2）：终态语义修正 ——
 *  - 移除误导性「同步已完成」卡：Finished 按 outcome 分卡，失败/取消绝不显示成功。
 *  - 失败与部分失败提供「重新扫描」恢复入口；dismiss 错误不复活旧计划。
 *  - 含删除项的计划先弹确认对话框，列明下载数/删除数。
 *
 * 合并计划（ADR-049）：不再区分下载/删除两个 Tab —— 一次扫描的三组动作
 * （两端永久删除 / 移除本机副本 / 下载）同列展示、整份提交，
 * 由引擎按「先删后传」的顺序在一个运行里执行。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncPreviewScreen(
    viewModel: SyncPreviewViewModel = hiltViewModel(),
    onBack: () -> Unit,
    onBackgroundSyncRequested: () -> Unit = {},
    onNavigateToRelation: (relationId: Long) -> Unit = {},
    fingerprint: HostFingerprint? = null,
) {
    val previewState = viewModel.state.collectAsStateWithLifecycle()
    val state by previewState
    val toDownload by viewModel.toDownload.collectAsStateWithLifecycle()
    val toDelete by viewModel.toDelete.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val pendingExecuteConfirm by viewModel.pendingExecuteConfirm.collectAsStateWithLifecycle()
    val allRelations by viewModel.allRelations.collectAsStateWithLifecycle()
    val currentRelationName by viewModel.currentRelationName.collectAsStateWithLifecycle()
    val notifySubmission by rememberUpdatedState(onBackgroundSyncRequested)
    LaunchedEffect(viewModel) {
        viewModel.backgroundSyncRequests.collect { notifySubmission() }
    }
    var isNavigatingBack by remember { mutableStateOf(false) }
    var showRelationDropdown by remember { mutableStateOf(false) }
    val navigateBack: () -> Unit = {
        if (!isNavigatingBack) {
            isNavigatingBack = true
            onBack()
        }
    }

    val readyPlan = state as? SyncPreviewState.Ready

    // Keep system and app-bar back behavior identical. A running sync is stopped only by
    // the explicit Stop control so leaving this preview is never a destructive side effect.
    BackHandler(enabled = !isNavigatingBack, onBack = navigateBack)

    GlassScaffold(
        topBar = {
            Column {
                TopAppBar(
                    windowInsets = WindowInsets(0),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = {
                        Box {
                            Row(
                                modifier = Modifier.clickable { showRelationDropdown = !showRelationDropdown },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(currentRelationName.ifEmpty { stringResource(R.string.sync_preview_title) })
                                Icon(
                                    Icons.Default.ArrowDropDown,
                                    contentDescription = stringResource(R.string.sync_preview_switch_relation),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            GlassDropdownMenu(
                                expanded = showRelationDropdown,
                                onDismissRequest = { showRelationDropdown = false }
                            ) {
                                allRelations.forEach { relation ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                relation.name,
                                                fontWeight = if (relation.id == viewModel.relationId) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        onClick = {
                                            showRelationDropdown = false
                                            if (relation.id != viewModel.relationId) {
                                                onNavigateToRelation(relation.id)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = navigateBack,
                            enabled = !isNavigatingBack
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.common_back)
                            )
                        }
                    }
                )
                error?.let { failure ->
                    ErrorBanner(
                        message = stringResource(
                            when (failure) {
                                SyncPreviewError.Busy -> R.string.sync_preview_busy
                                SyncPreviewError.AnotherSyncRunning -> R.string.sync_preview_another_sync_running
                                is SyncPreviewError.Failure -> syncPreviewErrorResource(failure.code)
                            }
                        ),
                        onDismiss = { viewModel.clearError() },
                    )
                }
                fingerprint?.let { HostFingerprintCard(it) }
            }
        },
        bottomBar = {
            SyncPreviewActions(
                state = state,
                onBack = navigateBack,
                onScan = viewModel::loadPreview,
                onStop = viewModel::cancelSync,
                onExecute = { viewModel.requestExecute() },
            )
        },
    ) { paddingValues ->
        PreviewTransition(state) { s ->
            when (s) {
                is SyncPreviewState.Scanning -> SyncWaiting(paddingValues, R.string.sync_notif_private_scanning)
                is SyncPreviewState.ScanFailed -> {
                    FullScreenError(
                        message = s.issue.code?.let { stringResource(syncPreviewErrorResource(it)) }
                            ?: scanIssueMessage(s.issue.kind),
                        onRetry = { viewModel.loadPreview() },
                        modifier = Modifier.padding(paddingValues)
                    )
                }
                SyncPreviewState.Idle -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayCircleOutline,
                                contentDescription = stringResource(R.string.sync_preview_hint),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(R.string.sync_preview_hint),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                SyncPreviewState.NoChanges,
                is SyncPreviewState.NoExecutableActions,
                SyncPreviewState.ReviewRequired -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        val reviewRequired = s == SyncPreviewState.ReviewRequired
                        OutcomeCard(
                            detail = (s as? SyncPreviewState.NoExecutableActions)?.diff?.let {
                                stringResource(R.string.plan_review_diff, it.added, it.changed, it.gone, it.carried)
                            },
                            containerColor = if (reviewRequired) MaterialTheme.colorScheme.errorContainer
                            else MaterialTheme.colorScheme.primaryContainer,
                            icon = if (reviewRequired) Icons.Default.Warning else Icons.Default.CheckCircle,
                            iconTint = if (reviewRequired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            title = stringResource(
                                when (s) {
                                    SyncPreviewState.NoChanges -> R.string.sync_preview_up_to_date
                                    SyncPreviewState.ReviewRequired -> R.string.plan_review_required
                                    else -> R.string.sync_preview_no_executable_actions
                                }
                            ),
                        )
                    }
                }
                is SyncPreviewState.Ready -> SyncActionList(
                    viewModel = viewModel,
                    previewState = previewState,
                    planId = s.planId,
                    downloads = toDownload,
                    deletions = toDelete,
                    contentPadding = paddingValues,
                )
                is SyncPreviewState.Running,
                is SyncPreviewState.Cancelling -> RunningContent(
                    paddingValues = paddingValues,
                    progress = viewModel.progress,
                    stopping = s is SyncPreviewState.Cancelling
                )
                is SyncPreviewState.Finished -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        when (s.result.outcome) {
                            SyncRunOutcome.SUCCESS -> OutcomeCard(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                icon = Icons.Default.CheckCircle,
                                iconTint = MaterialTheme.colorScheme.primary,
                                title = stringResource(R.string.sync_preview_completed),
                            )
                            SyncRunOutcome.PARTIAL_FAILED -> OutcomeCard(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                icon = Icons.Default.Warning,
                                iconTint = MaterialTheme.colorScheme.error,
                                title = s.result.counts?.summary() ?: stringResource(
                                    R.string.sync_preview_result_partial_failed, s.result.failedFiles, s.result.completedFiles
                                ),
                                detail = s.result.errorCode?.let { code ->
                                    when (code) {
                                        SyncErrorCode.REMOTE_DELETE_FAILED -> stringResource(R.string.sync_run_remote_uncertain)
                                        SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
                                        SyncErrorCode.SCAN_INCOMPLETE,
                                        SyncErrorCode.STORAGE_UNAVAILABLE ->
                                            stringResource(syncPreviewErrorResource(code))
                                        else -> null
                                    }
                                },
                            )
                            SyncRunOutcome.FAILED -> OutcomeCard(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                icon = Icons.Default.ErrorOutline,
                                iconTint = MaterialTheme.colorScheme.error,
                                // UNKNOWN has no scan-style explanation ("check failed, retry"); the
                                // execution result wording is the honest one for a failed run.
                                title = s.result.errorCode?.takeIf { it != SyncErrorCode.UNKNOWN }
                                    ?.let { stringResource(syncPreviewErrorResource(it)) }
                                    ?: stringResource(R.string.sync_preview_result_failed),
                            )
                            SyncRunOutcome.CANCELLED -> OutcomeCard(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                icon = Icons.Default.Cancel,
                                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                                title = stringResource(R.string.sync_preview_result_cancelled),
                                detail = s.result.counts?.takeIf { it.done > 0 || it.uncertain > 0 }?.summary(),
                            )
                        }
                    }
                }
                is SyncPreviewState.Submitting -> SyncWaiting(paddingValues, R.string.sync_preview_preparing)
            }
        }
    }

    SyncPlanReviewDialog(
        ready = readyPlan,
        reviewId = pendingExecuteConfirm,
        onConfirm = { viewModel.confirmExecute(it) },
        onDismiss = viewModel::dismissExecuteConfirm,
    )

}

/**
 * 已信任 SSH 主机指纹卡片：文本由本页拼装，容器是无业务类型的 [DetailCard]。
 */
@Composable
private fun HostFingerprintCard(fingerprint: HostFingerprint, modifier: Modifier = Modifier) {
    val acceptedAt = remember(fingerprint.acceptedAtEpochMs) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.getDefault())
            .format(Date(fingerprint.acceptedAtEpochMs))
    }
    DetailCard(modifier = modifier) {
        Text(
            stringResource(R.string.source_fingerprint_trusted, fingerprint.host, fingerprint.port),
            style = MaterialTheme.typography.labelLarge,
        )
        Text(
            stringResource(
                R.string.source_fingerprint_value,
                fingerprint.keyAlgo,
                groupSha256Fingerprint(fingerprint.sha256Fingerprint),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.source_fingerprint_accepted_at, acceptedAt),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.source_fingerprint_rotation),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncPreviewActions(
    state: SyncPreviewState,
    onBack: () -> Unit,
    onScan: () -> Unit,
    onStop: () -> Unit,
    onExecute: () -> Unit,
) {
    // 扫描失败时正文已有重试入口；提交与停止期间不可再发起操作。
    if (state is SyncPreviewState.ScanFailed || state is SyncPreviewState.Submitting ||
        state is SyncPreviewState.Cancelling
    ) return
    FlowRow(
        modifier = Modifier.fillMaxWidth().windowInsetsPadding(
            WindowInsets.safeDrawing.union(WindowInsets.ime)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
        ).padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (state) {
            is SyncPreviewState.Running, is SyncPreviewState.Scanning ->
                SyncGlassAction(R.string.common_stop, Icons.Default.Stop, onStop, danger = true)
            is SyncPreviewState.Ready -> {
                SyncGlassAction(R.string.sync_preview_rescan, Icons.Default.Refresh, onScan, secondary = true)
                val permanent = state.summary.permanentCount > 0
                SyncGlassAction(
                    executeLabel(state.summary),
                    if (permanent) Icons.Default.DeleteForever else Icons.Default.Sync,
                    onExecute, danger = permanent, enabled = !state.summary.isEmpty,
                )
            }
            SyncPreviewState.Idle -> SyncGlassAction(R.string.sync_preview_button, Icons.Default.Search, onScan)
            else -> {
                SyncGlassAction(R.string.sync_preview_done, Icons.Default.Check, onBack, secondary = true)
                SyncGlassAction(R.string.sync_preview_rescan, Icons.Default.Refresh, onScan)
            }
        }
    }
}

@Composable
private fun SyncGlassAction(
    label: Int,
    icon: ImageVector,
    onClick: () -> Unit,
    danger: Boolean = false,
    secondary: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val ink = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        danger -> colors.error
        secondary -> colors.onSurface
        else -> colors.primary
    }
    val accent = if (secondary || !enabled) Color.Transparent else ink.copy(alpha = .14f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .95f else 1f, label = "syncActionPress")
    val sheen = Brush.verticalGradient(
        0f to Color.White.copy(alpha = .35f),
        .45f to Color.Transparent,
        .85f to accent,
        1f to Color.White.copy(alpha = .16f),
    )
    Row(
        modifier = Modifier.widthIn(min = 120.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glassSurface(GlassRole.Floating, GlassTokens.islandRadius, currentGlassSource(), accent)
            .background(sheen)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interaction, onClick = onClick)
            .heightIn(min = 56.dp).padding(horizontal = 22.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(22.dp))
        Text(stringResource(label), color = ink, style = MaterialTheme.typography.titleMedium)
    }
}

internal val PlanReviewSummaryKey = SemanticsPropertyKey<PlanSummary>("SyncPlanReviewSummary")

@Composable
internal fun SyncPlanReviewDialog(
    ready: SyncPreviewState.Ready?,
    reviewId: Long?,
    onConfirm: (Long) -> Unit,
    onDismiss: (Long) -> Unit,
) {
    if (ready == null || reviewId != ready.planId) return
    val summary = ready.summary
    // deleteCount 是全部删除类动作的合计，减去两端永久删除即「移除本机副本」。
    val mirror = summary.deleteCount - summary.permanentCount
    val permanent = summary.permanentCount
    GlassAlertDialog(
        onDismissRequest = { onDismiss(ready.planId) },
        title = { Text(stringResource(R.string.sync_preview_confirm_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.semantics { this[PlanReviewSummaryKey] = summary },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(
                    R.string.plan_review_counts, summary.downloadCount, mirror, permanent,
                ))
                summary.diff?.let { diff ->
                    Text(stringResource(R.string.plan_review_diff, diff.added, diff.changed, diff.gone, diff.carried))
                }
                if (permanent > 0) Text(stringResource(R.string.plan_delete_permanent))
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(ready.planId) }) {
                Text(stringResource(executeLabel(summary)))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss(ready.planId) }) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}


internal fun syncPreviewErrorResource(code: SyncErrorCode): Int = syncErrorResources(code).previewIssue

@Composable
private fun scanIssueMessage(kind: SyncPreviewIssue): String = when (kind) {
    SyncPreviewIssue.AUTH -> stringResource(R.string.sync_preview_issue_auth)
    SyncPreviewIssue.PATH -> stringResource(R.string.sync_preview_issue_path)
    SyncPreviewIssue.NETWORK -> stringResource(R.string.sync_preview_issue_network)
    SyncPreviewIssue.SCAN_INCOMPLETE -> stringResource(R.string.sync_preview_issue_scan_incomplete)
    SyncPreviewIssue.STORAGE -> stringResource(R.string.sync_preview_issue_storage)
    SyncPreviewIssue.UNKNOWN -> stringResource(R.string.sync_preview_issue_unknown)
}

@Composable
private fun RunCounts.summary(): String =
    stringResource(R.string.run_partial_counts, done, held, failed, uncertain, notStarted)

@Composable
private fun OutcomeCard(
    containerColor: Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    detail: String? = null,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            if (detail != null) {
                Spacer(Modifier.height(8.dp))
                Text(detail)
            }

        }
    }
}

@Composable
private fun SyncPlanSummaryCard(summary: String) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = summary,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

/**
 * 计划摘要：按「永久删除 / 移除本机副本 / 下载」分段拼接，空段省略。
 * [permanentSize] 是 [deleteSize] 的子集，两段各自计数、不重复相加。
 */
@Composable
private fun planSummaryText(summary: PlanSummary): String = when {
    summary.isEmpty -> stringResource(R.string.sync_preview_no_executable_actions)
    else -> buildList {
        if (summary.permanentCount > 0) {
            add(
                stringResource(
                    R.string.sync_preview_delete_summary,
                    summary.permanentCount,
                    formatFileSize(summary.permanentSize)
                )
            )
        }
        val mirror = summary.deleteCount - summary.permanentCount
        if (mirror > 0) {
            add(
                stringResource(
                    R.string.sync_preview_remove_local_summary,
                    mirror,
                    formatFileSize(summary.deleteSize - summary.permanentSize)
                )
            )
        }
        if (summary.downloadCount > 0) {
            add(
                stringResource(
                    R.string.sync_preview_download_only_summary,
                    summary.downloadCount,
                    formatFileSize(summary.downloadSize)
                )
            )
        }
    }.joinToString(" ")
}

/** 计划里删除类动作的组合。 */
private enum class DeleteMix { NONE, LOCAL_ONLY, PERMANENT_ONLY, LOCAL_AND_PERMANENT }

/** 执行按钮/确认按钮文案：按计划里实际存在的动作组合选择。 */
internal fun executeLabel(summary: PlanSummary?): Int {
    val hasDownload = (summary?.downloadCount ?: 0) > 0
    val mix = if (summary == null) {
        DeleteMix.NONE
    } else {
        deleteMix(hasPermanent = summary.permanentCount > 0, hasLocal = summary.deleteCount > summary.permanentCount)
    }
    return if (hasDownload) {
        when (mix) {
            DeleteMix.NONE -> R.string.sync_preview_confirm_download
            DeleteMix.LOCAL_ONLY -> R.string.sync_preview_confirm_download_and_remove
            DeleteMix.PERMANENT_ONLY -> R.string.sync_preview_confirm_download_and_delete
            DeleteMix.LOCAL_AND_PERMANENT -> R.string.sync_preview_confirm_all
        }
    } else {
        when (mix) {
            DeleteMix.NONE -> R.string.sync_preview_confirm_download
            DeleteMix.LOCAL_ONLY -> R.string.sync_preview_confirm_remove_local
            DeleteMix.PERMANENT_ONLY -> R.string.sync_preview_confirm_delete
            DeleteMix.LOCAL_AND_PERMANENT -> R.string.sync_preview_confirm_remove_and_delete
        }
    }
}

private fun deleteMix(hasPermanent: Boolean, hasLocal: Boolean): DeleteMix = when {
    hasPermanent && hasLocal -> DeleteMix.LOCAL_AND_PERMANENT
    hasPermanent -> DeleteMix.PERMANENT_ONLY
    hasLocal -> DeleteMix.LOCAL_ONLY
    else -> DeleteMix.NONE
}

/** 删除警告卡：两端永久删除不可撤销，优先于「移除后无法重新下载」的提示。 */
@Composable
private fun SyncDeleteWarningCard(summary: PlanSummary) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = stringResource(R.string.sync_preview_warning),
                tint = MaterialTheme.colorScheme.error
            )
            Text(
                text = stringResource(
                    if (summary.permanentCount > 0) R.string.sync_preview_delete_warning
                    else R.string.sync_preview_remove_local_warning
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

/**
 * 合并动作列表：按引擎执行顺序分段（两端永久删除 → 移除本机副本 → 下载），
 * 只读展示，所有分组随同一份计划提交。
 */
@Composable
private fun SyncActionList(
    viewModel: SyncPreviewViewModel,
    previewState: State<SyncPreviewState>,
    planId: Long,
    downloads: List<SyncAction>,
    deletions: List<SyncAction>,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val changed = viewModel.changedActions.collectAsStateWithLifecycle()
    val permanent = deletions.filter { it.type == SyncActionType.DELETE_BOTH }
    val mirror = deletions.filter { it.type == SyncActionType.DELETE_LOCAL }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "summary") {
            val ready = previewState.value as? SyncPreviewState.Ready
            if (ready?.planId == planId) {
                val diff = ready.summary.diff
                val summary = planSummaryText(ready.summary)
                if (diff?.hasChanges == true) {
                    SyncPlanSummaryCard(
                        stringResource(R.string.sync_plan_updated, diff.added, diff.changed, diff.gone) + "\n" + summary
                    )
                } else {
                    SyncPlanSummaryCard(summary)
                }
                if (ready.summary.deleteCount > 0) {
                    SyncDeleteWarningCard(ready.summary)
                }
            }
        }
        actionSection(R.string.sync_preview_section_permanent, permanent, changed)
        actionSection(R.string.sync_preview_section_local, mirror, changed)
        actionSection(R.string.sync_preview_section_download, downloads, changed)
    }
}

private fun LazyListScope.actionSection(
    titleRes: Int,
    actions: List<SyncAction>,
    changed: State<Set<String>>,
) {
    if (actions.isEmpty()) return
    item(key = "section-$titleRes") {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)
        )
    }
    items(actions, key = { it.selectionKey }) { action ->
        SyncActionItem(action, changed = action.selectionKey in changed.value)
    }
}

@Composable
internal fun SyncActionItem(
    action: SyncAction,
    changed: Boolean = false,
) {
    val isDownload = action.type == SyncActionType.DOWNLOAD
    // 移除本机副本 = 保留远端；两端永久删除 = 本机与远端都删，用不同图标提示不可撤销。
    val isPermanent = action.type == SyncActionType.DELETE_BOTH
    ListItem(
        modifier = Modifier.heightIn(min = 48.dp),
        headlineContent = {
            Text(
                text = action.relativePath.substringAfterLast('/'),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (!isDownload && !isPermanent) TextDecoration.LineThrough else null
            )
        },
        supportingContent = {
            Text(
                text = if (changed) stringResource(R.string.plan_row_changed, action.relativePath)
                else action.relativePath,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall
            )
        },
        leadingContent = {
            Icon(
                imageVector = when {
                    isDownload -> Icons.Default.Download
                    isPermanent -> Icons.Default.DeleteForever
                    else -> Icons.Default.Delete
                },
                contentDescription = stringResource(
                    when {
                        isDownload -> R.string.sync_preview_content_desc_download
                        isPermanent -> R.string.sync_preview_content_desc_delete_both
                        else -> R.string.sync_preview_content_desc_delete
                    }
                ),
                tint = if (isDownload) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        },
        trailingContent = {
            Text(
                text = formatFileSize(action.fileSize),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    )
}

@Composable
internal fun PreviewTransition(state: SyncPreviewState, content: @Composable (SyncPreviewState) -> Unit) {
    AnimatedContent(
        targetState = state,
        modifier = Modifier.fillMaxSize(),
        contentKey = {
            when (it) {
                is SyncPreviewState.Running -> it.runId
                is SyncPreviewState.Cancelling -> it.runId
                else -> it::class
            }
        },
        transitionSpec = {
            val spec = tween<Float>(MotionTokens.FastMs, easing = MotionTokens.StandardEasing)
            (fadeIn(spec) togetherWith fadeOut(spec)).using(null)
        },
        label = "sync preview",
    ) { page -> content(page) }
}
