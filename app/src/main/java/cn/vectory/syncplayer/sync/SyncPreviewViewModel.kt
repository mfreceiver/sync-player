package cn.vectory.syncplayer.sync

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// ===========================================================================
// D1（ora-2）：互斥单状态机 —— 「同步结束」不再等于「同步成功」。
//
//  - Finished 携带真实 outcome（SUCCESS/PARTIAL_FAILED/FAILED/CANCELLED），
//    进程中断等非用户取消路径一律归 FAILED 类，不伪装成取消或成功。
//  - 计划单次消费：进入执行（Submitting）时 Ready 计划同步消费，之后绝不
//    回退 Ready；Submitting 任何失败（relation 缺失 / setPendingTask 抛错 /
//    服务启动抛错）都进入 Finished(FAILED)。pending 已写但服务未启动时
//    尽力 consumePendingTask 回收；回收失败不掩盖为可重放，恢复一律重新扫描。
//  - 跨操作失效：generation 代次先于 cancel 递增；扫描返回/异常/finally 均
//    校验 requestId + 模式快照 + 代次；旧 activeRunId 在新操作前清零。
//  - 高频进度只走独立 progress 流（下方透传引擎 StateFlow），不进主状态。
//  - runId/planId/requestId 均为本页面实例内进程内标识，不持久化，也不随
//    SyncService.start 传递 —— 详见 observeSyncCompletion 的残留边界注释。
//  - 兼容投影：isSyncing/syncComplete/toDelete 等旧只读属性保留为状态机
//    的派生值（域外 StaleTerminalTest 锁定），不再是独立可写标志。
//
// 线程约束：所有 public 入口与状态写均发生在主线程（ViewModel 契约 +
// viewModelScope 默认 Main）；「校验 → 迁移」处于同一主线程同步段，天然原子，
// 无需额外线程锁（AtomicLong 仅用于跨线程安全的序号分配，不承担组合原子性）。
// ===========================================================================

/** 扫描失败的类型化问题（Screen 按 kind 映射文案，绝不透出底层 message）。 */
enum class SyncPreviewIssue { AUTH, PATH, NETWORK, SCAN_INCOMPLETE, STORAGE, UNKNOWN }

data class PlanDiff(val added: Int, val changed: Int, val gone: Int, val carried: Int)

data class PlanSummary(
    val mode: SyncMode,
    val downloadCount: Int,
    val downloadSize: Long,
    val deleteCount: Int,
    val deleteSize: Long,
    val retainedCount: Int = 0,
    val diff: PlanDiff? = null,
) {
    val isEmpty: Boolean get() = downloadCount == 0 && deleteCount == 0
}

sealed interface SyncPreviewError {
    data object Busy : SyncPreviewError
    data object AnotherSyncRunning : SyncPreviewError
    data class Failure(val code: SyncErrorCode) : SyncPreviewError
}

/** 终态携带的最小结果信息。 */
data class SyncRunResult(
    val runId: Long,
    val outcome: SyncRunOutcome,
    val completedFiles: Int = 0,
    val failedFiles: Int = 0,
    val errorCode: SyncErrorCode? = null,
    val counts: RunCounts? = null,
)

/** 页面互斥单状态。 */
sealed interface SyncPreviewState {
    data object Idle : SyncPreviewState
    data class Scanning(val requestId: Long) : SyncPreviewState
    data class ScanFailed(val issue: Issue) : SyncPreviewState
    data class Ready(val planId: Long, val summary: PlanSummary) : SyncPreviewState
    data object NoChanges : SyncPreviewState
    data object NoExecutableActions : SyncPreviewState
    data object ReviewRequired : SyncPreviewState
    data class Submitting(val planId: Long, val mode: SyncMode) : SyncPreviewState
    data class Running(val runId: Long, val mode: SyncMode) : SyncPreviewState
    data class Cancelling(val runId: Long, val mode: SyncMode) : SyncPreviewState
    data class Finished(val result: SyncRunResult) : SyncPreviewState

    /** 类型化扫描问题（含原始 code 映射来源，禁止直接展示 message）。 */
    data class Issue(val kind: SyncPreviewIssue, val code: SyncErrorCode?)
}

@HiltViewModel
class SyncPreviewViewModel @Inject constructor(
    private val syncEngine: SyncEngine,
    private val syncRelationRepository: SyncRelationRepository,
    @ApplicationContext private val context: Context,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val relationId: Long = savedStateHandle.get<Long>("relationId") ?: 0L

    private val _allRelations = MutableStateFlow<List<SyncRelation>>(emptyList())
    val allRelations = _allRelations.asStateFlow()

    private val _currentRelationName = MutableStateFlow("")
    val currentRelationName = _currentRelationName.asStateFlow()

    private val _state = MutableStateFlow<SyncPreviewState>(SyncPreviewState.Idle)
    val state: StateFlow<SyncPreviewState> = _state.asStateFlow()

    /** 瞬态错误横幅（可 dismiss）；dismiss 绝不改变状态机或复活旧计划。 */
    private val _error = MutableStateFlow<SyncPreviewError?>(null)
    val error = _error.asStateFlow()

    /**
     * 含删除项或经勾选重校验的计划的执行确认门。
     * 保存待确认的 planId —— 确认时要求仍与当前 Ready.planId 一致；
     * 扫描/切模式/计划消费/进入终态时清空，旧确认不可能落到新计划上。
     */
    private val _pendingExecuteConfirm = MutableStateFlow<Long?>(null)
    val pendingExecuteConfirm = _pendingExecuteConfirm.asStateFlow()

    private val initialTab: String = savedStateHandle.get<String>("initialTab") ?: "download"

    private val _syncMode = MutableStateFlow(
        savedStateHandle.get<String>("previewMode")?.let(SyncMode::valueOf)
            ?: if (initialTab == "delete") SyncMode.DELETE else SyncMode.DOWNLOAD
    )
    val syncMode = _syncMode.asStateFlow()

    /** 进程内标识（本地计数器，仅页面实例 token，不发送给 SyncService）。 */
    private val requestIdSeq = AtomicLong(0L)
    private val planIdSeq = AtomicLong(0L)
    private val runIdSeq = AtomicLong(0L)

    /**
     * 失效代次：任何会作废旧异步工作的操作（切模式/新扫描/取消扫描）先递增它
     * 再取消 job；晚回的扫描结果按「代次 + 模式快照 + requestId」判定丢弃。
     */
    private val generation = AtomicLong(0L)

    private var scanJob: Job? = null
    private var activeRunId: Long = 0L
    private var activeRunKey: RunKey? = null
    private var selectionRevision = 0L

    /** 高频进度：独立 StateFlow 透传，绝不并入 [_state]。 */
    val progress: StateFlow<SyncProgress> get() = syncEngine.progress

    // ------------------------------------------------------------------
    // 兼容只读投影（派生自状态机；域外 StaleTerminalTest / F-2-2 锁定）。
    // toDownload/toDelete 仅反映当前 Ready 计划；消费/终态后为空，
    // 旧计划不可能通过这两个投影被重新启用。
    // ------------------------------------------------------------------

    private var currentPlan: Plan? = null
    private var selectedPlan: Plan? = null
    private val _excludedActions = MutableStateFlow<Set<String>>(emptySet())
    internal val excludedActions = _excludedActions.asStateFlow()
    private val _changedActions = MutableStateFlow<Set<String>>(emptySet())
    internal val changedActions = _changedActions.asStateFlow()

    internal data class Plan(
        val id: Long,
        val mode: SyncMode,
        val downloads: List<SyncAction>,
        val deletions: List<SyncAction>,
        val revalidated: Boolean = false,
        val selectionChanged: Boolean = false,
        val evidence: PreviewPlanEvidence? = null,
        val retainedCount: Int = 0,
        val diff: PlanDiff? = null,
        val visibleKeys: Set<String> = (downloads + deletions).mapTo(hashSetOf()) { it.selectionKey },
    ) {
        val actionKeys: Set<String> by lazy {
            buildSet {
                downloads.forEach { add(it.selectionKey) }
                deletions.forEach { add(it.selectionKey) }
            }
        }

        fun excluding(keys: Set<String>): Plan = if (keys.isEmpty()) this else copy(
            downloads = downloads.filterNot { it.selectionKey in keys },
            deletions = deletions.filterNot { it.selectionKey in keys },
            retainedCount = keys.size,
        )

        val summary = PlanSummary(
            mode = mode,
            downloadCount = downloads.size,
            downloadSize = downloads.sumOf { it.fileSize },
            deleteCount = deletions.size,
            deleteSize = deletions.sumOf { it.fileSize },
            retainedCount = retainedCount,
            diff = diff,
        )

        fun confirm(revision: Long): ConfirmedMirrorPlan? =
            evidence?.let { ConfirmedMirrorPlan(id, revision, it, downloads + deletions) }
    }

    val toDownload: StateFlow<List<SyncAction>> = _state
        .map { s -> (s as? SyncPreviewState.Ready)
            ?.let { r -> currentPlan?.takeIf { it.id == r.planId }?.downloads } ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val toDelete: StateFlow<List<SyncAction>> = _state
        .map { s -> (s as? SyncPreviewState.Ready)
            ?.let { r -> currentPlan?.takeIf { it.id == r.planId }?.deletions } ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val isLoading: StateFlow<Boolean> = _state
        .map { it is SyncPreviewState.Scanning }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isSyncing: StateFlow<Boolean> = _state
        .map { s ->
            (s is SyncPreviewState.Running && s.mode == SyncMode.DOWNLOAD) ||
                (s is SyncPreviewState.Cancelling && s.mode == SyncMode.DOWNLOAD)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isDeleting: StateFlow<Boolean> = _state
        .map { s ->
            (s is SyncPreviewState.Running && s.mode == SyncMode.DELETE) ||
                (s is SyncPreviewState.Cancelling && s.mode == SyncMode.DELETE)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val previewLoaded: StateFlow<Boolean> = _state
        .map { s ->
            s is SyncPreviewState.Ready || s is SyncPreviewState.NoChanges ||
                s is SyncPreviewState.NoExecutableActions || s is SyncPreviewState.ReviewRequired ||
                s is SyncPreviewState.Submitting || s is SyncPreviewState.Running ||
                s is SyncPreviewState.Cancelling || s is SyncPreviewState.Finished
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 形状投影：任何终态都为 true（含失败/取消）。 */
    val isFinished: StateFlow<Boolean> = _state
        .map { it is SyncPreviewState.Finished }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * 兼容投影：仅 Finished(SUCCESS) 为 true。名「complete」实为「成功」，
     * 切勿当「运行已结束」使用。不要以 [isFinished] 机械替换：它对失败/取消
     * 终态同样为 true，会把失败当成功；成败语义请读 `state.value` 中
     * Finished 的 outcome。
     * 域外仅 StaleTerminalTest 消费，其锁定 COMPLETED → syncComplete = true。
     */
    @Deprecated(
        "Shape kept only for StaleTerminalTest: true means Finished(SUCCESS), not 'run ended'. " +
            "Do NOT substitute with isFinished — that includes failures and cancellations."
    )
    val syncComplete: StateFlow<Boolean> = _state
        .map { s -> (s as? SyncPreviewState.Finished)?.result?.outcome == SyncRunOutcome.SUCCESS }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        val currentProgress = syncEngine.progress.value
        val activeKey = syncEngine.activeRunKey(relationId)
        val activeRunning = activeKey != null ||
            (currentProgress.isRunning && currentProgress.relationId == relationId)
        when {
            // 页面重建：按新 runId 重新连接当前统一运行（进程重启无法核实 → 用户重新扫描）。
            activeRunning -> reconnectActiveRun(currentProgress, activeKey)
            savedStateHandle.get<Boolean>("previewReady") == true -> {
                scanPreview(allowedActions = savedStateHandle.get<ArrayList<String>>("previewSelection")?.toSet())
            }
        }
        viewModelScope.launch {
            try {
                _allRelations.value = syncRelationRepository.getAllWithSource().map { it.relation }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = SyncPreviewError.Failure(e.toErrorCode())
            }
        }
        viewModelScope.launch {
            try {
                val relation = syncRelationRepository.getById(relationId)
                _currentRelationName.value = relation?.name ?: ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = SyncPreviewError.Failure(e.toErrorCode())
            }
        }
        viewModelScope.launch {
            try {
                syncRelationRepository.getAllFlow().collect { relations ->
                    val plan = currentPlan ?: return@collect
                    val scope = plan.evidence?.scope ?: return@collect
                    val relation = relations.firstOrNull { it.id == relationId }
                    if (relation == null || !scope.matchesRelation(relation)) {
                        invalidateInFlight()
                        clearSavedSelection()
                        _state.value = SyncPreviewState.ReviewRequired
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Execution validates configuration again under the storage lock.
            }
        }
    }

    /**
     * 失效旧异步工作：先递增代次（晚回结果自证过期），再取消 job、清旧 run 归属。
     * 必须在更新 _syncMode 之前调用 —— 被切掉的扫描仍以旧模式快照判定有效性。
     */
    private fun invalidateInFlight() {
        generation.incrementAndGet()
        scanJob?.cancel()
        scanJob = null
        activeRunId = 0L
        activeRunKey = null
        selectionRevision++
        currentPlan = null
        selectedPlan = null
        _excludedActions.value = emptySet()
        _changedActions.value = emptySet()
        _pendingExecuteConfirm.value = null
    }

    /**
     * 切模式守卫：Submitting/Running/Cancelling 一律拒绝（UI 同时禁用 Tab，双守）；
     * 点当前 Tab 为 no-op；Scanning 允许切换并作废在途扫描。
     */
    fun setSyncMode(mode: SyncMode) {
        val s = _state.value
        if (mode == _syncMode.value) return
        when (s) {
            is SyncPreviewState.Submitting,
            is SyncPreviewState.Running,
            is SyncPreviewState.Cancelling -> return
            else -> Unit
        }
        invalidateInFlight()
        clearSavedSelection()
        savedStateHandle["previewMode"] = mode.name
        _syncMode.value = mode
        _error.value = null
        _state.value = SyncPreviewState.Idle
    }

    /**
     * 重新预览守卫：Submitting/Running/Cancelling 拒绝；Scanning 去重；
     * 其余状态（含 Finished/ScanFailed）允许，并先作废上一轮的扫描/run 观察。
     */
    fun loadPreview() {
        scanPreview()
    }

    private fun scanPreview(allowedActions: Set<String>? = null, recheck: Plan? = null) {
        val s = _state.value
        if (s is SyncPreviewState.Scanning || s is SyncPreviewState.Submitting ||
            s is SyncPreviewState.Running || s is SyncPreviewState.Cancelling
        ) return
        // AND-083：dryRun/setPendingTask 在运行中的同步持锁期间会无限 park，
        // 且 resetProgress 会破坏运行中任务的进度——忙时直接拒绝预览。
        if (syncEngine.progress.value.isRunning || syncEngine.activeRunKey(relationId) != null) {
            // 重建恢复扫描撞上运行中的同步：没有可恢复的计划，旧勾选一并作废。
            if (allowedActions != null || recheck != null) clearSavedSelection()
            _error.value = SyncPreviewError.Busy
            return
        }
        if (allowedActions == null) clearSavedSelection()
        invalidateInFlight()
        val requestId = requestIdSeq.incrementAndGet()
        val modeSnapshot = _syncMode.value
        val gen = generation.get()
        _state.value = SyncPreviewState.Scanning(requestId)
        _error.value = null
        scanJob = viewModelScope.launch {
            try {
                syncEngine.resetProgress()
                val result = syncEngine.dryRunReview(relationId)
                if (!isScanCurrent(requestId, modeSnapshot, gen)) return@launch
                val failure = result.error
                if (failure != null) {
                    failScan(SyncPreviewState.Issue(failure.code.toPreviewIssue(), failure.code))
                    return@launch
                }

                val modeDownloads = if (modeSnapshot == SyncMode.DELETE) emptyList() else result.toDownload
                val modeDeletions = if (modeSnapshot == SyncMode.DELETE) result.toDeleteBoth else result.toDelete
                val previous = recheck?.let { (it.downloads + it.deletions).associateBy(SyncAction::selectionKey) }
                val allActions = modeDownloads + modeDeletions
                val currentKeys = allActions.mapTo(hashSetOf()) { it.selectionKey }
                val changed = mutableSetOf<String>()
                val carried = if (previous == null) null else allActions.filterTo(mutableListOf()) { action ->
                    val old = previous[action.selectionKey] ?: return@filterTo false
                    val oldEvidence = recheck.evidence
                    val newEvidence = result.evidence
                    val same = if (oldEvidence != null && newEvidence != null) {
                        val oldRow = oldEvidence.rows[action.selectionKey]
                        val newRow = newEvidence.rows[action.selectionKey]
                        oldEvidence.scope.matches(newEvidence.scope) &&
                            oldRow != null && newRow != null && oldRow.matches(newRow)
                    } else old == action && oldEvidence == null && newEvidence == null
                    if (!same) changed.add(action.selectionKey)
                    same
                }.mapTo(hashSetOf()) { it.selectionKey }
                val diff = previous?.let {
                    PlanDiff(
                        added = (currentKeys - recheck.visibleKeys).size,
                        changed = changed.size,
                        gone = (it.keys - currentKeys).size,
                        carried = carried.orEmpty().size,
                    )
                }
                val plan = Plan(
                    planIdSeq.incrementAndGet(), modeSnapshot, modeDownloads, modeDeletions,
                    revalidated = recheck != null, evidence = result.evidence, diff = diff,
                )
                val useKeys = carried ?: allowedActions
                val excluded = useKeys?.let { plan.actionKeys - it }.orEmpty()
                val selected = plan.excluding(excluded)
                val mergedEmpty = result.toDownload.isEmpty() &&
                    result.toDelete.isEmpty() &&
                    result.toDeleteBoth.isEmpty()
                when {
                    recheck != null && selected.summary.isEmpty && changed.isEmpty() -> {
                        clearSavedSelection()
                        _state.value = SyncPreviewState.NoExecutableActions
                    }
                    plan.summary.isEmpty && mergedEmpty -> {
                        // 仅合并扫描三组均为空时更新同步成功快照。挂起返回后再次检查代次。
                        // best-effort（ADR-028）：无变更这一结果在扫描成功时已经定下，SUCCESS 快照
                        // 写抛普通异常时尝试记安全日志，日志调用返回才继续，之后仍要通过下方的代次检查
                        // 才写 NoChanges；快照写入或日志后端逃出的异常照常落入下方 catch
                        // （`docs/specs/sync.md`「收尾断开规则」第 4 条）。
                        try {
                            syncRelationRepository.updateLastSync(relationId, SyncOutcome(SyncOutcome.Status.SUCCESS))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DebugLogger.w(TAG, SyncSafeLog.failure(LASTSYNC_BOOKKEEPING, e))
                        }
                        if (!isScanCurrent(requestId, modeSnapshot, gen)) return@launch
                        clearSavedSelection()
                        _state.value = SyncPreviewState.NoChanges
                    }
                    plan.summary.isEmpty -> {
                        clearSavedSelection()
                        _state.value = SyncPreviewState.NoChanges
                    }
                    else -> {
                        currentPlan = plan
                        _changedActions.value = changed
                        publishSelection(selected, excluded)
                        if (recheck != null && !selected.summary.isEmpty) _pendingExecuteConfirm.value = plan.id
                    }
                }
            } catch (e: CancellationException) {
                // 扫描被取消：仅当页面仍是本次 Scanning 时回到 Idle（已被代次/模式
                // 失效的晚回绝不写状态），不产生 ScanFailed/NoChanges/Ready。
                if (_state.value is SyncPreviewState.Scanning &&
                    (_state.value as SyncPreviewState.Scanning).requestId == requestId
                ) {
                    // 被取消的重校验扫描没有产出计划：旧勾选不得在进程重建时自动重扫。
                    clearSavedSelection()
                    _state.value = SyncPreviewState.Idle
                }
                throw e
            } catch (e: Exception) {
                if (isScanCurrent(requestId, modeSnapshot, gen)) {
                    failScan(
                        e.toErrorCode().let { SyncPreviewState.Issue(it.toPreviewIssue(), it) }
                    )
                }
            } catch (e: Throwable) {
                // H1（闪退最小修复集）：非 Exception 的 Throwable（OOM/LinkageError 等）
                // 兜底。机制更正（P2-6）：无兜底时未捕获 Error 并不会被 SupervisorJob
                // 「吞掉后静默」——它经默认 CoroutineExceptionHandler 交线程
                // uncaughtExceptionHandler 直接杀进程。兜底转 ScanFailed(UNKNOWN)
                // （结构化，不读 Throwable.message）才能既保进程又让状态离开 Scanning。
                if (isScanCurrent(requestId, modeSnapshot, gen)) {
                    failScan(
                        SyncPreviewState.Issue(SyncPreviewIssue.UNKNOWN, null)
                    )
                }
            } finally {
                // 防御兜底：非当前扫描的晚回若把状态遗留在本 requestId 的
                // Scanning（理论上不应发生），回 Idle 而不是永远转圈。
                val st = _state.value
                if (st is SyncPreviewState.Scanning && st.requestId == requestId &&
                    !isScanCurrent(requestId, modeSnapshot, gen)
                ) {
                    _state.value = SyncPreviewState.Idle
                }
            }
        }
    }

    private fun failScan(issue: SyncPreviewState.Issue) {
        clearSavedSelection()
        _state.value = SyncPreviewState.ScanFailed(issue)
    }

    private fun clearSavedSelection() {
        savedStateHandle.remove<Boolean>("previewReady")
        savedStateHandle.remove<ArrayList<String>>("previewSelection")
    }

    private fun publishSelection(selected: Plan, excluded: Set<String>) {
        selectedPlan = selected
        savedStateHandle["previewReady"] = true
        if (excluded.isEmpty() && !selected.revalidated) {
            savedStateHandle.remove<ArrayList<String>>("previewSelection")
        } else {
            // 保存已选键，恢复进程时的新扫描不会自动纳入新增动作。
            val keys = ArrayList(selected.actionKeys)
            if (savedStateChars(keys) > SAVED_SELECTION_MAX_CHARS) {
                // 超出 Binder 事务预算（SavedStateHandle 随 Bundle 进程共享，过大触发
                // TransactionTooLargeException）：放弃跨进程恢复，重建安全退回 Idle。
                clearSavedSelection()
            } else {
                savedStateHandle["previewSelection"] = keys
            }
        }
        _excludedActions.value = excluded
        _state.value = SyncPreviewState.Ready(selected.id, selected.summary)
    }

    private fun savedStateChars(keys: List<String>): Int = keys.sumOf { it.length + 16 }

    internal fun setActionSelected(planId: Long, key: String, selected: Boolean) {
        val plan = currentPlan?.takeIf { it.id == planId } ?: return
        if (key !in plan.actionKeys) return
        val excluded = _excludedActions.value
        updateSelection(plan, if (selected) excluded - key else excluded + key)
    }

    internal fun setAllActionsSelected(planId: Long, selected: Boolean) {
        val plan = currentPlan?.takeIf { it.id == planId } ?: return
        updateSelection(plan, if (selected) emptySet() else plan.actionKeys)
    }

    private fun updateSelection(plan: Plan, excluded: Set<String>) {
        if (excluded == _excludedActions.value) return
        val hadReview = _pendingExecuteConfirm.value != null
        _pendingExecuteConfirm.value = null
        selectionRevision++
        val updated = plan.copy(
            id = if (hadReview) planIdSeq.incrementAndGet() else plan.id,
            revalidated = false,
            selectionChanged = true,
        )
        currentPlan = updated
        publishSelection(updated.excluding(excluded), excluded)
    }

    /** 本扫描仍是当前有效工作：requestId 命中当前状态、代次与模式快照未变。 */
    private fun isScanCurrent(requestId: Long, mode: SyncMode, gen: Long): Boolean {
        val s = _state.value
        return s is SyncPreviewState.Scanning && s.requestId == requestId &&
            generation.get() == gen && _syncMode.value == mode
    }

    /**
     * 消费当前 Ready 计划（同步执行段，主线程约束保证原子）。
     * 返回已消费的计划；非 Ready / planId 不匹配 / 有其它任务在跑 → null。
     * 一旦成功返回，该计划不可再被任何入口消费 —— 提交失败进 Finished 而非回 Ready。
     */
    private fun consumeReadyPlan(): Plan? {
        val s = _state.value as? SyncPreviewState.Ready ?: return null
        val plan = selectedPlan?.takeIf { it.id == s.planId && !it.summary.isEmpty } ?: return null
        // D1 运行归属守卫：引擎全局任务非本页面可寻址（本地 runId 仅为页面 token），
        // 有其它任务在跑时拒绝提交而不是带病进入 Running。
        val p = syncEngine.progress.value
        if (p.isRunning || syncEngine.activeRunKey(relationId) != null) {
            _error.value = SyncPreviewError.AnotherSyncRunning
            _pendingExecuteConfirm.value = null
            return null
        }
        currentPlan = null
        selectedPlan = null
        _excludedActions.value = emptySet()
        _pendingExecuteConfirm.value = null
        clearSavedSelection()
        _state.value = SyncPreviewState.Submitting(plan.id, plan.mode)
        return plan
    }

    /**
     * 执行入口（两模式统一）。部分勾选先重扫，并只保留用户勾选过的动作；
     * 含删除项和重校验的计划必须确认。全选且仅下载时直通执行。
     */
    fun requestExecute(): SyncMode? {
        val s = _state.value as? SyncPreviewState.Ready ?: return null
        val plan = selectedPlan?.takeIf { it.id == s.planId && !it.summary.isEmpty } ?: return null
        if (_pendingExecuteConfirm.value == plan.id) return null
        if (!plan.revalidated && (_excludedActions.value.isNotEmpty() || plan.selectionChanged ||
                plan.summary.deleteCount > 0 || plan.evidence?.isFresh() == false)
        ) {
            scanPreview(recheck = plan)
            return null
        }
        if (plan.revalidated) {
            _pendingExecuteConfirm.value = plan.id
            return null
        }
        return performExecute()
    }

    /** 确认门：仅确认当前仍 Ready 的同一份计划；过期确认静默丢弃。 */
    fun confirmExecute(planId: Long? = _pendingExecuteConfirm.value): SyncMode? {
        if (planId == null || planId != _pendingExecuteConfirm.value) return null
        val s = _state.value as? SyncPreviewState.Ready ?: return null
        if (s.planId != planId) return null
        _pendingExecuteConfirm.value = null
        return performExecute()
    }

    fun dismissExecuteConfirm(planId: Long? = _pendingExecuteConfirm.value) {
        if (planId == null || planId != _pendingExecuteConfirm.value) return
        val plan = currentPlan?.takeIf { it.id == planId } ?: return
        _pendingExecuteConfirm.value = null
        selectionRevision++
        val updated = plan.copy(id = planIdSeq.incrementAndGet(), revalidated = false, selectionChanged = true)
        currentPlan = updated
        publishSelection(updated.excluding(_excludedActions.value), _excludedActions.value)
    }

    /**
     * 提交已确认的执行请求：先同步消费 Ready（消费点即 Submitting），
     * 之后任何失败都只能进 Finished —— 绝不回退 Ready 重放旧计划。
     */
    private fun performExecute(): SyncMode? {
        val plan = consumeReadyPlan() ?: return null
        submitPlan(plan)
        return plan.mode
    }

    /**
     * 兼容入口（域外 StaleTerminalTest 调用）。与生产入口完全一致：委托
     * [requestExecute] —— 含删除项计划一律过 [pendingExecuteConfirm] 确认门
     * （Screen 两模式统一渲染确认对话框），纯下载计划直通执行。
     * 不存在任何测试专用豁免例外；无论哪条路径，计划都会被同步消费，
     * 失败进终态而非回 Ready。
     */
    fun startSync() {
        requestExecute()
    }

    /**
     * 兼容入口（域外调用）。恢复门控（主审裁定）：与生产入口一致，委托
     * [requestExecute] —— 含删除项计划一律过 [pendingExecuteConfirm] 确认门。
     */
    fun startDelete() {
        requestExecute()
    }

    /**
     * 提交下载/服务执行计划。计划已消费（状态已迁 Submitting），
     * 任何失败 → Finished(FAILED)，绝不回 Ready：
     *  - relation 查询失败/null → FAILED；
     *  - setPendingTask 抛错 → FAILED（pending 未落库，无需清理）；
     *  - SyncService.start 抛错（pending 已写、部分提交）→ 尽力
     *    consumePendingTask 回收后 FAILED；回收失败意味着任务可能仍被
     *    后续 drain 执行 —— 如实记录为 FAILED 终态 + 错误横幅，绝不以
     *    「回 Ready」掩盖部分提交。
     */
    private fun submitPlan(plan: Plan) {
        viewModelScope.launch {
            val runId = runIdSeq.incrementAndGet()
            val key = RunKey(relationId)
            var pendingWritten = false
            try {
                if (!syncEngine.progress.value.isRunning) {
                    syncEngine.resetProgress()
                }
                val operation = if (plan.mode == SyncMode.DELETE) SyncOperation.DELETE else SyncOperation.DOWNLOAD
                val relation = syncRelationRepository.getById(relationId)
                    ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, operation)
                val localDeletions = plan.deletions.filter { it.type == SyncActionType.DELETE_LOCAL }
                val bothEndsDeletions = plan.deletions.filter { it.type == SyncActionType.DELETE_BOTH }
                syncEngine.setPendingTask(PendingSyncTask(
                    relationId = relationId,
                    relationName = relation.name,
                    localBasePath = relation.localBasePath,
                    toDownload = plan.downloads,
                    toDelete = localDeletions,
                    toDeleteBoth = bothEndsDeletions,
                ).also {
                    it.runKey = key
                    it.confirmedPlan = plan.confirm(selectionRevision)
                })
                pendingWritten = true
                activeRunId = runId
                _error.value = null
                activeRunKey = key
                SyncService.start(context, key)
                if (activeRunId != runId) return@launch // 已被后续操作作废
                _state.value = SyncPreviewState.Running(runId, plan.mode)
                observeRunReceipt(runId, key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleSubmitFailure(runId, key, pendingWritten, e.toErrorCode())
            } catch (_: Throwable) {
                handleSubmitFailure(runId, key, pendingWritten, SyncErrorCode.UNKNOWN)
            }
        }
    }

    private suspend fun handleSubmitFailure(
        runId: Long,
        key: RunKey,
        pendingWritten: Boolean,
        code: SyncErrorCode,
    ) {
        if (pendingWritten) {
            // 尽力回收未被执行的 pending 任务；回收失败 = 该任务可能
            // 仍会被服务 drain 消费，只能如实记 FAILED + 错误横幅。
            try {
                syncEngine.abandonPendingRun(key)
            } catch (cleanup: CancellationException) {
                throw cleanup
            } catch (_: Exception) {
                // 普通清理异常不改变终态判定；CE 已在上方重抛，Error 越过此 catch。
            }
        }
        _error.value = SyncPreviewError.Failure(code)
        if (activeRunId == runId) {
            activeRunId = 0L
            activeRunKey = null
        }
        _state.value = SyncPreviewState.Finished(
            SyncRunResult(runId = runId, outcome = SyncRunOutcome.FAILED, errorCode = code)
        )
    }

    private fun observeRunReceipt(runId: Long, key: RunKey) {
        viewModelScope.launch {
            val receipt = syncEngine.runReceipts.map { it[relationId] }
                .first { it?.key == key } ?: return@launch
            if (activeRunId != runId || activeRunKey != key) return@launch
            activeRunId = 0L
            activeRunKey = null
            val counts = receipt.counts
            _state.value = if (receipt.reviewRequired) SyncPreviewState.ReviewRequired
            else SyncPreviewState.Finished(
                SyncRunResult(runId, receipt.outcome, counts.done, counts.failed, counts.code, counts)
            )
        }
    }

    /**
     * 观察运行终态 —— 中断感知版：
     *  - 四个明确终态照旧映射为对应 outcome；
     *  - 本 relation 的运行中观察到「isRunning=false 且非终态」的新发射 →
     *    进程中断/服务消亡等路径，归 FAILED（绝不伪装取消或成功）；
     *  - 订阅瞬间快照的逐条重放豁免该规则（订阅即未运行且非终态 = 从未见到
     *    运行迹象，不裁决）；
     *  - isStaleTerminal + drop(1)：与旧实现一致地丢弃订阅前遗留的陈旧终态。
     *
     */
    private fun observeSyncCompletion(runId: Long, startedAtMs: Long?) {
        viewModelScope.launch {
            try {
                val snapshot = syncEngine.progress.value
                val isStaleTerminal = (snapshot.relationId == relationId || snapshot.relationId == 0L) &&
                    snapshot.phase.let {
                        it == SyncPhase.COMPLETED || it == SyncPhase.PARTIAL_FAILED ||
                            it == SyncPhase.FAILED || it == SyncPhase.CANCELLED
                    }
                // CQ-002: 与旧实现一致的陈旧终态丢弃 —— 订阅前无挂起点，
                // 此处若见终态必为上一轮残留，drop(1) 忽略以等待本轮真实终态。
                val flow = if (isStaleTerminal) syncEngine.progress.drop(1) else syncEngine.progress
                var firstEmission = true
                val result = flow.first { p ->
                    val ours = p.relationId == relationId || p.relationId == 0L
                    // 启动窗口补发：cancel 时服务可能尚未发布运行进度，此处
                    // 在 progress 首次确认本 relation 运行时补发恰一次 stop
                    //（trySendStopIfRunning 内部幂等：已发过即 no-op）。

                    val isTerminal = p.phase == SyncPhase.COMPLETED ||
                        p.phase == SyncPhase.PARTIAL_FAILED ||
                        p.phase == SyncPhase.FAILED || p.phase == SyncPhase.CANCELLED
                    val interrupted = ours && !p.isRunning && !isTerminal &&
                        !(firstEmission && p == snapshot)
                    firstEmission = false
                    ours && (isTerminal || interrupted)
                }
                val errorCode = if (result.phase == SyncPhase.FAILED && result.relationId == relationId &&
                    startedAtMs != null && activeRunId == runId
                ) {
                    // 某些失败先发布进度，后持久化错误码。等引擎提交终态后再读。
                    // 等待有上界：锁可能被 generation 清扫/其它操作占住，页面不能因此滞留
                    // Running——超时按「无错误码」进入终态（UI 回退通用失败文案）。
                    withTimeoutOrNull(RUN_ERROR_CODE_WAIT_MS) {
                        syncEngine.storageOperationMutex.withLock { readRunErrorCode(startedAtMs) }
                    }
                } else null
                if (activeRunId != runId) return@launch // 只接受当前 runId 的结果
                activeRunId = 0L
                _state.value = SyncPreviewState.Finished(
                    SyncRunResult(
                        runId = runId,
                        outcome = when (result.phase) {
                            SyncPhase.COMPLETED -> SyncRunOutcome.SUCCESS
                            SyncPhase.PARTIAL_FAILED -> SyncRunOutcome.PARTIAL_FAILED
                            SyncPhase.FAILED -> SyncRunOutcome.FAILED
                            SyncPhase.CANCELLED -> SyncRunOutcome.CANCELLED
                            else -> SyncRunOutcome.FAILED // 进程中断：非终态的运行停止
                        },
                        completedFiles = result.completedFiles,
                        failedFiles = result.failedFiles,
                        errorCode = errorCode,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = SyncPreviewError.Failure(e.toErrorCode())
                // 观察失败（服务死亡等）不能永久卡在 Running：归 FAILED 类终态。
                if (activeRunId == runId) {
                    activeRunId = 0L
                    _state.value = SyncPreviewState.Finished(
                        SyncRunResult(runId = runId, outcome = SyncRunOutcome.FAILED, errorCode = e.toErrorCode())
                    )
                }
            }
        }
    }

    private suspend fun readRunErrorCode(startedAtMs: Long): SyncErrorCode? =
        readRunErrorCode(syncRelationRepository, relationId, startedAtMs)

    /** 页面重建时接回进行中的统一运行（按活跃任务类型对齐 Tab，沿用 RunKey 或引擎 startTimeMs 判定终态）。 */
    private fun reconnectActiveRun(progress: SyncProgress, key: RunKey?) {
        val legacyDeleting = key == null && progress.phase == SyncPhase.DELETING && progress.deleteRunId != null
        val deleteOnly = syncEngine.activeRunIsDeleteOnly(relationId) || legacyDeleting
        val mode = if (deleteOnly) SyncMode.DELETE else SyncMode.DOWNLOAD
        if (deleteOnly && _syncMode.value != SyncMode.DELETE) {
            _syncMode.value = SyncMode.DELETE
            savedStateHandle["previewMode"] = SyncMode.DELETE.name
        }
        activeRunId = runIdSeq.incrementAndGet()
        _state.value = SyncPreviewState.Running(activeRunId, mode)
        activeRunKey = key
        if (key == null) observeSyncCompletion(activeRunId, progress.startTimeMs.takeIf { it > 0 })
        else observeRunReceipt(activeRunId, key)
    }

    /** Stop the scan or request cancellation of the current run. */
    fun cancelSync() {
        val s = _state.value
        when {
            s is SyncPreviewState.Scanning -> {
                // 代次先于 cancel 递增，保证扫描协程晚回的取消收尾不再写状态。
                generation.incrementAndGet()
                scanJob?.cancel()
                scanJob = null
                // 取消的扫描（含重校验）没有产出计划，旧勾选不得在重建时自动重扫。
                clearSavedSelection()
                _state.value = SyncPreviewState.Idle
            }
            s is SyncPreviewState.Running -> {
                val key = activeRunKey ?: return
                _state.value = SyncPreviewState.Cancelling(s.runId, s.mode)
                SyncService.stop(context, key)
            }
            else -> {
                // Submitting/Cancelling 重复点击无效；Idle/Ready/NoChanges/
                // Finished/ScanFailed：无运行可停。
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    private fun SyncErrorCode.toPreviewIssue(): SyncPreviewIssue = when (this) {
        SyncErrorCode.AUTHENTICATION_FAILED, SyncErrorCode.ACCESS_DENIED -> SyncPreviewIssue.AUTH
        SyncErrorCode.PATH_NOT_FOUND -> SyncPreviewIssue.PATH
        SyncErrorCode.NETWORK_UNAVAILABLE, SyncErrorCode.UNKNOWN_HOST,
        SyncErrorCode.CONNECTION_REFUSED, SyncErrorCode.TIMEOUT, SyncErrorCode.NOT_CONNECTED -> SyncPreviewIssue.NETWORK
        SyncErrorCode.SCAN_INCOMPLETE -> SyncPreviewIssue.SCAN_INCOMPLETE
        SyncErrorCode.SCAN_QUARANTINE_BLOCKED -> SyncPreviewIssue.SCAN_INCOMPLETE
        SyncErrorCode.STORAGE_ERROR, SyncErrorCode.FINALIZE_FAILED,
        SyncErrorCode.INSUFFICIENT_SPACE, SyncErrorCode.DATABASE_ERROR,
        SyncErrorCode.STORAGE_UNAVAILABLE, SyncErrorCode.STORAGE_IO_TRANSIENT,
        SyncErrorCode.KEY_UNAVAILABLE -> SyncPreviewIssue.STORAGE
        else -> SyncPreviewIssue.UNKNOWN
    }

    private companion object {
        private const val TAG = "SyncEngine"

        /** lastSync 快照簿记失败的安全日志标签（ADR-024 / ADR-027 / ADR-028），与 SyncDeleteExecutor 同标签。 */
        private const val LASTSYNC_BOOKKEEPING = "lastSync bookkeeping"

        /** Upper bound for waiting on the engine mutex to read a persisted error code. */
        const val RUN_ERROR_CODE_WAIT_MS = 1_500L

        /** 勾选键总量上限（字符数，含每项序列化开销）；超过则不持久化勾选。 */
        const val SAVED_SELECTION_MAX_CHARS = 32 * 1024
    }
}

private suspend fun readRunErrorCode(
    repository: SyncRelationRepository,
    relationId: Long,
    startedAtMs: Long,
): SyncErrorCode? {
    val relation = try {
        repository.getById(relationId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return (e as? SyncException)?.code ?: SyncErrorCode.DATABASE_ERROR
    } ?: return SyncErrorCode.DATABASE_ERROR
    if ((relation.lastSyncTime ?: 0L) < startedAtMs) return null
    val outcome = relation.lastSyncOutcome?.takeIf { it.status == SyncOutcome.Status.FAILED }
    return SyncErrorCode.entries.firstOrNull { it.name == outcome?.errorCode }
}

private fun Throwable.toErrorCode(): SyncErrorCode = when (this) {
    is SyncException -> code
    is SQLiteException -> SyncErrorCode.DATABASE_ERROR
    is SocketTimeoutException -> SyncErrorCode.TIMEOUT
    is UnknownHostException -> SyncErrorCode.UNKNOWN_HOST
    is ConnectException -> SyncErrorCode.CONNECTION_REFUSED
    else -> SyncErrorCode.UNKNOWN
}
