package cn.vectory.syncplayer.sync

import androidx.activity.compose.BackHandler
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.ui.util.formatFileSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.ui.components.DetailCard
import cn.vectory.syncplayer.ui.components.ErrorBanner
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.util.groupSha256Fingerprint
import kotlinx.coroutines.flow.StateFlow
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
 * （两端永久删除 / 移除本机副本 / 下载）同列展示、一次勾选、一次确认提交，
 * 由引擎按「先删后传」的顺序在一个运行里执行。
 *
 *  - 仅状态驱动适配 + 确认对话框；复用既有组件与样式，不做视觉重设计。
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
    var isNavigatingBack by remember { mutableStateOf(false) }
    var showRelationDropdown by remember { mutableStateOf(false) }
    val navigateBack: () -> Unit = {
        if (!isNavigatingBack) {
            isNavigatingBack = true
            onBack()
        }
    }

    val readyPlan = state as? SyncPreviewState.Ready
    val isRunning = state is SyncPreviewState.Running || state is SyncPreviewState.Cancelling

    // D3: Submitting 亦为忙态 —— 重新预览按钮禁用（VM 同步拒绝，双层守卫）。
    val busy = isRunning || state is SyncPreviewState.Submitting

    // Keep system and app-bar back behavior identical. A running sync is stopped only by
    // the explicit Stop control so leaving this preview is never a destructive side effect.
    BackHandler(enabled = !isNavigatingBack, onBack = navigateBack)

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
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
                            DropdownMenu(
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
            BottomAppBar(
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = {
                            if (state is SyncPreviewState.Running) {
                                viewModel.cancelSync()
                            } else {
                                onBack()
                            }
                        },
                        enabled = state !is SyncPreviewState.Cancelling
                    ) {
                        Text(
                            if (isRunning) stringResource(R.string.common_stop)
                            else stringResource(R.string.common_cancel)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { viewModel.loadPreview() },
                        enabled = state !is SyncPreviewState.Scanning && !busy
                    ) {
                        if (state is SyncPreviewState.Scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        } else {
                            Text(stringResource(R.string.sync_preview_button))
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    // 计划含两端永久删除时用危险色，提示该操作不可撤销。
                    val destructive = (readyPlan?.summary?.permanentCount ?: 0) > 0
                    Button(
                        onClick = {
                            if (viewModel.requestExecute()) onBackgroundSyncRequested()
                        },
                        enabled = readyPlan?.summary?.isEmpty == false,
                        colors = if (destructive) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        }
                    ) {
                        if (isRunning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = if (destructive) {
                                    MaterialTheme.colorScheme.onError
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                            )
                        } else {
                            Text(stringResource(executeLabel(readyPlan?.summary)))
                        }
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                }
            }
        },
    ) { paddingValues ->
        when (val s = state) {
            is SyncPreviewState.Scanning -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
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
            SyncPreviewState.NoChanges, SyncPreviewState.NoExecutableActions, SyncPreviewState.ReviewRequired -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    contentAlignment = Alignment.Center
                ) {
                    val reviewRequired = s == SyncPreviewState.ReviewRequired
                    OutcomeCard(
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
                        showRescan = true,
                        onRescan = { viewModel.loadPreview() }
                    )
                }
            }
            is SyncPreviewState.Ready -> SyncActionList(
                viewModel = viewModel,
                previewState = previewState,
                planId = s.planId,
                downloads = toDownload,
                deletions = toDelete,
                modifier = Modifier.padding(paddingValues),
            )
            is SyncPreviewState.Running -> RunningContent(
                paddingValues = paddingValues,
                progress = viewModel.progress
            )
            is SyncPreviewState.Cancelling -> RunningContent(
                paddingValues = paddingValues,
                progress = viewModel.progress,
                stopping = true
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
                            showRescan = true,
                            onRescan = { viewModel.loadPreview() }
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
                                    SyncErrorCode.STORAGE_UNAVAILABLE -> stringResource(syncPreviewErrorResource(code))
                                    else -> null
                                }
                            },
                            showRescan = true,
                            onRescan = { viewModel.loadPreview() }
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
                            showRescan = true,
                            onRescan = { viewModel.loadPreview() }
                        )
                        SyncRunOutcome.CANCELLED -> OutcomeCard(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            icon = Icons.Default.Cancel,
                            iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                            title = stringResource(R.string.sync_preview_result_cancelled),
                            detail = s.result.counts?.takeIf { it.done > 0 || it.uncertain > 0 }?.summary(),
                            showRescan = true,
                            onRescan = { viewModel.loadPreview() }
                        )
                    }
                }
            }
            is SyncPreviewState.Submitting -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
        }
    }

    SyncPlanReviewDialog(
        ready = readyPlan,
        reviewId = pendingExecuteConfirm,
        onConfirm = {
            if (viewModel.confirmExecute(it)) onBackgroundSyncRequested()
        },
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
    AlertDialog(
        onDismissRequest = { onDismiss(ready.planId) },
        title = { Text(stringResource(R.string.sync_preview_confirm_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.semantics { this[PlanReviewSummaryKey] = summary },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(
                    R.string.plan_review_counts, summary.downloadCount, mirror, permanent, summary.retainedCount,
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

/**
 * 运行/取消中的内容。[progress] 以 StateFlow 传入并在本 Composable 内订阅：
 * 高频进度只重组这一块，不重组 [SyncPreviewScreen] 顶层。
 *
 * 下载（DOWNLOADING）与删除（DELETING）阶段渲染进度卡：删除阶段只有文件计数、没有字节进度，
 * 卡片显示阶段标签而不是字节行；其余准备阶段显示不定进度 + 阶段文案。
 */
@Composable
internal fun RunningContent(
    progress: StateFlow<SyncProgress>,
    paddingValues: PaddingValues,
    stopping: Boolean = false
) {
    val snapshot by progress.collectAsStateWithLifecycle()
    val deleting = snapshot.phase == SyncPhase.DELETING && !stopping
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues),
        contentAlignment = Alignment.Center
    ) {
        if (snapshot.phase == SyncPhase.DOWNLOADING || deleting) {
            SyncProgressCard(
                completedFiles = snapshot.completedFiles,
                totalFiles = snapshot.totalFiles,
                transferredBytes = snapshot.transferredBytes,
                totalBytes = snapshot.totalBytes,
                activeDownloads = snapshot.activeDownloads,
                speedBytesPerSec = snapshot.speedBytesPerSec,
                stageLabel = if (deleting) stringResource(R.string.sync_preview_deleting) else null,
                showBytes = !deleting
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator()
                Text(
                    text = stringResource(
                        when {
                            stopping -> R.string.sync_preview_stopping
                            snapshot.phase == SyncPhase.DELETING -> R.string.sync_preview_deleting
                            else -> R.string.sync_preview_preparing
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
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
    showRescan: Boolean,
    onRescan: () -> Unit,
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
            if (showRescan) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onRescan) {
                    Text(stringResource(R.string.sync_preview_rescan))
                }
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
    summary.isEmpty -> stringResource(R.string.sync_preview_nothing_selected)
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
 * 每段一个小标题，行可逐个勾选；全选/全不选作用于整份计划。
 */
@Composable
private fun SyncActionList(
    viewModel: SyncPreviewViewModel,
    previewState: State<SyncPreviewState>,
    planId: Long,
    downloads: List<SyncAction>,
    deletions: List<SyncAction>,
    modifier: Modifier = Modifier,
) {
    val excluded = viewModel.excludedActions.collectAsStateWithLifecycle()
    val changed = viewModel.changedActions.collectAsStateWithLifecycle()
    val onSelectionChange = remember(viewModel, planId) {
        { key: String, selected: Boolean -> viewModel.setActionSelected(planId, key, selected) }
    }
    val permanent = deletions.filter { it.type == SyncActionType.DELETE_BOTH }
    val mirror = deletions.filter { it.type == SyncActionType.DELETE_LOCAL }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 8.dp),
    ) {
        item(key = "summary") {
            val ready = previewState.value as? SyncPreviewState.Ready
            if (ready?.planId == planId) {
                SyncPlanSummaryCard(planSummaryText(ready.summary))
                if (ready.summary.deleteCount > 0) {
                    SyncDeleteWarningCard(ready.summary)
                }
            }
        }
        item(key = "selection-controls") {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = { viewModel.setAllActionsSelected(planId, true) }) {
                    Text(stringResource(R.string.sync_preview_select_all))
                }
                TextButton(onClick = { viewModel.setAllActionsSelected(planId, false) }) {
                    Text(stringResource(R.string.sync_preview_select_none))
                }
            }
        }
        actionSection(R.string.sync_preview_section_permanent, permanent, excluded, onSelectionChange, changed)
        actionSection(R.string.sync_preview_section_local, mirror, excluded, onSelectionChange, changed)
        actionSection(R.string.sync_preview_section_download, downloads, excluded, onSelectionChange, changed)
    }
}

private fun LazyListScope.actionSection(
    titleRes: Int,
    actions: List<SyncAction>,
    excluded: State<Set<String>>,
    onSelectionChange: (String, Boolean) -> Unit,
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
        SyncActionItem(action, excluded, onSelectionChange, changed = action.selectionKey in changed.value)
    }
}

@Composable
private fun SyncActionItem(
    action: SyncAction,
    excluded: State<Set<String>>,
    onSelectionChange: (String, Boolean) -> Unit,
    changed: Boolean = false,
) {
    val key = action.selectionKey
    val checked by remember(excluded, key) {
        derivedStateOf(structuralEqualityPolicy()) { key !in excluded.value }
    }
    val isDownload = action.type == SyncActionType.DOWNLOAD
    // 移除本机副本 = 保留远端；两端永久删除 = 本机与远端都删，用不同图标提示不可撤销。
    val isPermanent = action.type == SyncActionType.DELETE_BOTH
    ListItem(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Checkbox) { onSelectionChange(key, it) },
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = checked, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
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
            }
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
private fun SyncProgressCard(
    completedFiles: Int,
    totalFiles: Int,
    transferredBytes: Long,
    totalBytes: Long,
    activeDownloads: List<ActiveDownload>,
    speedBytesPerSec: Long = 0,
    stageLabel: String? = null,
    showBytes: Boolean = true
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (stageLabel != null) {
                Text(
                    text = stageLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            val overallProgress = if (totalFiles > 0) completedFiles.toFloat() / totalFiles else 0f
            LinearProgressIndicator(
                progress = { overallProgress },
                modifier = Modifier.fillMaxWidth(),
                gapSize = 0.dp,
                drawStopIndicator = {}
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val remaining = totalFiles - completedFiles
                Text(
                    text = stringResource(R.string.sync_preview_completed_files, completedFiles, totalFiles),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.sync_preview_remaining, remaining),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (showBytes) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${formatFileSize(transferredBytes)} / ${formatFileSize(totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (totalBytes > 0) {
                        Text(
                            text = "%.0f%%".format(transferredBytes.toDouble() / totalBytes * 100),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (activeDownloads.isNotEmpty()) {
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.sync_preview_downloading, activeDownloads.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (speedBytesPerSec > 0) {
                        Text(
                            text = "${formatSpeed(speedBytesPerSec)}/s",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                activeDownloads.forEach { download ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            progress = { download.progress },
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = download.fileName,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (download.progress > 0) {
                            Text(
                                text = "%.0f%%".format(download.progress * 100),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1024L * 1024 * 1024 -> "%.1fGB".format(bytesPerSec / (1024.0 * 1024 * 1024))
    bytesPerSec >= 1024L * 1024 -> "%.1fMB".format(bytesPerSec / (1024.0 * 1024))
    bytesPerSec >= 1024L -> "%.0fKB".format(bytesPerSec / 1024.0)
    else -> "${bytesPerSec}B"
}
