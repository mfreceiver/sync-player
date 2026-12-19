package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import io.mockk.every
import io.mockk.mockk
import net.schmizz.sshj.common.Buffer
import java.security.MessageDigest
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Properties
import kotlin.io.path.createTempDirectory

/**
 * TOFU behavior tests for [SyncPlayerHostKeyVerifier].
 *
 * Verifies the three trust paths:
 * 1. First connection: fingerprint accepted and persisted to known_hosts.properties.
 * 2. Known host: matching fingerprint passes.
 * 3. Fingerprint mismatch: rejected (fail-closed).
 */
class SyncPlayerHostKeyVerifierTest {

    private val context = mockk<Context>(relaxed = true)
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = createTempDirectory(prefix = "hostkey-test-").toFile()
        every { context.filesDir } returns filesDir
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    private fun rsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun knownHostsProps(): Properties =
        Properties().apply { File(filesDir, "known_hosts.properties").inputStream().use { load(it) } }

    @Test
    fun `malformed known hosts rejects both a previously parsed host and first use`() {
        val key = rsaKeyPair().public
        assertTrue(SyncPlayerHostKeyVerifier(context).verify("existing", 22, key))
        val verifier = SyncPlayerHostKeyVerifier(context)
        val file = File(filesDir, "known_hosts.properties")
        file.appendText("broken=\\uZZZZ\n")
        val original = file.readBytes()

        for (host in listOf("existing", "new")) {
            val error = assertThrows(SyncException::class.java) {
                verifier.verify(host, 22, key)
            }
            assertEquals(SyncErrorCode.ACCESS_DENIED, error.code)
        }
        val preflight = assertThrows(SyncException::class.java) { SyncPlayerHostKeyVerifier(context) }
        assertEquals(SyncErrorCode.ACCESS_DENIED, preflight.code)
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test
    fun `unreadable trust store rejects connection without creating temp files`() {
        val blocker = File(filesDir, "known_hosts.properties").apply { mkdir() }
        val error = assertThrows(SyncException::class.java) {
            SyncPlayerHostKeyVerifier(context)
        }
        assertEquals(SyncErrorCode.ACCESS_DENIED, error.code)
        assertEquals(1, filesDir.listFiles()!!.size)
        assertTrue(blocker.isDirectory)
    }

    @Test
    fun `failed first save leaves no in-memory trust and retry persists`() {
        val missingDir = File(filesDir, "missing")
        every { context.filesDir } returns missingDir
        val verifier = SyncPlayerHostKeyVerifier(context)
        val key = rsaKeyPair().public

        // Unwritable trust store fails closed as a structured error (never a silent TOFU).
        val error = assertThrows(SyncException::class.java) { verifier.verify("example.com", 22, key) }
        assertEquals(SyncErrorCode.STORAGE_ERROR, error.code)
        assertTrue(missingDir.mkdir())
        assertTrue(verifier.verify("example.com", 22, key))
        assertEquals(1, missingDir.listFiles()!!.size)
        assertTrue(File(missingDir, "known_hosts.properties").isFile)
    }

    @Test
    fun `first connection accepts host and persists fingerprint`() {
        val verifier = SyncPlayerHostKeyVerifier(context)
        val key = rsaKeyPair().public

        assertTrue(verifier.verify("example.com", 22, key))

        val hostsFile = File(filesDir, "known_hosts.properties")
        assertTrue("known_hosts.properties should be written on first use", hostsFile.exists())
        val bytes = Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val expected = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        val persisted = SyncPlayerHostKeyVerifier(context).readFingerprint("example.com", 22)!!
        assertEquals(expected, persisted.sha256Fingerprint)
        assertEquals("ssh-rsa", persisted.keyAlgo)
        assertTrue(persisted.acceptedAtEpochMs > 0L)
        assertEquals(persisted, SyncPlayerHostKeyVerifier(context).readFingerprint("example.com", 22))
    }

    @Test
    fun `known host with matching fingerprint passes`() {
        val key = rsaKeyPair().public
        SyncPlayerHostKeyVerifier(context).verify("example.com", 22, key)

        // Fresh instance reloads the persisted fingerprint from disk — must still pass.
        val fresh = SyncPlayerHostKeyVerifier(context)

        assertTrue(fresh.verify("example.com", 22, key))
    }

    @Test
    fun `fingerprint mismatch is rejected`() {
        SyncPlayerHostKeyVerifier(context).verify("example.com", 22, rsaKeyPair().public)

        val fresh = SyncPlayerHostKeyVerifier(context)

        assertFalse(fresh.verify("example.com", 22, rsaKeyPair().public))
    }

    @Test
    fun `comment only known hosts file fails closed as access denied`() {
        val file = File(filesDir, "known_hosts.properties")
        file.writeText("# SyncPlayer known hosts\n# comment\n")
        val original = file.readBytes()

        val error = assertThrows(SyncException::class.java) {
            SyncPlayerHostKeyVerifier(context)
        }
        assertEquals(SyncErrorCode.ACCESS_DENIED, error.code)
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test
    fun `forgetIfMatches distinguishes cleared replaced and already removed`() {
        val verifier = SyncPlayerHostKeyVerifier(context)
        assertTrue(verifier.verify("example.com", 22, rsaKeyPair().public))
        val first = verifier.readFingerprint("example.com", 22)!!

        val beforeClear = verifier.trustStoreChanges.value
        assertEquals(HostFingerprintForgetResult.CLEARED, verifier.forgetIfMatches(first))
        assertNull(verifier.readFingerprint("example.com", 22))
        assertTrue(verifier.trustStoreChanges.value > beforeClear)

        val beforeAbsent = verifier.trustStoreChanges.value
        assertEquals(HostFingerprintForgetResult.ALREADY_REMOVED, verifier.forgetIfMatches(first))
        assertNull(verifier.readFingerprint("example.com", 22))
        assertTrue(verifier.trustStoreChanges.value > beforeAbsent)

        assertTrue(verifier.verify("example.com", 22, rsaKeyPair().public))
        val replacement = verifier.readFingerprint("example.com", 22)!!
        val beforeReplace = verifier.trustStoreChanges.value
        assertEquals(HostFingerprintForgetResult.REPLACED, verifier.forgetIfMatches(first))
        assertEquals(replacement, verifier.readFingerprint("example.com", 22))
        assertTrue(verifier.trustStoreChanges.value > beforeReplace)
    }

    @Test
    fun `forgetIfMatches fails closed as access denied when trust store is malformed`() {
        val verifier = SyncPlayerHostKeyVerifier(context)
        assertTrue(verifier.verify("example.com", 22, rsaKeyPair().public))
        val first = verifier.readFingerprint("example.com", 22)!!
        File(filesDir, "known_hosts.properties").appendText("broken=\\uZZZZ\n")

        val error = assertThrows(SyncException::class.java) { verifier.forgetIfMatches(first) }
        assertEquals(SyncErrorCode.ACCESS_DENIED, error.code)
    }
}
