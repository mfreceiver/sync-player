package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

private class ManualDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun hasPending(): Boolean = queue.isNotEmpty()

    fun runNext(): Boolean {
        val task = queue.removeFirstOrNull() ?: return false
        task.run()
        return true
    }

    fun drainAll(): Int {
        var ran = 0
        while (runNext()) ran++
        return ran
    }
}

/**
 * Regression tests for S16: SFTP host-key callback gating across cancellation,
 * endpoint trust-generation invalidation, failed handshakes, and published-session re-keying.
 */
class SftpCancelledHandshakeTrustTest {

    private data class ClientFixture(
        val client: SftpFileClient,
        val sshClient: SSHClient,
        val verifier: CapturingSlot<HostKeyVerifier>,
    )

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<SSHClient>(relaxed = true)
    private val client = SftpFileClient(context, sshClientFactory = { sshClient })
    private val infoLogTags = CopyOnWriteArrayList<String>()
    private val errorLogTags = CopyOnWriteArrayList<String>()

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p"
    )

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("sftp-cancelled-trust-test-").toFile()
        every { context.filesDir } returns tempDir
        mockkStatic(Log::class)
        infoLogTags.clear()
        errorLogTags.clear()
        every { Log.i(any<String>(), any<String>()) } answers {
            infoLogTags.add(firstArg<String>())
            0
        }
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } answers {
            errorLogTags.add(firstArg<String>())
            0
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        tempDir.deleteRecursively()
    }

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun generateRsaPublicKey(): PublicKey =
        KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().public

    private fun stubGatedConnect(
        key: PublicKey,
        enteredConnect: CountDownLatch,
        releaseConnect: CountDownLatch,
        verifyResult: AtomicReference<Boolean?>
    ) {
        val verifier = slot<HostKeyVerifier>()
        every { sshClient.addHostKeyVerifier(capture(verifier)) } answers { }
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            enteredConnect.countDown()
            assertTrue(
                "Timed out waiting for test to release gated connect",
                releaseConnect.await(5, TimeUnit.SECONDS)
            )
            verifyResult.set(verifier.captured.verify(source.host, source.port, key))
            throw IOException("handshake aborted")
        }
    }

    @Test
    fun `cancelled connect does not trust host key or write trust store`() = runBlocking {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        val enteredConnect = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val verifyResult = AtomicReference<Boolean?>(null)
        stubGatedConnect(key, enteredConnect, releaseConnect, verifyResult)

        val thrown = AtomicReference<Throwable?>(null)
        val job = launch(Dispatchers.Default) {
            try {
                client.connect(source, "/remote")
            } catch (t: Throwable) {
                thrown.set(t)
                throw t
            }
        }

        assertTrue(enteredConnect.await(5, TimeUnit.SECONDS))
        job.cancel()
        releaseConnect.countDown()
        job.join()

        assertEquals(false, verifyResult.get())
        assertFalse(File(tempDir, "known_hosts.properties").exists())
        assertTrue(thrown.get() is CancellationException)
        verify(exactly = 1) { sshClient.disconnect() }
    }

    @Test
    fun `active connect trusts host key on first use`() = runBlocking {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        val enteredConnect = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val verifyResult = AtomicReference<Boolean?>(null)
        stubGatedConnect(key, enteredConnect, releaseConnect, verifyResult)

        val thrown = AtomicReference<Throwable?>(null)
        val job = launch(Dispatchers.Default) {
            try {
                client.connect(source, "/remote")
            } catch (t: Throwable) {
                thrown.set(t)
            }
        }

        assertTrue(enteredConnect.await(5, TimeUnit.SECONDS))
        releaseConnect.countDown()
        job.join()

        assertEquals(true, verifyResult.get())
        assertTrue(File(tempDir, "known_hosts.properties").exists())
        val error = thrown.get()
        assertTrue(error is SyncException)
        assertEquals(SyncOperation.CONNECT, (error as SyncException).operation)
    }

    @Test
    fun `cancelled connect with already trusted key returns false and keeps trust store unchanged`() = runBlocking {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, key))
        val trustStoreFile = File(tempDir, "known_hosts.properties")
        assertTrue(trustStoreFile.exists())
        val initialContent = trustStoreFile.readText()

        val enteredConnect = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val verifyResult = AtomicReference<Boolean?>(null)
        stubGatedConnect(key, enteredConnect, releaseConnect, verifyResult)

        val thrown = AtomicReference<Throwable?>(null)
        val job = launch(Dispatchers.Default) {
            try {
                client.connect(source, "/remote")
            } catch (t: Throwable) {
                thrown.set(t)
                throw t
            }
        }

        assertTrue(enteredConnect.await(5, TimeUnit.SECONDS))
        job.cancel()
        releaseConnect.countDown()
        job.join()

        assertEquals(false, verifyResult.get())
        assertTrue(trustStoreFile.exists())
        assertEquals(initialContent, trustStoreFile.readText())
        assertTrue(thrown.get() is CancellationException)
        verify(exactly = 1) { sshClient.disconnect() }
    }

    private fun newFixture(): ClientFixture {
        val mockSsh = mockk<SSHClient>(relaxed = true)
        val verifierSlot = slot<HostKeyVerifier>()
        every { mockSsh.addHostKeyVerifier(capture(verifierSlot)) } answers { }
        val fixtureClient = SftpFileClient(context, sshClientFactory = { mockSsh })
        return ClientFixture(fixtureClient, mockSsh, verifierSlot)
    }

    private fun trustStoreLock(): Any {
        val field = SyncPlayerHostKeyVerifier::class.java.getDeclaredField("lock")
        field.isAccessible = true
        return checkNotNull(field.get(null))
    }

    private fun awaitThreadState(thread: Thread, expected: Thread.State): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && thread.state != expected) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
        return thread.state == expected
    }

    private fun suspendHandshakeUntilReleased(
        ssh: SSHClient,
        entered: CountDownLatch,
        release: CountDownLatch,
        onVerify: () -> Unit,
    ) {
        every { ssh.connect(any<String>(), any<Int>()) } answers {
            entered.countDown()
            assertTrue("release gate timed out", release.await(5, TimeUnit.SECONDS))
            onVerify()
        }
    }

    private fun verifyStaleAttemptBlockedAfterClear(
        clearAction: () -> HostFingerprintForgetResult,
        expectedResult: HostFingerprintForgetResult,
    ) = runBlocking {
        stubNetworkOk()
        val keyNew = generateRsaPublicKey()
        val fixtureA = newFixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val verifyAResult = AtomicReference<Boolean>()

        suspendHandshakeUntilReleased(fixtureA.sshClient, entered, release) {
            val accepted = fixtureA.verifier.captured.verify(source.host, source.port, keyNew)
            verifyAResult.set(accepted)
            finished.countDown()
            if (!accepted) throw TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE)
        }

        val jobA = async(Dispatchers.Default) { runCatching { fixtureA.client.connect(source, "/remote") } }
        assertTrue("attempt A did not enter connect", entered.await(5, TimeUnit.SECONDS))

        assertEquals(expectedResult, clearAction())
        val changesAfterClear = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        infoLogTags.clear()
        errorLogTags.clear()

        release.countDown()
        assertTrue("attempt A verify did not finish", finished.await(5, TimeUnit.SECONDS))
        val errorA = jobA.await().exceptionOrNull()

        assertEquals(false, verifyAResult.get())
        assertTrue("expected UNKNOWN SyncException, got $errorA", errorA is SyncException)
        assertEquals(SyncErrorCode.UNKNOWN, (errorA as SyncException).code)
        assertEquals(SyncOperation.CONNECT, errorA.operation)
        assertNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesAfterClear, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        assertEquals(0, infoLogTags.size)
        assertEquals(0, errorLogTags.size)

        val fixtureB = newFixture()
        val verifyBResult = AtomicReference<Boolean>()
        every { fixtureB.sshClient.connect(any<String>(), any<Int>()) } answers {
            verifyBResult.set(fixtureB.verifier.captured.verify(source.host, source.port, keyNew))
        }
        fixtureB.client.connect(source, "/remote")

        assertEquals(true, verifyBResult.get())
        val persisted = SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port)
        assertNotNull(persisted)
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyNew))
        assertEquals(changesAfterClear + 1, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        assertEquals(1, infoLogTags.size)
    }

    @Test
    fun `published session re-verifies same key and rejects different key without mutating trust store`() =
        runBlocking {
            stubNetworkOk()
            val keyA = generateRsaPublicKey()
            val keyB = generateRsaPublicKey()
            val fixture = newFixture()
            val initialAccepted = AtomicReference<Boolean>()
            every { fixture.sshClient.connect(any<String>(), any<Int>()) } answers {
                initialAccepted.set(fixture.verifier.captured.verify(source.host, source.port, keyA))
            }

            fixture.client.connect(source, "/remote")

            assertEquals(true, initialAccepted.get())
            val persisted = SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port)
            assertNotNull(persisted)
            val changesAfterConnect = SyncPlayerHostKeyVerifier.trustStoreChanges.value

            assertTrue(fixture.verifier.captured.verify(source.host, source.port, keyA))
            assertFalse(fixture.verifier.captured.verify(source.host, source.port, keyB))
            assertEquals(persisted, SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
            assertEquals(changesAfterConnect, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        }

    @Test
    fun `cancellation before acquiring trust store lock rejects callback without writing or logging`() = runBlocking {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        val changesBefore = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        val fixture = newFixture()
        val enteredConnect = CountDownLatch(1)
        val proceedToVerify = CountDownLatch(1)
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val aboutToVerify = CountDownLatch(1)
        val verifyFinished = CountDownLatch(1)
        val callbackThread = AtomicReference<Thread>()
        val verifyResult = AtomicReference<Boolean>()

        every { fixture.sshClient.connect(any<String>(), any<Int>()) } answers {
            enteredConnect.countDown()
            assertTrue("proceed gate timed out", proceedToVerify.await(5, TimeUnit.SECONDS))
            callbackThread.set(Thread.currentThread())
            aboutToVerify.countDown()
            val accepted = fixture.verifier.captured.verify(source.host, source.port, key)
            verifyResult.set(accepted)
            verifyFinished.countDown()
            if (!accepted) throw TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE)
        }

        val job = async(Dispatchers.Default) { fixture.client.connect(source, "/remote") }
        assertTrue("connect did not enter sshj.connect", enteredConnect.await(5, TimeUnit.SECONDS))

        val lockHolder = Thread {
            synchronized(trustStoreLock()) {
                lockAcquired.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }.apply { start() }

        try {
            assertTrue("lock holder did not acquire lock", lockAcquired.await(5, TimeUnit.SECONDS))
            proceedToVerify.countDown()
            assertTrue("callback did not start", aboutToVerify.await(5, TimeUnit.SECONDS))
            assertTrue(
                "callback thread did not block on trust store lock",
                awaitThreadState(callbackThread.get(), Thread.State.BLOCKED),
            )

            job.cancel()
            releaseLock.countDown()
            lockHolder.join(5_000)

            assertTrue("host key callback did not complete", verifyFinished.await(5, TimeUnit.SECONDS))
            runCatching { job.await() }

            assertEquals(false, verifyResult.get())
            assertNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
            assertEquals(0, infoLogTags.size)
            assertEquals(changesBefore, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        } finally {
            proceedToVerify.countDown()
            releaseLock.countDown()
            lockHolder.join(5_000)
        }
    }

    @Test
    fun `stale attempt opened before CLEARED forgetIfMatches cannot first-trust while new attempt succeeds`() {
        val keyOld = generateRsaPublicKey()
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyOld))
        val confirmed = checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))

        verifyStaleAttemptBlockedAfterClear(
            clearAction = { SyncPlayerHostKeyVerifier(context).forgetIfMatches(confirmed) },
            expectedResult = HostFingerprintForgetResult.CLEARED,
        )
    }

    @Test
    fun `stale attempt opened before ALREADY_REMOVED forgetIfMatches cannot first-trust while new attempt succeeds`() {
        val keyOld = generateRsaPublicKey()
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyOld))
        val confirmed = checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        SyncPlayerHostKeyVerifier(context).forget(source.host, source.port)

        verifyStaleAttemptBlockedAfterClear(
            clearAction = { SyncPlayerHostKeyVerifier(context).forgetIfMatches(confirmed) },
            expectedResult = HostFingerprintForgetResult.ALREADY_REMOVED,
        )
    }

    @Test
    fun `REPLACED forgetIfMatches keeps attempt generation valid`() = runBlocking {
        stubNetworkOk()
        val keyOld = generateRsaPublicKey()
        val keyCurrent = generateRsaPublicKey()
        val keyOther = generateRsaPublicKey()
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyOld))
        val confirmedOld = checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        SyncPlayerHostKeyVerifier(context).forget(source.host, source.port)
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyCurrent))
        val persistedCurrent =
            checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))

        val fixture = newFixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sameKeyResult = AtomicReference<Boolean>()
        val otherKeyResult = AtomicReference<Boolean>()
        suspendHandshakeUntilReleased(fixture.sshClient, entered, release) {
            sameKeyResult.set(fixture.verifier.captured.verify(source.host, source.port, keyCurrent))
            otherKeyResult.set(fixture.verifier.captured.verify(source.host, source.port, keyOther))
        }

        val job = async(Dispatchers.Default) { fixture.client.connect(source, "/remote") }
        assertTrue("attempt did not enter connect", entered.await(5, TimeUnit.SECONDS))

        assertEquals(
            HostFingerprintForgetResult.REPLACED,
            SyncPlayerHostKeyVerifier(context).forgetIfMatches(confirmedOld),
        )
        val changesAfterReplaced = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        release.countDown()
        job.await()

        assertEquals(true, sameKeyResult.get())
        assertEquals(false, otherKeyResult.get())
        assertEquals(persistedCurrent, SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesAfterReplaced, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
    }

    @Test
    fun `failed forget keeps attempt generation valid`() = runBlocking {
        stubNetworkOk()
        val keyCurrent = generateRsaPublicKey()
        val keyOther = generateRsaPublicKey()
        assertTrue(SyncPlayerHostKeyVerifier(context).verify(source.host, source.port, keyCurrent))
        assertTrue(SyncPlayerHostKeyVerifier(context).verify("other.example.com", 22, generateRsaPublicKey()))
        val persistedCurrent =
            checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))

        val fixture = newFixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sameKeyResult = AtomicReference<Boolean>()
        val otherKeyResult = AtomicReference<Boolean>()
        suspendHandshakeUntilReleased(fixture.sshClient, entered, release) {
            sameKeyResult.set(fixture.verifier.captured.verify(source.host, source.port, keyCurrent))
            otherKeyResult.set(fixture.verifier.captured.verify(source.host, source.port, keyOther))
        }

        val job = async(Dispatchers.Default) { fixture.client.connect(source, "/remote") }
        assertTrue("attempt did not enter connect", entered.await(5, TimeUnit.SECONDS))

        assertTrue(tempDir.setWritable(false))
        try {
            val error = assertThrows(SyncException::class.java) {
                SyncPlayerHostKeyVerifier(context).forget(source.host, source.port)
            }
            assertEquals(SyncErrorCode.STORAGE_ERROR, error.code)
        } finally {
            tempDir.setWritable(true)
        }
        val changesAfterFailedForget = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        release.countDown()
        job.await()

        assertEquals(true, sameKeyResult.get())
        assertEquals(false, otherKeyResult.get())
        assertEquals(persistedCurrent, SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesAfterFailedForget, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
    }

    @Test
    fun `failed unpublished connect rejects late host key callback without writing trust store`() = runBlocking {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        val changesBefore = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        val fixture = newFixture()
        val teardownVerifyResult = AtomicReference<Boolean>()
        every { fixture.sshClient.connect(any<String>(), any<Int>()) } answers { }
        every { fixture.sshClient.authPassword(any<String>(), any<String>()) } throws UserAuthException("auth failed")
        every { fixture.sshClient.disconnect() } answers {
            teardownVerifyResult.set(fixture.verifier.captured.verify(source.host, source.port, key))
        }

        val error = runCatching { fixture.client.connect(source, "/remote") }.exceptionOrNull()

        assertTrue("expected AUTHENTICATION_FAILED SyncException, got $error", error is SyncException)
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (error as SyncException).code)
        assertEquals(false, teardownVerifyResult.get())
        assertFalse(fixture.verifier.captured.verify(source.host, source.port, key))
        assertNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesBefore, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        assertEquals(0, infoLogTags.size)
    }

    @Test
    fun `published session re-verifies same key and rejects different key after endpoint CLEARED`() = runBlocking {
        stubNetworkOk()
        val keyA = generateRsaPublicKey()
        val keyB = generateRsaPublicKey()
        val fixture = newFixture()
        val initialAccepted = AtomicReference<Boolean>()
        every { fixture.sshClient.connect(any<String>(), any<Int>()) } answers {
            initialAccepted.set(fixture.verifier.captured.verify(source.host, source.port, keyA))
        }

        fixture.client.connect(source, "/remote")

        assertEquals(true, initialAccepted.get())
        val trustStoreFile = File(tempDir, "known_hosts.properties")
        val confirmed = checkNotNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(
            HostFingerprintForgetResult.CLEARED,
            SyncPlayerHostKeyVerifier(context).forgetIfMatches(confirmed),
        )
        assertFalse(trustStoreFile.exists())
        val changesAfterClear = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        infoLogTags.clear()
        errorLogTags.clear()

        assertTrue(fixture.verifier.captured.verify(source.host, source.port, keyA))
        assertFalse(trustStoreFile.exists())
        assertNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesAfterClear, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        assertEquals(0, infoLogTags.size)
        assertEquals(0, errorLogTags.size)

        assertFalse(fixture.verifier.captured.verify(source.host, source.port, keyB))
        assertFalse(trustStoreFile.exists())
        assertNull(SyncPlayerHostKeyVerifier(context).readFingerprint(source.host, source.port))
        assertEquals(changesAfterClear, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        assertEquals(0, infoLogTags.size)
        assertEquals(1, errorLogTags.size)
    }

    @Test
    fun `late callback between io completion and caller resume rejects after caller cancel`() {
        stubNetworkOk()
        val key = generateRsaPublicKey()
        val trustStoreFile = File(tempDir, "known_hosts.properties")
        val changesBefore = SyncPlayerHostKeyVerifier.trustStoreChanges.value
        val callerDispatcher = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val mockSsh = mockk<SSHClient>(relaxed = true)
        val verifierSlot = slot<HostKeyVerifier>()
        every { mockSsh.addHostKeyVerifier(capture(verifierSlot)) } answers { }
        val testClient = SftpFileClient(context, sshClientFactory = { mockSsh }, ioDispatcher = ioDispatcher)
        val scope = CoroutineScope(Job() + callerDispatcher)
        val thrown = AtomicReference<Throwable?>(null)
        try {
            val job = scope.launch {
                try {
                    testClient.connect(source, "/remote")
                } catch (t: Throwable) {
                    thrown.set(t)
                    throw t
                }
            }
            assertTrue(callerDispatcher.runNext())
            assertTrue(ioDispatcher.runNext())
            assertFalse(ioDispatcher.hasPending())
            assertTrue(callerDispatcher.hasPending())

            job.cancel()
            val accepted = verifierSlot.captured.verify(source.host, source.port, key)

            assertFalse(accepted)
            assertFalse(trustStoreFile.exists())
            assertEquals(changesBefore, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
            assertEquals(0, infoLogTags.size)
            assertEquals(0, errorLogTags.size)

            var rounds = 0
            while ((callerDispatcher.hasPending() || ioDispatcher.hasPending()) && rounds < 20) {
                callerDispatcher.drainAll()
                ioDispatcher.drainAll()
                rounds++
            }
            assertTrue(job.isCompleted)
            assertTrue("expected CancellationException, got ${thrown.get()}", thrown.get() is CancellationException)
            verify(exactly = 1) { mockSsh.disconnect() }
            assertFalse(trustStoreFile.exists())
            assertEquals(changesBefore, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retry after UNKNOWN stale rejection keeps stale attempt disqualified while new attempt first-trusts`() =
        runBlocking {
            stubNetworkOk()
            val keyOld = generateRsaPublicKey()
            val keyNew = generateRsaPublicKey()
            val store = SyncPlayerHostKeyVerifier(context)
            assertTrue(store.verify(source.host, source.port, keyOld))
            val confirmed = checkNotNull(store.readFingerprint(source.host, source.port))

            val ssh1 = mockk<SSHClient>(relaxed = true)
            val ssh2 = mockk<SSHClient>(relaxed = true)
            val verifier1 = slot<HostKeyVerifier>()
            val verifier2 = slot<HostKeyVerifier>()
            every { ssh1.addHostKeyVerifier(capture(verifier1)) } answers { }
            every { ssh2.addHostKeyVerifier(capture(verifier2)) } answers { }
            val clients = ArrayDeque(listOf(ssh1, ssh2))
            val retryClient = SftpFileClient(context, sshClientFactory = { clients.removeFirst() })

            val entered1 = CountDownLatch(1)
            val release1 = CountDownLatch(1)
            val verify1Result = AtomicReference<Boolean>()
            suspendHandshakeUntilReleased(ssh1, entered1, release1) {
                val accepted = verifier1.captured.verify(source.host, source.port, keyNew)
                verify1Result.set(accepted)
                if (!accepted) throw TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE)
            }

            val attempt1 = async(Dispatchers.Default) { runCatching { retryClient.connect(source, "/remote") } }
            assertTrue("attempt 1 did not enter connect", entered1.await(5, TimeUnit.SECONDS))
            assertEquals(HostFingerprintForgetResult.CLEARED, store.forgetIfMatches(confirmed))
            val changesAfterClear = SyncPlayerHostKeyVerifier.trustStoreChanges.value
            infoLogTags.clear()
            errorLogTags.clear()

            release1.countDown()
            val error1 = attempt1.await().exceptionOrNull()

            assertEquals(false, verify1Result.get())
            assertTrue("expected UNKNOWN SyncException, got $error1", error1 is SyncException)
            assertEquals(SyncErrorCode.UNKNOWN, (error1 as SyncException).code)
            assertEquals(SyncOperation.CONNECT, error1.operation)
            verify(exactly = 1) { ssh1.disconnect() }
            assertNull(store.readFingerprint(source.host, source.port))
            assertEquals(changesAfterClear, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
            assertEquals(0, infoLogTags.size)
            assertEquals(0, errorLogTags.size)
            assertFalse(verifier1.captured.verify(source.host, source.port, keyNew))
            assertNull(store.readFingerprint(source.host, source.port))

            val verify2Result = AtomicReference<Boolean>()
            every { ssh2.connect(any<String>(), any<Int>()) } answers {
                verify2Result.set(verifier2.captured.verify(source.host, source.port, keyNew))
            }
            retryClient.disconnect()
            retryClient.connect(source, "/remote")

            assertEquals(true, verify2Result.get())
            assertNotNull(store.readFingerprint(source.host, source.port))
            assertTrue(store.verify(source.host, source.port, keyNew))
            assertEquals(changesAfterClear + 1, SyncPlayerHostKeyVerifier.trustStoreChanges.value)
            assertEquals(1, infoLogTags.size)
            assertFalse(verifier1.captured.verify(source.host, source.port, keyNew))
        }
}
