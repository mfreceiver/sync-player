package cn.vectory.syncplayer.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import java.util.UUID
import android.os.IBinder
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

@AndroidEntryPoint
class SyncService : Service() {

    @Inject lateinit var syncEngine: SyncEngine
    @Inject @IoDispatcher lateinit var ioDispatcher: CoroutineDispatcher
    @Inject lateinit var contentIntentFactory: SyncContentIntentFactory

    // E2: 服务级协程改用 Dispatchers.Default——引擎内部大量 CPU/IO 工作，主线程只承担
    // 系统回调。需要主线程的地方（无，通知 API 本身线程安全）再显式切。
    // BUG-018 后此 scope 只承载非协调器协程（进度采集 collector）；协调器状态一律不落此域。
    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var collectorJob: Job? = null
    // E1: 跟踪「延迟停止」协程，新任务到达时取消，避免旧协程 delay 结束后 stopSelf 杀掉新任务。
    // BUG-018: 改由 drainCoordinator 的 armStop/cancelStop 闭包管理（confined 读写）。
    private var pendingStopJob: Job? = null
    // E1: 记录最近一次 onStartCommand 的 startId，供 stopSelfResult 精确停服。
    // BUG-018: 读写（onStartCommand 写 / 停服出口读）均在 Main——同一 confined 串行域。
    private var lastStartId: Int = 0

    // BUG-018（plan v3.1）: confined 串行域——协调器全部可变状态与循环调度只在此 scope
    // （= Main.immediate）上读写；onStartCommand/onTimeout/onDestroy 回调与循环调度、
    // 停服动作天然同线程同序，check-then-act 段构造性无 TOCTOU。
    private lateinit var coordinatorScope: CoroutineScope
    private lateinit var drainCoordinator: SyncServiceDrainCoordinator

    /**
     * P1-1（opus 复审）：onCreate 阶段 startForeground 被拒即置位。此后 drainCoordinator /
     * coordinatorScope 保持未初始化——AMS 仍可能投递 onStartCommand（瞬态恢复后第二次
     * startForegroundGuarded 成功的场景），一旦走到 onSyncRequested/cancelActiveDrain*
     * 就是 UninitializedPropertyAccessException。命中即只做停服，不再触碰协调器。
     */
    private var foregroundRejected = false

    private val _syncProgress = MutableStateFlow(SyncProgress())
    val syncProgress = _syncProgress.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        SyncNotificationHelper.createNotificationChannel(this)
        if (!startForegroundGuarded(SyncProgress())) {
            // H3：前台化被拒即放弃服务生命周期（终态发布/通知/stopSelf 在 helper 内）；
            // collector/coordinator 不再建立。P1-1：置位拒绝标志——后续 onStartCommand/
            // cancelSync/onTimeout 命中即直接停服，绝不触碰未初始化的协调器。
            foregroundRejected = true
            return
        }

        collectorJob = serviceScope.launch {
            syncEngine.progress.collect { progress ->
                _syncProgress.value = progress
                updateSyncNotification(progress)
            }
        }

        coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // BUG-018 接线前提（成文，协调器测试 #13 锁定形态）：onEligibleStop/onForcedStop 回调
        // 只调 stopService、**不得重入协调器**——停服决定经 stopTimerFired 校验后不被推翻。
        drainCoordinator = SyncServiceDrainCoordinator(
            scope = coordinatorScope,
            consumeAndExecute = { null to false },
            consumeRun = { key -> withContext(ioDispatcher) { syncEngine.consumeAndExecute(key) } },
            cancelQueuedRun = { key ->
                withContext(ioDispatcher) { syncEngine.abandonPendingRun(key, cancelled = true) }
            },
            cancelStop = { pendingStopJob?.cancel(); pendingStopJob = null },
            armStop = { delayMs, token ->
                pendingStopJob?.cancel()
                pendingStopJob = coordinatorScope.launch { // confined：到期回调与协调器同线程
                    delay(delayMs)
                    // 到期不直接停服：非挂起校验（令牌主门 + 循环存活/队列空纵深）
                    drainCoordinator.stopTimerFired(token)
                }
            },
            // 两类停服出口同构：Main 域内读 lastStartId（与 onStartCommand 写点同一串行域）。
            onEligibleStop = { stopService(lastStartId) }, // 空闲停（NO_TASK/SYNC 延迟后）
            onForcedStop = { stopService(lastStartId) },   // 用户取消延迟停（取消时无新 start ⇒ lastStartId 未变）
            stopDelayForPass = { hadTask ->                // 与既有三分支语义逐条等价
                when {
                    !hadTask -> DELAY_AFTER_NO_TASK_MS
                    !syncEngine.progress.value.isRunning -> DELAY_AFTER_SYNC_MS
                    else -> null
                }
            },
            // 复审阻断（敏感日志红线）：只留 relationId + 异常类别——不拼 path、不传原始
            // Throwable/message（DebugLogger 带 throwable 会把 stack+message 写入调试环形缓冲）。
            onPassFailed = { relationId, e ->
                // P2-5：Throwable 兜底分支抛上来的总是包装后的 SyncException——
                // 只记 e.javaClass.simpleName 会恒为 "SyncException"，无诊断价值；
                // 补记 cause 类名才能看到真实失败类型（OOM/LinkageError/...）。
                DebugLogger.w(
                    "SyncService",
                    "drain pass failed: relationId=$relationId, " +
                        "error=${e.javaClass.simpleName}, " +
                        "cause=${(e.cause ?: e).javaClass.simpleName}"
                )
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // P1-1：onCreate 阶段前台化被拒后协调器未初始化——AMS 仍会投递本回调。不重试
        // startForeground（即便瞬态恢复成功，下方 onSyncRequested 也会因协调器未初始化
        // 抛 UninitializedPropertyAccessException）。直接停服并 NOT_STICKY。
        if (foregroundRejected) {
            intent?.readRunKey()?.let { syncEngine.rejectQueuedRun(it) }
            stopSelf()
            return START_NOT_STICKY
        }
        lastStartId = startId
        val key = intent?.readRunKey()
        if (key == null || syncEngine.activeRunKey(key.relationId) != key) {
            if (!drainCoordinator.isDraining) stopService(startId)
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_CANCEL) {
            if (!drainCoordinator.onCancelRequested(key)) {
                syncEngine.rejectQueuedRun(key, cancelled = true)
                if (!drainCoordinator.isDraining) stopService(startId)
            }
            return START_NOT_STICKY
        }
        if (!startForegroundGuarded(_syncProgress.value)) {
            syncEngine.rejectQueuedRun(key)
            return START_NOT_STICKY
        }
        drainCoordinator.onSyncRequested(key)

        // START_NOT_STICKY（H3）：pending 任务持久化在 DB（两阶段提交），但服务**不再
        // 自动续跑**——pending_sync_action 无启动恢复入口，START_REDELIVER_INTENT 的
        // 自动重投本是唯一续跑路径，取舍后弃用：在 dataSync 预算受限/前台化被拒的窗口
        // 重投只会反复拉起一个注定失败的服务，放大崩溃循环。接受的行为是进程死亡后
        // 不自动续跑，需用户重新扫描触发（残余风险，见 docs/specs/sync.md）。
        return START_NOT_STICKY
    }

    /**
     * API 35 dataSync foreground-service budget expired. Stop promptly so the system does not
     * escalate the timeout into an ANR/crash. The cancellation reaches the engine's CE cleanup;
     * the service publishes a terminal notification before stopping this exact start request.
     * BUG-018: 弃置经协调器（cancel job + 排空缓冲 + 作废令牌）——预算到期无延迟语义，
     * 立即停本 start 请求。
     */
    override fun onTimeout(startId: Int) {
        // P1-1：onCreate 阶段被拒的半初始化服务收到超时——协调器未建立，只停服。
        if (foregroundRejected) {
            stopSelf()
            return
        }
        updateSyncNotification(syncEngine.progress.value.copy(phase = SyncPhase.CANCELLED))
        drainCoordinator.cancelActiveDrain().forEach { syncEngine.rejectQueuedRun(it, cancelled = true) }
        // H2（闪退最小修复集）：无条件 stopSelf()——不再依赖 stopSelfResult(startId) 的
        // 返回值。预算到期是系统强约束：若 startId 失配（多 start 请求交错/重建场景）
        // 而 stopSelfResult 返回 false，服务滞留前台会在系统升级处置下被强制 kill
        // （数据同步预算违规 ANR/崩溃）。无条件停止，未完成的 pending 行已持久化在
        // DB（两阶段提交），下次同步 drain 会重新消费，无丢失。
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        onTimeout(startId)
    }

    private fun stopService(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    /**
     * H3（闪退最小修复集）：startForeground 防护壳。API 35 对 dataSync 类型前台服务
     * 施加严格预算——预算耗尽/时机违规（ForegroundServiceStartNotAllowedException，ISE
     * 子类）或通知服务未就绪（IllegalStateException）时 startForeground 直接抛异常
     * 击穿 Service 回调杀进程。失败路径：向引擎发布 FAILED 终态（P1-3，使 UI
     * observeSyncCompletion 收敛）、发终态通知、取消已建立的 drain、stopSelf。
     * 日志只记异常类名（敏感红线；类名本身即区分 FGSINAIE 与其他 ISE）。
     */
    private fun startForegroundGuarded(progress: SyncProgress): Boolean {
        return try {
            startForeground(
                SyncNotificationHelper.NOTIFICATION_ID,
                SyncNotificationHelper.createOngoingNotification(
                    this, progress.forNotification(),
                    contentIntentFactory.forRelation(this, progress.relationId),
                )
            )
            true
        } catch (e: IllegalStateException) {
            // P2-12：ForegroundServiceStartNotAllowedException 是 ISE 子类——单 catch
            // 覆盖两者；日志记 e.javaClass.simpleName 即可区分具体被拒原因。
            onForegroundStartRejected(e)
            false
        }
    }

    private fun onForegroundStartRejected(e: Exception) {
        DebugLogger.w(
            "SyncService",
            "startForeground rejected: error=${e.javaClass.simpleName}"
        )
        // P1-3（opus 复审）：必须向 progressPublisher 发布 FAILED 终态——否则 UI 侧
        // observeSyncCompletion 永远等不到终态、预览页永卡 Running。通知同样用发布
        // 后的终态快照，而非旧的 progress.value。
        syncEngine.publishForegroundStartRejected()
        updateSyncNotification(syncEngine.progress.value)
        if (::drainCoordinator.isInitialized) {
            drainCoordinator.cancelActiveDrain().forEach { syncEngine.rejectQueuedRun(it) }
        }
        stopSelf()
    }

    private fun updateSyncNotification(progress: SyncProgress) {
        SyncNotificationHelper.updateNotification(
            this, progress.forNotification(),
            contentIntentFactory.forRelation(this, progress.relationId),
        )
    }

    override fun onDestroy() {
        if (::coordinatorScope.isInitialized) {
            drainCoordinator.cancelActiveDrain().forEach { syncEngine.rejectQueuedRun(it) }
            coordinatorScope.cancel() // 连带常驻循环与计时器
        }
        collectorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_CANCEL = "cn.vectory.syncplayer.ACTION_CANCEL_SYNC"
        const val EXTRA_RELATION_ID = "relationId"

        // E11: 三个延迟值提为常量并注释取值理由。
        // 同步完成后通知停留 1.5s，给用户看清结果再消失。
        private const val DELAY_AFTER_SYNC_MS = 1500L
        // 无待执行任务时延迟 0.5s 再停服，吸收 startService 的短时抖动，避免立刻 kill。
        private const val DELAY_AFTER_NO_TASK_MS = 500L

        private const val EXTRA_RUN_NONCE = "runNonce"

        fun start(context: Context, key: RunKey) {
            context.startForegroundService(runIntent(context, key))
        }

        fun stop(context: Context, key: RunKey) {
            context.startService(runIntent(context, key).setAction(ACTION_CANCEL))
        }

        private fun runIntent(context: Context, key: RunKey) =
            Intent(context, SyncService::class.java)
                .putExtra(EXTRA_RELATION_ID, key.relationId)
                .putExtra(EXTRA_RUN_NONCE, key.nonce.toString())

        private fun Intent.readRunKey(): RunKey? {
            val relationId = getLongExtra(EXTRA_RELATION_ID, 0)
            val nonce = getStringExtra(EXTRA_RUN_NONCE) ?: return null
            if (relationId <= 0) return null
            return try {
                RunKey(relationId, UUID.fromString(nonce))
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
