package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.data.repository.HostFingerprintStore
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.Locale
import java.util.Properties
import java.util.UUID

/** Serializes TOFU across verifier instances and trusts only successfully persisted entries. */
class SyncPlayerHostKeyVerifier(context: Context) : HostKeyVerifier, HostFingerprintStore {
    private val hostsFile = File(context.filesDir, "known_hosts.properties")

    init {
        // Report an unreadable trust store on the caller thread, before SSHJ starts its handshake.
        synchronized(lock) { loadLocked() }
    }

    internal enum class AttemptRole { UNPUBLISHED, PUBLISHED, INACTIVE }

    internal enum class VerificationOutcome { ACCEPTED, KEY_MISMATCH, INELIGIBLE }

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean = synchronized(lock) {
        openAttempt(hostname, port).verify(hostname, port, key) { AttemptRole.UNPUBLISHED } ==
            VerificationOutcome.ACCEPTED
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()

    internal fun openAttempt(host: String, port: Int): VerificationAttempt = synchronized(lock) {
        val endpoint = label(host, port)
        VerificationAttempt(endpoint, endpointGenerations[endpoint] ?: 0L)
    }

    internal inner class VerificationAttempt internal constructor(
        private val endpointLabel: String,
        private val generation: Long,
    ) {
        private var verifiedEndpoint: String? = null
        private var verifiedFingerprint: String? = null

        fun verify(
            hostname: String,
            port: Int,
            key: PublicKey,
            role: () -> AttemptRole,
        ): VerificationOutcome = synchronized(lock) {
            val currentRole = role()
            val sameGeneration = (endpointGenerations[endpointLabel] ?: 0L) == generation
            val disqualified = currentRole == AttemptRole.INACTIVE ||
                (currentRole == AttemptRole.UNPUBLISHED && !sameGeneration)
            if (disqualified) return@synchronized VerificationOutcome.INELIGIBLE

            val bytes = Buffer.PlainBuffer().putPublicKey(key).compactData
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
            val keyLabel = label(hostname, port)
            // Re-read even for known hosts while generation matches. A partial or stale snapshot never confers trust.
            val props = if (sameGeneration) loadLocked() else null
            val saved = props?.getProperty(keyLabel)
            if (saved == null && props != null && currentRole == AttemptRole.UNPUBLISHED) {
                props.setProperty(keyLabel, "${KeyType.fromKey(key)} $fingerprint ${System.currentTimeMillis()}")
                saveLocked(props)
                changes.value++
                verifiedEndpoint = keyLabel
                verifiedFingerprint = fingerprint
                Log.i(TAG, "TOFU: first-time host key persisted")
                return@synchronized VerificationOutcome.ACCEPTED
            }
            val expectedFingerprint = if (saved != null) {
                parseEntry(hostname, port, saved).sha256Fingerprint
            } else {
                verifiedFingerprint.takeIf { verifiedEndpoint == keyLabel }
            }
            when (expectedFingerprint) {
                null -> VerificationOutcome.INELIGIBLE
                fingerprint -> {
                    if (currentRole == AttemptRole.UNPUBLISHED) {
                        verifiedEndpoint = keyLabel
                        verifiedFingerprint = fingerprint
                    }
                    VerificationOutcome.ACCEPTED
                }
                else -> {
                    Log.e(TAG, "Host key mismatch — rejecting connection")
                    VerificationOutcome.KEY_MISMATCH
                }
            }
        }
    }

    override fun readFingerprint(host: String, port: Int): HostFingerprint? = synchronized(lock) {
        loadLocked().getProperty(label(host, port))?.let { parseEntry(host, port, it) }
    }

    override fun forget(host: String, port: Int) = synchronized(lock) {
        val props = loadLocked()
        val keyLabel = label(host, port)
        if (props.remove(keyLabel) == null) {
            endpointGenerations[keyLabel] = (endpointGenerations[keyLabel] ?: 0L) + 1L
            return@synchronized
        }
        if (props.isEmpty) {
            try {
                Files.delete(hostsFile.toPath())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
            }
        } else {
            saveLocked(props)
        }
        endpointGenerations[keyLabel] = (endpointGenerations[keyLabel] ?: 0L) + 1L
        changes.value++
    }

    override fun forgetIfMatches(confirmed: HostFingerprint): HostFingerprintForgetResult = synchronized(lock) {
        val keyLabel = label(confirmed.host, confirmed.port)
        when (readFingerprint(confirmed.host, confirmed.port)) {
            null -> {
                endpointGenerations[keyLabel] = (endpointGenerations[keyLabel] ?: 0L) + 1L
                changes.value++ // Refresh observers even when the removal came from outside this instance.
                HostFingerprintForgetResult.ALREADY_REMOVED
            }
            confirmed -> {
                forget(confirmed.host, confirmed.port)
                HostFingerprintForgetResult.CLEARED
            }
            else -> {
                changes.value++ // Refresh observers even when the change came from outside this instance.
                HostFingerprintForgetResult.REPLACED
            }
        }
    }

    /** Process-wide change signal (see [trustStoreChanges] of the companion). */
    override val trustStoreChanges: StateFlow<Long>
        get() = Companion.trustStoreChanges

    private fun loadLocked(): Properties {
        val path = hostsFile.toPath()
        try {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.size() == 0L) throw IOException("Empty trust store")
            val props = Properties()
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input -> props.load(input) }
            // Properties.store always writes a comment header first: a file with no entries is a
            // truncated store, not an empty one (an empty one is never written).
            if (props.isEmpty) throw IOException("Empty trust store")
            // Properties.load accepts nearly any text and reads an empty file as "no hosts".
            // A truncated or scrambled store would then look like a first connection and the
            // next verify() would overwrite what is left of the old trust anchors. Only a file
            // whose every entry is well-formed may confer trust or be extended.
            for (key in props.stringPropertyNames()) {
                val port = HOST_KEY.matchEntire(key)?.groupValues?.get(1)?.toIntOrNull()
                if (port == null || port !in 1..65535) {
                    throw IOException("Malformed trust store entry")
                }
                parseEntry(key.substringBeforeLast(':'), port, props.getProperty(key))
            }
            return props
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchFileException) {
            return Properties()
        } catch (_: Exception) {
            Log.e(TAG, "Cannot read known_hosts — rejecting connection")
            throw SyncException(SyncErrorCode.ACCESS_DENIED, SyncOperation.CONNECT)
        }
    }

    private fun saveLocked(props: Properties) {
        val tmpFile = File(hostsFile.parentFile, "${hostsFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmpFile).use { out ->
                props.store(out, "SyncPlayer SFTP Known Hosts")
                // The rename below is atomic in the directory but not against power loss:
                // flush the bytes first so the replaced file can never come back truncated.
                out.flush()
                out.fd.sync()
            }
            if (!tmpFile.renameTo(hostsFile)) {
                throw IOException("Failed to atomically replace known_hosts")
            }
        } catch (e: CancellationException) {
            tmpFile.delete()
            throw e
        } catch (_: Exception) {
            tmpFile.delete()
            Log.e(TAG, "Cannot persist known_hosts — rejecting connection")
            // Not retryable: SSHJ reports verifier failures through the reader thread, which
            // wraps them in a TransportException. A typed code here lets the client tell a
            // full disk apart from a transport hiccup instead of retrying the handshake.
            throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        }
    }

    companion object {
        private const val TAG = "HostKeyVerifier"
        private val lock = Any()
        private val endpointGenerations = mutableMapOf<String, Long>()
        /** `<host>:<port>` as written by [verify]. The host part may itself contain colons (IPv6). */
        private val HOST_KEY = Regex("^.+:([0-9]{1,5})$")
        private val FINGERPRINT = Regex("^SHA256:[A-Za-z0-9+/]{43}$")
        private val changes = MutableStateFlow(0L)
        internal val trustStoreChanges = changes.asStateFlow()

        private fun label(hostname: String, port: Int) = "${hostname.lowercase(Locale.ROOT)}:$port"

        private fun parseEntry(host: String, port: Int, value: String): HostFingerprint {
            val fields = value.split(' ')
            val acceptedAt = fields.getOrNull(2)?.toLongOrNull()
            if (fields.size != 3 || acceptedAt == null || acceptedAt <= 0 ||
                KeyType.fromString(fields[0]) == KeyType.UNKNOWN || !FINGERPRINT.matches(fields[1])
            ) {
                throw IOException("Malformed trust store entry")
            }
            return HostFingerprint(host, port, fields[0], fields[1], acceptedAt)
        }
    }
}
