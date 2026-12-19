package cn.vectory.syncplayer.data.repository

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.dao.SyncSourceDao
import cn.vectory.syncplayer.data.local.entity.SyncSourceEntity
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import java.util.concurrent.Callable
import javax.inject.Provider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * C3：[SyncSourceRepository] 凭证 I/O 线程归属 + 提交一致性 + 取消语义。
 *
 * 证据边界（如实声明）：
 * - prefs = [StatefulPrefsFake]（共享、精确 editor：独立 pending、commit 先改 memory、
 *   true 才落 disk、脚本化 false/throw）；事件全序 + 最终 memory/disk 双态双重验收；
 * - DB = 真实 Room（Robolectric in-memory）或 mockk DAO（屏障/注错需要）。真实 SQLite
 *   删除顺序和外键约束证据在 [SyncSourceRepositoryRoomTxTest]；
 * - **每个场景 repository 只构造一次**（标记/锁必须同一实例内观察）；
 * - 屏障 = 真实事件（CompletableDeferred 到达 + release / CountDownLatch 门），
 *   finally 必开，无自旋无 sleep；runCurrent 仅启动子协程。
 * 断言枚举/次数/顺序/最终状态，绝不断言用户文案；输入不含真实秘密。
 * 断言枚举/次数/顺序/最终状态，绝不断言用户文案；输入不含真实秘密。
 *
 * deliberate: stay on security-crypto 1.1.0 (deprecated upstream); see the security-crypto decision in DECISIONS.md
 */
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncSourceRepositoryTest {

    private val fake = StatefulPrefsFake()
    private val encryptedPrefs = mockk<EncryptedSharedPreferences>(relaxed = true)
    private val dao = mockk<SyncSourceDao>(relaxed = true)
    private lateinit var db: AppDatabase
    private lateinit var mainThread: Thread

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "c3-io").apply { isDaemon = true }
    }
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    private fun ioThread(): Thread = ioExecutor.submit(Callable { Thread.currentThread() }).get()

    /** Robolectric 下真实的 TOFU 信任库适配器（仓库只面向 [HostFingerprintStore] 端口）。 */
    private fun fingerprintStore(
        context: android.content.Context = ApplicationProvider.getApplicationContext()
    ): HostFingerprintStore = cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier(context)

    @Test
    fun credentialKeyFailureDoesNotBlockStartupSourceList() = runTest {
        val prefs = mockk<Provider<EncryptedSharedPreferences>>()
        every { prefs.get() } throws GeneralSecurityException()
        coEvery { dao.getAll() } returns emptyList()
        every { dao.getAllFlow() } returns flowOf(emptyList())
        val repository = SyncSourceRepository(dao, prefs, ioDispatcher, fingerprintStore(), SyncConfigurationWrites)

        verify(exactly = 0) { prefs.get() }
        assertEquals(0, repository.getAllFlow().first().size)
        verify(exactly = 1) { prefs.get() }
    }

    @Test
    fun `shared SFTP trust is persisted and cleared only with the last source`() = runTest {
        val temp = java.nio.file.Files.createTempDirectory("repo-host-fingerprint").toFile()
        try {
            val context = mockk<android.content.Context> { every { filesDir } returns temp }
            val repo = SyncSourceRepository(
            db.syncSourceDao(), { encryptedPrefs }, ioDispatcher, fingerprintStore(context), SyncConfigurationWrites
        )
            val first = db.syncSourceDao().upsert(entity(0L))
            val second = db.syncSourceDao().upsert(entity(0L).copy(host = "H"))
            assertNull(repo.observeHostFingerprint(first).first())

            val key = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                .generateKeyPair().public
            val verifier = cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier(context)
            assertTrue(verifier.verify("h", 22, key))
            val accepted = repo.observeHostFingerprint(first).first()
            assertNotNull(accepted)
            assertEquals(22, accepted!!.port)
            assertTrue(accepted.acceptedAtEpochMs > 0)

            repo.delete(first)
            assertNotNull(repo.observeHostFingerprint(second).first())
            repo.delete(second)
            assertEquals(0, temp.listFiles()!!.size)
        } finally {
            temp.deleteRecursively()
        }
    }

    /** 每个测试恰构造一次；同一实例承担该场景全部 save/read/delete。 */
    private fun newRepository(
        dao: SyncSourceDao = this.dao,
        gate: SyncConfigurationGate = SyncConfigurationWrites
    ): SyncSourceRepository =
        SyncSourceRepository(dao, { encryptedPrefs }, ioDispatcher, fingerprintStore(), gate)

    // =========================================================================
    // C7 诊断补强：不改通过标准、不吞原断言。AssertionError → 附加可读诊断，
    // 原失败作为 cause、observed 作为 suppressed（JUnit XML 会完整打印其
    // cause/suppressed 栈）。cause 遍历用 IdentityHashMap 防身份循环。
    // 不做未证实的 recovery 标记识别 / rootCause 比较 / sentinel 统一。
    // =========================================================================

    private fun describeCauseChain(t: Throwable?): String {
        if (t == null) return "null"
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        val sb = StringBuilder()
        var cur: Throwable? = t
        while (cur != null && seen.put(cur, true) == null) {
            sb.append(cur::class.java.name).append('@').append(System.identityHashCode(cur))
            cur = cur.cause
            if (cur != null) sb.append(" -> ")
        }
        if (cur != null) sb.append(" ->(identity cycle stopped)")
        sb.append(" | suppressedCount=").append(t.suppressed.size)
        t.suppressed.forEachIndexed { i, s ->
            sb.append(" | suppressed[$i]=")
                .append(s::class.java.name).append('@').append(System.identityHashCode(s))
        }
        return sb.toString()
    }

    private fun assertWithObservedFailure(
        observed: Throwable?,
        key: String,
        injected: List<Throwable?>,
        block: () -> Unit
    ) {
        try {
            block()
        } catch (original: AssertionError) {
            val diag = buildString {
                appendLine("== C7 observed-failure diagnostics ==")
                appendLine("events=${credentialEvents()}")
                appendLine("commitScriptRemaining=${fake.commitScript.toList()}")
                appendLine("key[$key] memory=${fake.memory[key]} disk=${fake.disk[key]}")
                appendLine("memoryAll=${fake.memory}")
                appendLine("diskAll=${fake.disk}")
                appendLine("observed=${describeCauseChain(observed)}")
                injected.forEachIndexed { i, t ->
                    appendLine("injected[$i]=${t?.let { it::class.java.name + "@" + System.identityHashCode(it) }}")
                }
            }.trimEnd()
            val enriched = AssertionError("$diag\n原始断言: ${original.message}")
            enriched.initCause(original) // 原失败作为 cause：保留原断言语义
            observed?.let { enriched.addSuppressed(it) } // observed 完整栈进 XML
            throw enriched
        }
    }

    private fun existingSource(password: String = "new-pw") = SyncSource(
        id = 5L, name = "nas", protocol = SyncProtocol.SFTP, host = "192.168.1.10",
        port = 22, username = "mar", password = password
    )

    private fun entity(id: Long, name: String = "nas") = SyncSourceEntity(
        id = id, name = name, protocol = "SFTP", host = "h", port = 22,
        username = "u", encryptedPassword = "ENCRYPTED"
    )

    private fun credentialEvents(): List<String> = fake.events.map { event ->
        if (event.startsWith("put:") && '\n' in event) {
            event.substringBefore('=') + "=" + event.substringAfter('\n')
        } else event
    }

    private fun storedPassword(payload: String?): String? = payload?.substringAfter('\n')

    @Before
    fun setUp() {
        mainThread = Thread.currentThread()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        every { encryptedPrefs.getString(any(), any()) } answers {
            fake.getString(firstArg(), secondArg())
        }
        every { encryptedPrefs.all } answers { fake.memory.toMap() }
        every { encryptedPrefs.edit() } answers { fake.newEditorMock() }
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 5L }
        coEvery { dao.getById(any()) } answers { null }
    }

    @After
    fun tearDown() {
        db.close()
        ioExecutor.shutdownNow()
    }

    // =========================================================================
    // 1) 注入 IO dispatcher 承载凭证读（次数 + 线程；单一 repository 实例）
    // =========================================================================

    @Test
    fun `credential reads run once per row on the injected io dispatcher`() = runTest {
        val real = db.syncSourceDao()
        real.upsert(entity(0L, "a").copy(encryptedPassword = "revision-a"))
        real.upsert(entity(0L, "b").copy(encryptedPassword = "revision-b"))
        val repository = newRepository(real)

        fake.memory["pw_1"] = "revision-a\none"
        fake.memory["pw_2"] = "revision-b\ntwo"
        val before = fake.getStringCalls
        assertNotNull(repository.getById(1L))
        val afterOne = fake.getStringCalls
        val list = repository.getAllWithCredentials()

        assertEquals(2, list.size)
        assertEquals("getById reads credentials exactly once", before + 1, afterOne)
        assertEquals("getAllWithCredentials reads once per row", afterOne + 2, fake.getStringCalls)
        val io = ioThread()
        assertTrue(
            "all credential reads on injected io thread, got ${fake.threads.map { it.name }}",
            fake.threads.all { it === io }
        )
    }

    // =========================================================================
    // 2) save 全序 + 最终 memory/disk 双态
    // =========================================================================

    @Test
    fun `save existing source commits db then prefs in exact order`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()

        val id = repository.save(existingSource())

        assertEquals(5L, id)
        assertEquals(
            listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:true"),
            credentialEvents()
        )
        assertEquals("new-pw", storedPassword(fake.disk["pw_5"]))
        assertEquals("new-pw", storedPassword(fake.memory["pw_5"]))
    }

    @Test
    fun `save and delete each enter the configuration gate exactly once`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val gate = CountingGate()
        val repository = newRepository(gate = gate)

        repository.save(existingSource())
        assertEquals(1, gate.writes)

        repository.delete(5L)
        assertEquals(2, gate.writes)
    }

    @Test
    fun `forgetHostFingerprint clears the host and port once inside the configuration gate`() = runTest {
        val store = mockk<HostFingerprintStore>(relaxed = true)
        val gate = CountingGate()
        val repository = SyncSourceRepository(dao, { encryptedPrefs }, ioDispatcher, store, gate)

        val confirmed = HostFingerprint("h", 2222, "algo", "fingerprint", 1L)
        var actualThread: Thread? = null
        every { store.forgetIfMatches(confirmed) } answers {
            actualThread = Thread.currentThread()
            HostFingerprintForgetResult.CLEARED
        }
        assertEquals(HostFingerprintForgetResult.CLEARED, repository.forgetHostFingerprint(confirmed))

        assertSame(ioThread(), actualThread)
        verify(exactly = 1) { store.forgetIfMatches(confirmed) }
        assertEquals(1, gate.writes)
    }

    @Test
    fun `queued confirmation must retain replacement fingerprint`() = runTest {
        val temp = java.nio.file.Files.createTempDirectory("host-replacement").toFile()
        try {
            val context = mockk<android.content.Context> { every { filesDir } returns temp }
            val store = cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier(context)
            val generator = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
            assertTrue(store.verify("h", 22, generator.generateKeyPair().public))
            val confirmed = store.readFingerprint("h", 22)!!
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gate = object : SyncConfigurationGate {
                override val mutex = Mutex()
                override val revision = 0L
                override suspend fun <T> write(block: suspend () -> T): T {
                    entered.complete(Unit)
                    release.await()
                    return block()
                }
            }
            val repository = SyncSourceRepository(dao, { encryptedPrefs }, ioDispatcher, store, gate)
            var result: HostFingerprintForgetResult? = null
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                result = repository.forgetHostFingerprint(confirmed)
            }
            entered.await()
            store.forget("h", 22)
            assertTrue(store.verify("h", 22, generator.generateKeyPair().public))
            val replacement = store.readFingerprint("h", 22)
            release.complete(Unit)
            job.join()
            assertEquals(HostFingerprintForgetResult.REPLACED, result)
            assertEquals(replacement, store.readFingerprint("h", 22))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `queued confirmation reports already removed when entry disappears before execution`() = runTest {
        val temp = java.nio.file.Files.createTempDirectory("host-removed").toFile()
        try {
            val context = mockk<android.content.Context> { every { filesDir } returns temp }
            val store = cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier(context)
            val key = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                .generateKeyPair().public
            assertTrue(store.verify("h", 22, key))
            val confirmed = store.readFingerprint("h", 22)!!
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gate = object : SyncConfigurationGate {
                override val mutex = Mutex()
                override val revision = 0L
                override suspend fun <T> write(block: suspend () -> T): T {
                    entered.complete(Unit)
                    release.await()
                    return block()
                }
            }
            val repository = SyncSourceRepository(dao, { encryptedPrefs }, ioDispatcher, store, gate)
            var result: HostFingerprintForgetResult? = null
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                result = repository.forgetHostFingerprint(confirmed)
            }
            entered.await()
            store.forget("h", 22)
            release.complete(Unit)
            job.join()
            assertEquals(HostFingerprintForgetResult.ALREADY_REMOVED, result)
            assertNull(store.readFingerprint("h", 22))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun `forgetHostFingerprint propagates a storage failure unchanged`() = runTest {
        val store = mockk<HostFingerprintStore>(relaxed = true)
        val failure = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        val confirmed = HostFingerprint("h", 22, "algo", "fingerprint", 1L)
        every { store.forgetIfMatches(confirmed) } throws failure
        val gate = CountingGate()
        val repository = SyncSourceRepository(dao, { encryptedPrefs }, ioDispatcher, store, gate)

        val thrown = runCatching { repository.forgetHostFingerprint(confirmed) }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(1, gate.writes)
    }

    @Test
    fun `save new source commits db then prefs and returns generated id`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        val repository = newRepository()

        val id = repository.save(existingSource().copy(id = 0L))

        assertEquals(7L, id)
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:true"),
            credentialEvents()
        )
        assertEquals("new-pw", storedPassword(fake.disk["pw_7"]))
    }

    // =========================================================================
    // 3) 唯一恢复入口：commit false / commit throws（内存已变后）/ DB 失败 / DAO CE
    // =========================================================================

    @Test
    fun `existing commit false restores old value with final memory and disk state`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        fake.commitScript.addLast(false) // 主写：内存已改、返回 false
        fake.commitScript.addLast(true)  // 恢复写
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        assertTrue(thrown is RuntimeException)
        assertEquals(
            listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:false", "put:pw_5=old-pw", "commit:true"),
            credentialEvents()
        )
        assertEquals("old-pw", fake.memory["pw_5"])
        assertEquals("old-pw", fake.disk["pw_5"])
    }

    @Test
    fun `existing commit throws after memory applied restores and keeps scripted main`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val ioBoom = RuntimeException("prefs io boom")
        fake.commitScript.addLast(ioBoom) // 内存已应用后抛出
        fake.commitScript.addLast(true)
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // C7：先路径验收（原验收全保留），再异常身份（诊断包覆，不改通过标准）
        assertEquals(
            listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:throw", "put:pw_5=old-pw", "commit:true"),
            credentialEvents()
        )
        assertEquals("old-pw", fake.memory["pw_5"])
        assertEquals("old-pw", fake.disk["pw_5"])
        assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(ioBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
        }
    }

    @Test
    fun `existing db failure leaves prefs unchanged and rethrows`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val boom = IllegalStateException("db boom")
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert:boom"); throw boom }
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // C7：先路径验收，再异常身份
        assertEquals(
            listOf("get:pw_5", "upsert:boom"),
            credentialEvents()
        )
        assertEquals(0, fake.events.count { it.startsWith("put:") })
        assertEquals("old-pw", fake.disk["pw_5"])
        assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(boom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(boom, primary)
        }
    }

    @Test
    fun `dao cancellation exception propagates before changing prefs`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val daoCe = CancellationException("dao internal ce")
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert:ce"); throw daoCe }
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // C7：先路径验收，再异常身份
        assertEquals(0, fake.events.count { it.startsWith("put:") })
        assertEquals("old-pw", fake.disk["pw_5"])
        assertEquals("old-pw", fake.memory["pw_5"])
        assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(daoCe)) {
            assertTrue("外层仍以 CE 传播", thrown is CancellationException)
            val primary = unwrapCoroutineRecovery(thrown!!)
            assertSame("DAO 主动 CE 原样保留（规范化后原对象）", daoCe, primary)
        }
    }

    @Test
    fun `restore failure marks uncertain and only full success clears it`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()

        // 第一次失败：DB 成功、主写失败、恢复失败 → uncertain
        val boom = IllegalStateException("prefs boom")
        fake.commitScript.addLast(boom)
        fake.commitScript.addLast(false)
        val first = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // C7：先 fail-closed 路径验收（状态类），再异常身份（诊断包覆）
        val blocked = runCatching { repository.getById(5L) }.exceptionOrNull()
        assertTrue(blocked is SyncSourceCredentialUncertainException)
        assertEquals(5L, (blocked as SyncSourceCredentialUncertainException).sourceId)
        assertEquals(SyncSourceCredentialUncertainException.State.UNCERTAIN, blocked.state)
        assertWithObservedFailure(first, key = "pw_5", injected = listOf(boom)) {
            val primary = first?.let { unwrapCoroutineRecovery(it) }
            assertSame(boom, primary)
            assertEquals("补偿失败程序可观察：suppressed 恰一（在 primary 上）", 1, primary!!.suppressed.size)
        }

        // 第二次重存失败但恢复成功：标记保持（完整成功才清除）
        val boom2 = IllegalStateException("prefs boom 2")
        fake.commitScript.addLast(boom2)
        fake.commitScript.addLast(true)
        runCatching { repository.save(existingSource()) }.exceptionOrNull()
        assertTrue(
            "恢复成功的失败重存仍拒绝读取",
            runCatching { repository.getById(5L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )

        // 第三次完整成功：清除标记，读取恢复
        var row = entity(5L)
        coEvery { dao.upsert(any()) } coAnswers { row = firstArg(); 5L }
        coEvery { dao.getById(5L) } answers { row }
        assertEquals(5L, repository.save(existingSource(password = "fixed-pw")))
        assertEquals("fixed-pw", repository.getById(5L)?.password)
    }

    @Test
    fun `successful repair with caller cancellation still clears the uncertain mark`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()

        // 制造 uncertain：主写 false + 恢复 false
        fake.commitScript.addLast(false)
        fake.commitScript.addLast(false)
        runCatching { repository.save(existingSource()) }.exceptionOrNull()
        assertTrue(runCatching { repository.getById(5L) }.exceptionOrNull() is SyncSourceCredentialUncertainException)

        // 成功重存 + 区间内取消：NC 内完成提交并清除标记，区间外 CE
        fake.commitScript.addLast(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var row = entity(5L)
        coEvery { dao.upsert(any()) } coAnswers {
            row = firstArg()
            entered.complete(Unit); release.await(); fake.events.add("upsert"); 5L
        }
        val caught = mutableListOf<Throwable>()
        val job = launch {
            try { repository.save(existingSource(password = "fixed-pw")) } catch (t: Throwable) { caught.add(t) }
        }
        try {
            testScheduler.runCurrent()
            entered.await()
            job.cancel(CancellationException("mid-unit"))
            release.complete(Unit)
            job.join()

            assertTrue(caught.single() is CancellationException)
            assertEquals("fixed-pw", storedPassword(fake.disk["pw_5"]))
            // 标记已在 NC 内清理（取消不能跳过）：读取不再 fail-closed
            coEvery { dao.getById(5L) } answers { row }
            assertEquals("fixed-pw", repository.getById(5L)?.password)
        } finally {
            job.cancel()
            release.complete(Unit)
        }
    }

    // =========================================================================
    // 4) 新源：commit false / throws 都清新键 + 回滚行；回滚失败 suppressed
    // =========================================================================

    @Test
    fun `new source commit false clears new key and rolls back db row`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:${firstArg<Long>()}") }
        fake.commitScript.addLast(false)
        fake.commitScript.addLast(true)
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        assertTrue(thrown is RuntimeException)
        assertEquals(0, thrown!!.suppressed.size)
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:false", "remove:pw_7", "commit:true", "deleteById:7"),
            credentialEvents()
        )
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertTrue(!fake.memory.containsKey("pw_7"))
    }

    @Test
    fun `new source commit throw keeps scripted main and still compensates`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:${firstArg<Long>()}") }
        val ioBoom = RuntimeException("prefs io boom")
        fake.commitScript.addLast(ioBoom)
        fake.commitScript.addLast(true)
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7：先路径验收，再异常身份
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:throw", "remove:pw_7", "commit:true", "deleteById:7"),
            credentialEvents()
        )
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(ioBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
        }
    }

    @Test
    fun `new source rollback row failure is suppressed and marks id uncertain`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        val rowBoom = IllegalStateException("row delete boom")
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:boom"); throw rowBoom }
        fake.commitScript.addLast(false)
        fake.commitScript.addLast(true)
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7（0 案例一）：脚本保持 [false, true] 不变；补全路径验收：
        // 主写 false → 清键 true → 行回滚 throws；先验收完整事件/次数/脚本耗尽/双态/拒读。
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:false", "remove:pw_7", "commit:true", "deleteById:boom"),
            credentialEvents()
        )
        assertEquals("回滚尝试恰一次", 1, fake.events.count { it == "deleteById:boom" })
        assertEquals("脚本消费尽", 0, fake.commitScript.size)
        assertTrue(!fake.memory.containsKey("pw_7"))
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertTrue(
            "遗留行 fail-closed",
            runCatching { repository.getById(7L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(rowBoom)) {
            assertTrue(thrown is RuntimeException)
            val primary = unwrapCoroutineRecovery(thrown!!)
            assertEquals(1, primary.suppressed.size)
            assertSame(rowBoom, primary.suppressed[0])
        }
    }

    // =========================================================================
    // 5) 取消：自取消直接调用 / 等待互斥锁取消 / 快照期间取消（无自旋）
    // =========================================================================

    @Test
    fun `self-cancelled caller enters repo and fails before any store access`() = runTest {
        val repository = newRepository()
        val caught = mutableListOf<Throwable>()

        val job = launch {
            val self = kotlin.coroutines.coroutineContext[Job]!!
            self.cancel(CancellationException("self-cancel"))
            try {
                repository.save(existingSource())
            } catch (t: Throwable) {
                caught.add(t)
            }
        }
        testScheduler.runCurrent()
        job.join()

        assertEquals(1, caught.size)
        assertTrue(caught[0] is CancellationException)
        assertEquals("进入 repo 但未触及快照/存储", 0, fake.getStringCalls)
        assertTrue(fake.events.isEmpty())
    }

    @Test
    fun `cancelled waiter blocked on mutex exits with CE without side effects`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { dao.upsert(any()) } coAnswers {
            entered.complete(Unit); release.await(); fake.events.add("upsert"); 5L
        }

        val holder = launch {
            try { repository.save(existingSource()) } catch (_: Throwable) { }
        }
        val waiterCaught = mutableListOf<Throwable>()
        try {
            testScheduler.runCurrent()
            entered.await() // holder 持锁、位于 NC 区间内 DB 屏障

            val waiter = launch {
                try { repository.save(existingSource()) } catch (t: Throwable) { waiterCaught.add(t) }
            }
            testScheduler.runCurrent()
            waiter.cancel(CancellationException("while-waiting"))
            waiter.join()

            assertEquals(1, waiterCaught.size)
            assertTrue(waiterCaught[0] is CancellationException)
            assertEquals(
                "等待者零副作用，holder 独占存储对",
                listOf("get:pw_5"),
                credentialEvents()
            )
        } finally {
            release.complete(Unit)
            holder.cancel()
        }
        holder.join()
    }

    @Test
    fun `cancellation during snapshot leaves both stores untouched without spinning`() = runTest {
        val repository = newRepository()
        val reached = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        fake.snapshotReached = reached
        fake.snapshotGate = gate
        val caught = mutableListOf<Throwable>()

        val job = launch {
            try { repository.save(existingSource()) } catch (t: Throwable) { caught.add(t) }
        }
        try {
            reached.await() // 真实事件挂起等待（io 线程已进入 getString、阻塞于门）
            job.cancel(CancellationException("during-snapshot"))
            gate.countDown()
            job.join()

            assertEquals(1, caught.size)
            assertTrue(caught[0] is CancellationException)
            assertEquals(1, fake.getStringCalls)
            assertTrue(
                "无任何修改事件",
                fake.events.none { it.startsWith("put:") || it.startsWith("commit:") }
            )
        } finally {
            gate.countDown()
            job.cancel()
        }
    }

    // =========================================================================
    // 6) 区间内 / 同 dispatcher 取消：完成已提交单元，不回滚
    // =========================================================================

    @Test
    fun `cancellation between stores completes the unit and does not roll back`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { dao.upsert(any()) } coAnswers {
            entered.complete(Unit); release.await(); fake.events.add("upsert"); 5L
        }
        val caught = mutableListOf<Throwable>()
        val job = launch {
            try { repository.save(existingSource()) } catch (t: Throwable) { caught.add(t) }
        }
        try {
            testScheduler.runCurrent()
            entered.await()
            job.cancel(CancellationException("mid-unit"))
            release.complete(Unit)
            job.join()

            assertEquals(1, caught.size)
            assertTrue(caught[0] is CancellationException)
            assertEquals(
                listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:true"),
                credentialEvents()
            )
            assertEquals("new-pw", storedPassword(fake.disk["pw_5"]))
            assertEquals("new-pw", storedPassword(fake.memory["pw_5"]))
        } finally {
            job.cancel()
            release.complete(Unit)
        }
    }

    @Test
    fun `caller cancellation on the same io dispatcher still delivers CE after the unit`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val repository = newRepository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { dao.upsert(any()) } coAnswers {
            entered.complete(Unit); release.await(); fake.events.add("upsert"); 5L
        }
        val caught = mutableListOf<Throwable>()
        val job = launch(ioDispatcher) {
            try { repository.save(existingSource()) } catch (t: Throwable) { caught.add(t) }
        }
        try {
            entered.await()
            job.cancel(CancellationException("same-dispatcher"))
            release.complete(Unit)
            job.join()

            assertEquals(1, caught.size)
            assertTrue(caught[0] is CancellationException)
            assertEquals("new-pw", storedPassword(fake.disk["pw_5"]))
        } finally {
            job.cancel()
            release.complete(Unit)
        }
    }

    // =========================================================================
    // 7) 读取共享互斥锁：读者自己的结果（不吞异常再另读冒证据）
    // =========================================================================

    @Test
    fun `reader blocked by mutex observes the committed pair in its own result`() = runTest {
        val rows = LinkedHashMap<Long, SyncSourceEntity>()
        rows[5L] = entity(5L, name = "old-name")
        val stateful = mockk<SyncSourceDao>(relaxed = true)
        coEvery { stateful.upsert(any()) } coAnswers {
            val e = firstArg<SyncSourceEntity>()
            enteredTx?.complete(Unit)
            releaseTx?.await()
            rows[e.id] = e.copy(name = "new-name")
            fake.events.add("upsert"); e.id
        }
        coEvery { stateful.getAll() } answers { rows.values.toList() }
        val repository = newRepository(stateful)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        enteredTx = entered; releaseTx = release
        val readerResult = CompletableDeferred<List<SyncSource>>()
        val reader = launch(start = CoroutineStart.LAZY) {
            try {
                readerResult.complete(repository.getAllWithCredentials())
            } catch (t: Throwable) {
                readerResult.completeExceptionally(t)
            }
        }
        val writer = launch {
            try { repository.save(existingSource()) } catch (_: Throwable) { }
        }
        try {
            testScheduler.runCurrent()
            entered.await() // writer 持锁、位于 DB 屏障

            reader.start() // 此时才发起读取
            testScheduler.runCurrent() // reader 运行 → 阻塞于互斥锁
            assertEquals(
                "reader 未进 DAO/prefs",
                listOf("get:pw_5"),
                credentialEvents()
            )

            release.complete(Unit)
            writer.join()
            val snapshot = readerResult.await() // 读者自己的结果
            assertEquals("new-name", snapshot.single { it.id == 5L }.name)
            assertEquals("new-pw", snapshot.single { it.id == 5L }.password)
            val upsertIdx = fake.events.indexOfFirst { it == "upsert" }
            val readerGetIdx = fake.events.indexOfLast { it == "get:pw_5" }
            assertTrue("reader 的读取在 writer 提交之后", readerGetIdx > upsertIdx)
        } finally {
            release.complete(Unit)
            reader.cancel(); writer.cancel()
            enteredTx = null; releaseTx = null
        }
    }

    private var enteredTx: CompletableDeferred<Unit>? = null
    private var releaseTx: CompletableDeferred<Unit>? = null

    // =========================================================================
    // 8) delete：区间内取消完成双存储（mock DAO 屏障）
    // =========================================================================

    @Test
    fun `cancellation during delete completes both stores then propagates`() = runTest {
        fake.memory["pw_9"] = "old-pw"
        fake.disk["pw_9"] = "old-pw"
        val dao = mockk<SyncSourceDao>(relaxed = true)
        coEvery { dao.deleteById(any()) } coAnswers {
            enteredDel?.complete(Unit); releaseDel?.await(); fake.events.add("deleteById:9")
        }
        val repository = newRepository(dao)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        enteredDel = entered; releaseDel = release
        val caught = mutableListOf<Throwable>()
        val job = launch {
            try { repository.delete(9L) } catch (t: Throwable) { caught.add(t) }
        }
        try {
            testScheduler.runCurrent()
            entered.await()
            job.cancel(CancellationException("mid-delete"))
            release.complete(Unit)
            job.join()

            assertEquals(1, caught.size)
            assertTrue(caught[0] is CancellationException)
            assertEquals(
                listOf("deleteById:9", "remove:pw_9", "commit:true"),
                credentialEvents()
            )
            assertTrue(!fake.disk.containsKey("pw_9"))
            assertTrue(!fake.memory.containsKey("pw_9"))
            // 凭证操作不得在测试主线程
            fake.getStringThreadAssert(mainThread)
        } finally {
            job.cancel()
            release.complete(Unit)
            enteredDel = null; releaseDel = null
        }
    }

    // =========================================================================
    // 9) C5 最低矩阵：补偿各尝试恰一次、主身份不变、自抑制、fail-closed、日志故障
    //    脚本消费顺序均在注释中标明（队首 → 队尾依次出队）。
    // =========================================================================

    @Test
    fun `new source main throw with clear-key false still deletes db row exactly once`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:${firstArg<Long>()}") }
        val ioBoom = RuntimeException("prefs io boom")
        fake.commitScript.addLast(ioBoom) // ① 主写：内存已变后抛出
        fake.commitScript.addLast(false)  // ② 清键：内存已删、返回 false
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7：先路径验收，再异常身份（脚本消费顺序 ①主写 throws ②清键 false）
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:throw", "remove:pw_7", "commit:false", "deleteById:7"),
            credentialEvents()
        )
        assertEquals("DB 回滚行恰一次", 1, fake.events.count { it == "deleteById:7" })
        assertTrue(!fake.memory.containsKey("pw_7"))
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(ioBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
            assertEquals("清键失败恰一个 suppressed marker（在 primary 上）", 1, primary!!.suppressed.size)
        }
    }

    @Test
    fun `new source main throw with clear-key throw still deletes db row exactly once`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:${firstArg<Long>()}") }
        val ioBoom = RuntimeException("prefs io boom")
        val clearBoom = IllegalStateException("clear boom")
        fake.commitScript.addLast(ioBoom)   // ① 主写 throws
        fake.commitScript.addLast(clearBoom) // ② 清键 throws
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7：先路径验收，再异常身份（①主写 throws ②清键 throws）
        assertEquals(
            listOf("upsert", "put:pw_7=new-pw", "commit:throw", "remove:pw_7", "commit:throw", "deleteById:7"),
            credentialEvents()
        )
        assertEquals(1, fake.events.count { it == "deleteById:7" })
        assertTrue(!fake.memory.containsKey("pw_7"))
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(ioBoom, clearBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
            assertSame(clearBoom, primary!!.suppressed[0])
            assertEquals(1, primary.suppressed.size)
        }
    }

    @Test
    fun `new source both compensations fail keeps main identity and both reads fail closed`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        val rowBoom = IllegalStateException("row delete boom")
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:boom"); throw rowBoom }
        coEvery { dao.getAll() } answers { listOf(entity(7L)) }
        val ioBoom = RuntimeException("prefs io boom")
        val clearBoom = IllegalStateException("clear boom")
        fake.commitScript.addLast(ioBoom)    // ① 主写 throws
        fake.commitScript.addLast(clearBoom) // ② 清键 throws
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7：先路径验收（回滚次数 + 遗留行双读取 fail-closed），再异常身份
        assertEquals("行回滚恰一次不重试", 1, fake.events.count { it == "deleteById:boom" })
        assertTrue(
            runCatching { repository.getById(7L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )
        assertTrue(
            runCatching { repository.getAllWithCredentials() }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(ioBoom, clearBoom, rowBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
            assertEquals("suppressed 顺序 = [清键失败, 行回滚失败]（在 primary 上）", listOf<Throwable>(clearBoom, rowBoom), primary!!.suppressed.toList())
        }
    }

    @Test
    fun `same throwable for main and clear-key never self-suppresses and later compensation runs`() = runTest {
        coEvery { dao.upsert(any()) } coAnswers { fake.events.add("upsert"); 7L }
        coEvery { dao.deleteById(any()) } coAnswers { fake.events.add("deleteById:${firstArg<Long>()}") }
        val ioBoom = RuntimeException("prefs io boom")
        fake.commitScript.addLast(ioBoom) // ① 主写 throws
        fake.commitScript.addLast(ioBoom) // ② 清键抛**同一实例**：不得自抑制
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource().copy(id = 0L)) }.exceptionOrNull()

        // C7：先路径验收（后续补偿仍执行），再异常身份（同实例自抑制检查）
        assertEquals("后续补偿仍执行：行回滚恰一次", 1, fake.events.count { it == "deleteById:7" })
        assertTrue(!fake.disk.containsKey("pw_7"))
        assertWithObservedFailure(thrown, key = "pw_7", injected = listOf(ioBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(ioBoom, primary)
            assertEquals("同对象不得进入 suppressed（自抑制保护，在 primary 上）", 0, primary!!.suppressed.size)
        }
    }

    @Test
    fun `existing restore throw keeps main identity and marks uncertain with real final state`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val prefsBoom = IllegalStateException("prefs boom")
        val restoreBoom = IllegalStateException("restore boom")
        fake.commitScript.addLast(prefsBoom)   // ① 主写 throws
        fake.commitScript.addLast(restoreBoom) // ② 恢复写：memory 已改回 old-pw 后抛出
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // C7：先路径验收（最终 prefs 保留旧值且读取为 uncertain），再异常身份
        assertEquals(
            listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:throw", "put:pw_5=old-pw", "commit:throw"),
            credentialEvents()
        )
        assertEquals("old-pw", fake.memory["pw_5"])
        assertEquals("old-pw", fake.disk["pw_5"])
        assertTrue(
            runCatching { repository.getById(5L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )
        assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(prefsBoom, restoreBoom)) {
            val primary = thrown?.let { unwrapCoroutineRecovery(it) }
            assertSame(prefsBoom, primary)
            assertEquals(listOf<Throwable>(restoreBoom), primary!!.suppressed.toList())
        }
    }

    @Test
    fun `cancellation during save compensation propagates and blocks credential reads`() = runTest {
        val cancellation = CancellationException()
        fake.commitScript.addLast(false)
        fake.commitScript.addLast(cancellation)
        val repository = newRepository()

        val error = runCatching { repository.save(existingSource()) }.exceptionOrNull()
        val readError = runCatching { repository.getById(5L) }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertSame(cancellation, unwrapCoroutineRecovery(error!!))
        assertTrue(readError is SyncSourceCredentialUncertainException)
    }

    @Test
    fun `delete database cancellation propagates before credential cleanup`() = runTest {
        val cancellation = CancellationException()
        coEvery { dao.deleteById(9L) } throws cancellation
        fake.memory["pw_9"] = "old-pw"
        fake.disk["pw_9"] = "old-pw"

        val error = runCatching { newRepository().delete(9L) }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertSame(cancellation, unwrapCoroutineRecovery(error!!))
        assertTrue(fake.events.isEmpty())
        assertEquals(1, fake.disk.size)
    }

    @Test
    fun `log failure during markUncertain does not mask main nor skip marking`() = runTest {
        io.mockk.mockkStatic(android.util.Log::class)
        try {
            val logBoom = RuntimeException("log boom")
            io.mockk.every { android.util.Log.w(any<String>(), any<String>()) } throws logBoom
            fake.memory["pw_5"] = "old-pw"
            fake.disk["pw_5"] = "old-pw"
            val prefsBoom = IllegalStateException("prefs boom")
            fake.commitScript.addLast(prefsBoom) // ① 主写 throws
            fake.commitScript.addLast(false) // ② 恢复写 false → markUncertain（Log.w 抛出）
            val repository = newRepository()

            val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

            // C7：先验证标记路径 + Log.w 精确命中，再异常身份（诊断包覆）
            assertTrue(
                "标记先于日志完成：fail-closed 仍生效",
                runCatching { repository.getById(5L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
            )
            io.mockk.verify(exactly = 1) { android.util.Log.w(any<String>(), any<String>()) }
            assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(prefsBoom)) {
                val primary = thrown?.let { unwrapCoroutineRecovery(it) }
                assertSame("日志故障不得遮盖主异常", prefsBoom, primary)
                assertEquals("日志故障不产生额外 suppressed（在 primary 上）", 1, primary!!.suppressed.size)
            }
        } finally {
            io.mockk.unmockkStatic(android.util.Log::class)
        }
    }

    // =========================================================================
    // 10) C8：协程恢复层识别回归（先于生产修改编写；静态未运行）
    //     恢复帧三元组来自 rev-2 C7 取证：_COROUTINE._BOUNDARY / _ / CoroutineDebugging.kt（不绑行号）。
    //     helper 契约：仅剥「同运行时类型 + 精确恢复帧 + suppressed 为空」的框架层；
    //     不比较 message、不无条件 rootCause、不吞业务 wrapper。
    // =========================================================================

    /** 构造与 cause 同运行时类型、带精确恢复帧、无 suppressed 的合成恢复层。 */
    private fun recoveryLayer(cause: Throwable): Throwable {
        val layer = cause.javaClass.getDeclaredConstructor(String::class.java).newInstance("recovery-copy")
        layer.initCause(cause)
        layer.stackTrace = arrayOf(
            StackTraceElement("_COROUTINE._BOUNDARY", "_", "CoroutineDebugging.kt", -1),
            *cause.stackTrace
        )
        return layer
    }

    @Test
    fun `unwrap strips same-type recovery layer and returns original object`() {
        val original = RuntimeException("original")
        val layer = recoveryLayer(original)

        assertSame(original, unwrapCoroutineRecovery(layer))
    }

    @Test
    fun `ordinary same-type business wrapper is preserved`() {
        val original = IllegalStateException("original")
        val wrapper = IllegalStateException("business-wrapper", original)

        assertSame(wrapper, unwrapCoroutineRecovery(wrapper))
        assertSame(original, wrapper.cause)
    }

    @Test
    fun `recovery layer over business wrapper stops at the wrapper`() {
        val original = RuntimeException("original")
        val business = RuntimeException("business-wrapper", original) // 无恢复帧
        val layer = recoveryLayer(business)

        assertSame(business, unwrapCoroutineRecovery(layer))
    }

    @Test
    fun `different runtime type cause is preserved at current layer`() {
        val layer = RuntimeException("wrapper")
        layer.initCause(java.io.IOException("io"))
        layer.stackTrace = arrayOf(StackTraceElement("_COROUTINE._BOUNDARY", "_", "CoroutineDebugging.kt", -1))

        assertSame(layer, unwrapCoroutineRecovery(layer))
    }

    @Test
    fun `same-type layer without cause returns itself`() {
        val t = RuntimeException("no-cause")

        assertSame(t, unwrapCoroutineRecovery(t))
    }

    @Test
    fun `two-node cause cycle returns the original input`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b")
        a.initCause(b)
        b.initCause(a)
        val frame = arrayOf(StackTraceElement("_COROUTINE._BOUNDARY", "_", "CoroutineDebugging.kt", -1))
        a.stackTrace = frame
        b.stackTrace = frame

        assertSame(a, unwrapCoroutineRecovery(a))
    }

    @Test
    fun `layer with existing suppressed is not stripped`() {
        val original = RuntimeException("original")
        val innerDiag = RuntimeException("inner-diag")
        val layer = recoveryLayer(original)
        layer.addSuppressed(innerDiag)

        assertSame(layer, unwrapCoroutineRecovery(layer))
        assertEquals(1, layer.suppressed.size)
        assertSame(innerDiag, layer.suppressed[0])
    }

    @Test
    fun `prefs cancellation with restore failure keeps CE type original object marker and uncertain`() = runTest {
        fake.memory["pw_5"] = "old-pw"
        fake.disk["pw_5"] = "old-pw"
        val prefsCe = CancellationException("prefs internal ce")
        fake.commitScript.addLast(prefsCe) // ① 主写 throws
        fake.commitScript.addLast(false) // ② 恢复写 false → marker + uncertain
        val repository = newRepository()

        val thrown = runCatching { repository.save(existingSource()) }.exceptionOrNull()

        // 先路径验收（事件/双态/拒读），再异常身份
        assertEquals(
            listOf("get:pw_5", "upsert", "put:pw_5=new-pw", "commit:throw", "put:pw_5=old-pw", "commit:false"),
            credentialEvents()
        )
        assertEquals("old-pw", fake.memory["pw_5"])
        assertEquals("old-pw", fake.disk["pw_5"])
        assertTrue(
            runCatching { repository.getById(5L) }.exceptionOrNull() is SyncSourceCredentialUncertainException
        )
        assertWithObservedFailure(thrown, key = "pw_5", injected = listOf(prefsCe)) {
            assertTrue("外层仍以 CE 传播", thrown is CancellationException)
            val primary = unwrapCoroutineRecovery(thrown!!)
            assertSame("规范化后是注入的原 CE 对象", prefsCe, primary)
            assertEquals("恢复失败 marker 挂在原主异常上", 1, primary.suppressed.size)
        }
    }

    @Test
    fun `delete prefs throw leaves no live row and next read reconciles disk state`() = runTest {
        val realDao = db.syncSourceDao()
        val id = realDao.upsert(entity(0L))
        val key = "pw_$id"
        fake.memory[key] = "old-pw"
        fake.disk[key] = "old-pw"
        fake.commitScript.addLast(IllegalStateException())
        val repository = newRepository(realDao)

        repository.delete(id)
        fake.memory.putAll(fake.disk)

        assertEquals(null, repository.getById(id))
        assertEquals(0, fake.disk.size)
        assertEquals(2, fake.events.count { it == "remove:$key" })
    }

    // =========================================================================
    // D7 补充：流订阅对账每进程至多一次；placeholder 行的载荷判定 fail-closed。
    // =========================================================================

    @Test
    fun `getAllFlow reconciles orphan credentials once even when subscribed twice`() = runTest {
        val realDao = db.syncSourceDao()
        val revision = java.util.UUID.randomUUID().toString()
        val id = realDao.upsert(entity(0L).copy(encryptedPassword = revision))
        fake.memory["pw_$id"] = "$revision\nsecret"
        fake.disk["pw_$id"] = fake.memory.getValue("pw_$id")
        fake.memory["pw_999"] = "orphan"
        fake.disk["pw_999"] = "orphan"
        var allReads = 0
        every { encryptedPrefs.all } answers { allReads++; fake.memory.toMap() }
        val repository = newRepository(realDao)

        assertEquals(1, repository.getAllFlow().first().size)
        assertEquals(1, repository.getAllFlow().first().size)

        assertEquals(1, allReads)
        assertEquals(1, fake.events.count { it == "remove:pw_999" })
        assertEquals(null, fake.disk["pw_999"])
        assertEquals("secret", repository.getById(id)?.password)
    }

    @Test
    fun `placeholder row with a revision bound payload fails closed as missing`() = runTest {
        val realDao = db.syncSourceDao()
        val id = realDao.upsert(entity(0L)) // encryptedPassword == "ENCRYPTED" (legacy marker)
        val payload = "${java.util.UUID.randomUUID()}\nsecret"
        fake.memory["pw_$id"] = payload
        fake.disk["pw_$id"] = payload
        val repository = newRepository(realDao)

        val error = try {
            repository.getById(id)
            null
        } catch (e: SyncSourceCredentialUncertainException) {
            e
        }

        assertNotNull(error)
        assertEquals(SyncSourceCredentialUncertainException.State.MISSING, error!!.state)
    }

    @Test
    fun `placeholder row rejects a legacy multi-line password`() = runTest {
        val realDao = db.syncSourceDao()
        val id = realDao.upsert(entity(0L))
        val legacy = "line-one\nline-two"
        fake.memory["pw_$id"] = legacy
        fake.disk["pw_$id"] = legacy
        val repository = newRepository(realDao)

        val error = runCatching { repository.getById(id) }.exceptionOrNull()
        assertEquals(
            SyncSourceCredentialUncertainException.State.MISSING,
            (error as SyncSourceCredentialUncertainException).state,
        )
    }

    @Test
    fun `placeholder row with empty password revision payload fails closed as missing`() = runTest {
        val realDao = db.syncSourceDao()
        val id = realDao.upsert(entity(0L))
        val payload = "${java.util.UUID.randomUUID()}\n"
        fake.memory["pw_$id"] = payload
        fake.disk["pw_$id"] = payload
        val repository = newRepository(realDao)

        val error = try {
            repository.getById(id)
            null
        } catch (e: SyncSourceCredentialUncertainException) {
            e
        }

        assertNotNull(error)
        assertEquals(SyncSourceCredentialUncertainException.State.MISSING, error!!.state)
    }

    @Test
    fun `cancelled first getAllFlow subscription rearms orphan reconciliation`() = runTest {
        var reads = 0
        coEvery { dao.getAll() } coAnswers {
            reads++
            if (reads == 1) throw CancellationException("cancelled")
            emptyList()
        }
        every { dao.getAllFlow() } returns flowOf(emptyList())
        fake.memory["pw_999"] = "orphan"
        fake.disk["pw_999"] = "orphan"
        val repository = newRepository()

        val firstError = runCatching { repository.getAllFlow().first() }.exceptionOrNull()
        assertTrue(firstError is CancellationException)
        assertEquals("orphan", fake.disk["pw_999"])

        assertTrue(repository.getAllFlow().first().isEmpty())
        assertEquals(2, reads)
        assertEquals(null, fake.disk["pw_999"])
        assertEquals(1, fake.events.count { it == "remove:pw_999" })
    }

    private var enteredDel: CompletableDeferred<Unit>? = null
    private var releaseDel: CompletableDeferred<Unit>? = null

    /** 计数假实现：只记录 write 的进入次数，不持有真实锁。 */
    private class CountingGate : SyncConfigurationGate {
        override val mutex = Mutex()
        override val revision = 0L
        var writes = 0

        override suspend fun <T> write(block: suspend () -> T): T {
            writes++
            return block()
        }
    }
}
