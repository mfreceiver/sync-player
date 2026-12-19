package cn.vectory.syncplayer.data.repository

import android.annotation.SuppressLint
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import cn.vectory.syncplayer.data.local.dao.SyncSourceDao
import cn.vectory.syncplayer.data.local.entity.SyncSourceEntity
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** A source exists, but its credentials must be re-entered before use. */
class SyncSourceCredentialUncertainException(
    val sourceId: Long,
    val state: State = State.UNCERTAIN
) : SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.CONNECT) {
    enum class State { MISSING, UNCERTAIN }
}

data class HostFingerprint(
    val host: String,
    val port: Int,
    val keyAlgo: String,
    val sha256Fingerprint: String,
    val acceptedAtEpochMs: Long
)

// deliberate: stay on security-crypto 1.1.0 (deprecated upstream); see the security-crypto decision in DECISIONS.md
@Suppress("DEPRECATION")
@Singleton
class SyncSourceRepository @Inject constructor(
    private val syncSourceDao: SyncSourceDao,
    private val encryptedPrefsProvider: Provider<EncryptedSharedPreferences>,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val fingerprintStore: HostFingerprintStore,
    private val gate: SyncConfigurationGate
) {
    private val encryptedPrefs: EncryptedSharedPreferences get() = encryptedPrefsProvider.get()

    /** Serializes save()/delete()/credential-read operations: they mutate or observe
     *  the same (DB row, `pw_<id>` pref) pair, so they must serialize. Saves are not
     *  a hot path, so a single mutex is sufficient and avoids per-id map cleanup. */
    private val saveMutex = Mutex()

    /** 进程内 fail-closed 标记：补偿部分失败后，该 id 的凭证不可信。 */
    private val uncertainCredentials = mutableSetOf<Long>()

    /**
     * Orphan credentials are reconciled once per process on the first subscription, not on
     * every collection: the pass decrypts every `pw_<id>` entry and the browser subscribes on
     * each cold start. A cleanup that could not be persisted re-arms it for the next read.
     */
    private val reconcileOnNextRead = AtomicBoolean(true)

    fun getAllFlow(): Flow<List<SyncSource>> =
        syncSourceDao.getAllFlow()
            .onStart {
                if (reconcileOnNextRead.compareAndSet(true, false)) {
                    try {
                        saveMutex.withLock { withContext(ioDispatcher) { readAllAndReconcile() } }
                    } catch (e: CancellationException) {
                        // A cancelled first subscription must not disarm reconciliation for the process.
                        reconcileOnNextRead.set(true)
                        throw e
                    }
                }
            }
            .map { list -> list.map { it.toInfo() } }

    fun observeHostFingerprint(sourceId: Long): Flow<HostFingerprint?> =
        syncSourceDao.getAllFlow().combine(fingerprintStore.trustStoreChanges) { rows, _ ->
            val source = rows.firstOrNull { it.id == sourceId && it.protocol == SyncProtocol.SFTP.name }
                ?: return@combine null
            withContext(ioDispatcher) {
                try {
                    fingerprintStore.readFingerprint(source.host, source.port)
                } catch (_: SyncException) {
                    null
                }
            }
        }.distinctUntilChanged()

    /**
     * 按 (host, port) 直接观察已信任指纹——不经过 sourceId，供新建源页
     * （尚无 id）在首次测试连接落盘后立即可见（neon P2-3）。
     */
    fun observeHostFingerprint(host: String, port: Int): Flow<HostFingerprint?> =
        fingerprintStore.trustStoreChanges.map {
            withContext(ioDispatcher) {
                try {
                    fingerprintStore.readFingerprint(host, port)
                } catch (_: SyncException) {
                    null
                }
            }
        }.distinctUntilChanged()

    suspend fun getAll(): List<SyncSource> = saveMutex.withLock {
        withContext(ioDispatcher) { readAllAndReconcile().map { it.toInfo() } }
    }

    suspend fun getAllWithCredentials(): List<SyncSource> = saveMutex.withLock {
        withContext(ioDispatcher) { readAllAndReconcile().map { it.toDomainWithCredentials() } }
    }

    suspend fun getById(id: Long): SyncSource? = saveMutex.withLock {
        withContext(ioDispatcher) {
            if (id in uncertainCredentials) throw SyncSourceCredentialUncertainException(id)
            val row = syncSourceDao.getById(id)
            if (row == null) reconcileMissingSource(id)
            row?.toDomainWithCredentials()
        }
    }

    /** Reads endpoint credentials and their revision from the same serialized snapshot. */
    internal suspend fun getByIdWithRevision(id: Long): Pair<SyncSource, String>? = saveMutex.withLock {
        withContext(ioDispatcher) {
            if (id in uncertainCredentials) throw SyncSourceCredentialUncertainException(id)
            val row = syncSourceDao.getById(id) ?: return@withContext null
            row.toDomainWithCredentials() to row.encryptedPassword
        }
    }

    private fun reconcileMissingSource(id: Long) {
        try {
            val key = "pw_$id"
            if (encryptedPrefs.getString(key, null) != null) removeOrphanCredentials(listOf(key))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Log.w(TAG, "Could not reconcile orphan credential")
        }
    }

    private suspend fun readAllAndReconcile(): List<SyncSourceEntity> {
        val rows = syncSourceDao.getAll()
        val liveIds = rows.mapTo(mutableSetOf()) { it.id }
        try {
            val orphanKeys = encryptedPrefs.all.orEmpty().keys.filter { key ->
                val id = key.removePrefix("pw_").toLongOrNull()
                id != null && id > 0 && key == "pw_$id" && id !in liveIds
            }
            removeOrphanCredentials(orphanKeys)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reconcileOnNextRead.set(true)
            Log.w(TAG, "Could not reconcile orphan credentials")
        }
        return rows
    }

    @SuppressLint("ApplySharedPref")
    private fun removeOrphanCredentials(keys: List<String>) {
        if (keys.isEmpty()) return
        try {
            val editor = encryptedPrefs.edit()
            keys.forEach { editor.remove(it) }
            if (!editor.commit()) {
                reconcileOnNextRead.set(true)
                Log.w(TAG, "Could not persist orphan credential cleanup")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reconcileOnNextRead.set(true)
            Log.w(TAG, "Could not remove orphan credentials")
        }
    }

    suspend fun getRelationCount(sourceId: Long): Int =
        syncSourceDao.getRelationCount(sourceId)

    // DB is durable first. Bind the prefs payload to this DB revision so an interruption
    // cannot pair the updated endpoint with a previous password. An explicitly empty password is valid.
    suspend fun save(source: SyncSource): Long = gate.write {
        saveLocked(source)
    }

    @SuppressLint("ApplySharedPref")
    private suspend fun saveLocked(source: SyncSource): Long = saveMutex.withLock {
        // 已取消的调用方拿到锁也不得继续（CE 优先，避免在取消后制造副作用）
        currentCoroutineContext().ensureActive()
        val entity = SyncSourceEntity(
            id = source.id,
            name = source.name,
            protocol = source.protocol.name,
            host = source.host,
            port = source.port,
            username = source.username,
            encryptedPassword = UUID.randomUUID().toString()
        )

        if (source.id != 0L) {
            // Existing source: snapshot old password FIRST (pure read, outside the
            // consistency interval — cancellation here = zero side effects).
            val previousPayload = withContext(ioDispatcher) {
                encryptedPrefs.getString("pw_${source.id}", null)
            }
            currentCoroutineContext().ensureActive()
            // Complete an in-flight save before propagating caller cancellation.
            // A DB failure leaves the old credential untouched. A prefs failure restores
            // the previous payload when possible, which the new row will reject on read.
            withContext(NonCancellable + ioDispatcher) {
                syncSourceDao.upsert(entity)
                try {
                    val prefsOk = encryptedPrefs.edit()
                        .putString("pw_${source.id}", "${entity.encryptedPassword}\n${source.password}")
                        .commit()
                    if (!prefsOk) {
                        // commit() false 前可能已改内存态：false 转主异常，统一恢复
                        throw RuntimeException(
                            "Failed to write encrypted password for source ${source.id}"
                        )
                    }
                } catch (caught: Throwable) {
                    // C8：补偿信息必须挂在**原主异常**上。跨协程边界（Room 事务/NC/IO）
                    // 可能把主异常恢复为同类型副本；只把 suppressed 加在副本上，外层
                    // 再次恢复后副本不可达、补偿诊断丢失。先规范化再补偿/重抛。
                    val main = unwrapCoroutineRecovery(caught)
                    restorePreviousPassword(source.id, previousPayload, main)
                    throw main
                }
                // 全部提交成功后才清除不确定标记：在 NC 区间内执行，
                // 区间外（下方 ensureActive）的取消不会跳过清理。
                uncertainCredentials.remove(source.id)
            }
            currentCoroutineContext().ensureActive() // 提交后取消 → CE，不回滚
            source.id
        } else {
            // New source (id=0): DB first to get the auto-generated ID, then prefs.
            // 同样的窄一致性区间 + 唯一补偿入口（新源：清键 + 回滚行）。
            val savedId = withContext(NonCancellable + ioDispatcher) {
                val savedId = syncSourceDao.upsert(entity)
                try {
                    val prefsOk = encryptedPrefs.edit()
                        .putString("pw_$savedId", "${entity.encryptedPassword}\n${source.password}")
                        .commit()
                    if (!prefsOk) {
                        throw RuntimeException(
                            "Failed to write encrypted password for new source $savedId"
                        )
                    }
                } catch (caught: Throwable) {
                    // C8：同上——补偿前规范化到原主异常（未来 DAO 真挂起抛错也会跨恢复边界）。
                    val main = unwrapCoroutineRecovery(caught)
                    rollbackNewSource(savedId, main)
                    throw main
                }
                uncertainCredentials.remove(savedId)
                savedId
            }
            currentCoroutineContext().ensureActive()
            savedId
        }
    }

    /** Room enforces FK RESTRICT before credential cleanup. An interrupted cleanup is retried on read. */
    suspend fun delete(id: Long) = gate.write {
        deleteLocked(id)
    }

    private suspend fun deleteLocked(id: Long) = saveMutex.withLock {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable + ioDispatcher) {
            val previous = syncSourceDao.getById(id)
            // Determine sharing before committing the delete, with source edits serialized.
            val clearTrust = previous?.protocol == SyncProtocol.SFTP.name &&
                syncSourceDao.getAll().none {
                    it.id != id && it.protocol == SyncProtocol.SFTP.name &&
                        it.host.equals(previous.host, ignoreCase = true) && it.port == previous.port
                }
            syncSourceDao.deleteById(id)
            uncertainCredentials.remove(id)
            removeOrphanCredentials(listOf("pw_$id"))
            if (clearTrust) {
                try {
                    fingerprintStore.forget(previous.host, previous.port)
                } catch (_: SyncException) {
                    Log.w(TAG, "Could not remove unused host trust")
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    suspend fun forgetHostFingerprint(confirmed: HostFingerprint): HostFingerprintForgetResult = gate.write {
        withContext(ioDispatcher) { fingerprintStore.forgetIfMatches(confirmed) }
    }

    /**
     * 补偿：恢复 [id] 的旧凭证（有旧值 → 写回；无旧值 → remove 键）。
     * 补偿各步独立尝试：失败记为 [main] 的 suppressed（程序可观察性，日志只是补充），
     * 并将该 id 标记为凭证状态不确定（读取 fail-closed）。
     */
    @SuppressLint("ApplySharedPref")
    private suspend fun restorePreviousPassword(id: Long, prev: String?, main: Throwable) {
        try {
            val restored = encryptedPrefs.edit().apply {
                if (prev != null) putString("pw_$id", prev) else remove("pw_$id")
            }.commit()
            if (!restored) {
                main.addSuppressed(
                    RuntimeException("credential restore commit failed for source id=$id")
                )
                markUncertain(id)
            }
        } catch (e: CancellationException) {
            markUncertain(id)
            throw if (main is CancellationException) main else e
        } catch (t: Throwable) {
            // 自抑制保护：补偿异常与主异常同对象时不可 addSuppressed（会 IAE）
            if (t !== main) main.addSuppressed(t)
            markUncertain(id)
        }
    }

    /**
     * 新源补偿：清新键 + 回滚 DB 行（各自独立尝试；失败 suppressed；行回滚失败 ⇒
     * 该 id 凭证状态不确定）。补偿中的取消优先传播。
     */
    @SuppressLint("ApplySharedPref")
    private suspend fun rollbackNewSource(savedId: Long, main: Throwable) {
        try {
            val cleared = encryptedPrefs.edit().remove("pw_$savedId").commit()
            if (!cleared) {
                main.addSuppressed(
                    RuntimeException("credential cleanup commit failed for source id=$savedId")
                )
            }
        } catch (e: CancellationException) {
            markUncertain(savedId)
            throw if (main is CancellationException) main else e
        } catch (t: Throwable) {
            if (t !== main) main.addSuppressed(t)
        }
        var rowRolledBack = true
        try {
            syncSourceDao.deleteById(savedId)
        } catch (e: CancellationException) {
            markUncertain(savedId)
            throw if (main is CancellationException) main else e
        } catch (t: Throwable) {
            if (t !== main) main.addSuppressed(t)
            rowRolledBack = false
        }
        if (!rowRolledBack) markUncertain(savedId)
    }

    private fun markUncertain(id: Long) {
        // 状态先行：即使日志故障也必须先完成标记，不得因诊断失败跳过 fail-closed。
        uncertainCredentials.add(id)
        try {
            Log.w(TAG, "Credential state marked uncertain for source id=$id")
        } catch (t: Throwable) {
            // 诊断边界：best-effort 日志故障不得逃逸进入补偿调用方遮盖主异常。
            // 此处只包裹非挂起的 Log 调用，不经过也不吞任何业务 CE。
        }
    }

    private fun SyncSourceEntity.toInfo() = SyncSource(
        id = id,
        name = name,
        protocol = SyncProtocol.valueOf(protocol),
        host = host,
        port = port,
        username = username,
        password = "",
        createdAt = createdAt
    )

    private fun SyncSourceEntity.toDomainWithCredentials(): SyncSource {
        if (id in uncertainCredentials) throw SyncSourceCredentialUncertainException(id)
        val payload = encryptedPrefs.getString("pw_$id", null)
        val prefix = "$encryptedPassword\n"
        val password = payload?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: throw SyncSourceCredentialUncertainException(
            id, SyncSourceCredentialUncertainException.State.MISSING
        )
        return toInfo().copy(password = password)
    }

    companion object {
        private const val TAG = "SyncSourceRepo"
    }
}

/**
 * C8：剥离协程 stacktrace recovery 生成的**框架副本层**，返回其保留的原主异常。
 *
 * 只在以下条件全部成立时剥一层：当前层与 cause **同运行时类型**、当前层堆栈含
 * 精确恢复帧（`_COROUTINE._BOUNDARY` / `_` / `CoroutineDebugging.kt`，不绑行号）、
 * 当前层 suppressed 为空（不静默丢弃已有诊断）。无 cause / 类型不同 / 无标识 /
 * 已有 suppressed → 停在当前层；cause 图成环 → 返回原输入。不比较 message、
 * 不无条件取 root cause、不吞业务 wrapper（同类型普通业务包装因无恢复帧被保留）。
 *
 * 兼容边界（非安全边界）：识别依赖当前协程版本的恢复格式；kotlinx.coroutines
 * 依赖升级后应由 `SyncSourceRepositoryTest` 第 10 节回归重新验证。
 */
internal fun unwrapCoroutineRecovery(error: Throwable): Throwable {
    val seen = java.util.IdentityHashMap<Throwable, Boolean>()
    var current = error
    while (true) {
        // 异常图异常（成环等）时保守返回输入：不无限循环，也不任意选根。
        if (seen.put(current, true) != null) return error
        val cause = current.cause ?: return current
        if (cause.javaClass != current.javaClass) return current
        val hasRecoveryBoundary = current.stackTrace.any {
            it.className == "_COROUTINE._BOUNDARY" &&
                it.methodName == "_" &&
                it.fileName == "CoroutineDebugging.kt"
        }
        if (!hasRecoveryBoundary) return current
        // 需要剥离的框架外层均为空 suppressed；非空说明该层承载诊断，不丢。
        if (current.suppressed.isNotEmpty()) return current
        if (seen.containsKey(cause)) return error
        current = cause
    }
}
