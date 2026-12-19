package cn.vectory.syncplayer.sync.smb

import jcifs.SmbTransport
import jcifs.config.PropertyConfiguration
import jcifs.smb.NtlmPasswordAuthenticator
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Modifier
import java.net.Socket
import java.util.Properties

/**
 * Unconditional JVM contract tests for the jcifs-ng `SmbTransportImpl.socket` reflection boundary
 * and real credential-context transport failure tracking.
 *
 * Intentionally contains NO `Assume`: any jcifs-ng upgrade that renames/changes the private
 * `socket` field or breaks `SmbTransportPoolImpl.removeTransport` dispatch fails here immediately.
 */
class SmbNegotiateSocketContractTest {

    private open class ParentWithSocket {
        @Suppress("unused")
        private val socket: Socket? = null
    }

    private class ChildWithoutOwnSocket : ParentWithSocket()

    private class WrongFieldTypeFixture {
        @Suppress("unused")
        private val socket: String? = "not-a-socket"
    }

    private class NonPrivateFieldFixture {
        @JvmField
        @Suppress("unused")
        internal var socket: Socket? = null
    }

    private object StaticFieldFixture {
        @JvmStatic
        @Suppress("unused")
        private val socket: Socket? = null
    }

    private class ValidFixture(@Suppress("unused") private val socket: Socket?)

    @Test
    fun socketFieldContractMatchesInstalledJcifs() {
        val implClass = Class.forName(SMB_TRANSPORT_IMPL_CLASS_NAME)
        val declaredField = implClass.getDeclaredField(SMB_SOCKET_FIELD_NAME)

        assertEquals(Socket::class.java, declaredField.type)
        assertTrue("socket field must be private", Modifier.isPrivate(declaredField.modifiers))
        assertFalse("socket field must not be static", Modifier.isStatic(declaredField.modifiers))

        val resolved = SmbSocketField.resolve(implClass)
        assertTrue(
            "production resolver must accept installed jcifs SmbTransportImpl, got $resolved",
            resolved is SmbSocketField.Readable,
        )
    }

    @Test
    fun resolverEnforcesClassNameDeclaredOnlyTypeModifiersAndAccess() {
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.UNSUPPORTED_TYPE),
            SmbSocketField.resolve(ValidFixture::class.java),
        )
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.FIELD_MISSING),
            SmbSocketField.resolve(
                ChildWithoutOwnSocket::class.java,
                expectedClassName = ChildWithoutOwnSocket::class.java.name,
            ),
        )
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.FIELD_MISMATCH),
            SmbSocketField.resolve(
                WrongFieldTypeFixture::class.java,
                expectedClassName = WrongFieldTypeFixture::class.java.name,
            ),
        )
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.FIELD_MISMATCH),
            SmbSocketField.resolve(
                NonPrivateFieldFixture::class.java,
                expectedClassName = NonPrivateFieldFixture::class.java.name,
            ),
        )
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.FIELD_MISMATCH),
            SmbSocketField.resolve(
                StaticFieldFixture::class.java,
                expectedClassName = StaticFieldFixture::class.java.name,
            ),
        )
        assertEquals(
            SmbSocketField.Unavailable(SmbSocketSkip.ACCESS_DENIED),
            SmbSocketField.resolve(
                ValidFixture::class.java,
                expectedClassName = ValidFixture::class.java.name,
                openAccess = { throw SecurityException("denied") },
            ),
        )

        val ce = CancellationException("cancel-open")
        val caughtCe = runCatching {
            SmbSocketField.resolve(
                ValidFixture::class.java,
                expectedClassName = ValidFixture::class.java.name,
                openAccess = { throw ce },
            )
        }.exceptionOrNull()
        assertSame(ce, caughtCe)
    }

    private fun smbTestProperties(): Properties = Properties().apply {
        setProperty("jcifs.smb.client.minVersion", "SMB202")
        setProperty("jcifs.smb.client.maxVersion", "SMB311")
        setProperty("jcifs.smb.client.responseTimeout", "5000")
        setProperty("jcifs.smb.client.soTimeout", "5000")
    }

    @Test
    fun credentialContextSeesFailedTransportBeforeThrow() {
        LoopbackTcpServer.immediateClose().use { server ->
            val observed = mutableListOf<SmbTransport>()
            val warnings = mutableListOf<String>()
            var fallbackClosed = 0
            val gate = Any()
            val failures = SmbNegotiateFailures()
            val support = SmbNegotiateSocketSupport(
                closeSocket = { sock ->
                    fallbackClosed++
                    sock.close()
                },
                warn = { warnings.add(it) },
            )
            val baseCtx = SmbConnectContext(
                configuration = SmbGatedConfiguration(PropertyConfiguration(smbTestProperties()), gate),
                gate = gate,
                failures = failures,
                actualPool = SmbNegotiateTrackingPool(failures) { observed.add(it) },
                socketSupport = support,
            )
            val credCtx = baseCtx.withCredentials(NtlmPasswordAuthenticator("", "u", "p"))

            assertSame(baseCtx.transportPool, credCtx.transportPool)
            var returnedCount = 0
            val ioFailure = runCatching {
                credCtx.transportPool.getSmbTransport(credCtx, "127.0.0.1", server.port, false, false)
                returnedCount++
            }.exceptionOrNull()

            server.requireNegotiateRead()
            assertTrue("expected IOException from String5, got $ioFailure", ioFailure is IOException)
            assertEquals(0, returnedCount)
            assertEquals(1, observed.size)
            assertEquals(1, failures.snapshot().size)
            assertSame(observed[0], failures.snapshot()[0])
            assertSame(credCtx.transportPool, observed[0].context.transportPool)

            val field = SmbSocketField.resolve(observed[0].javaClass) as SmbSocketField.Readable
            val leakedSocket = requireNotNull(field.read(observed[0])) {
                "failed transport should still hold an open socket before close"
            }
            assertFalse("socket should still be open before context.close()", leakedSocket.isClosed)

            credCtx.close()

            assertTrue("socket should be closed after credCtx.close()", leakedSocket.isClosed)
            assertEquals(1, fallbackClosed)
            assertEquals(0, warnings.size)
            assertTrue("failure set must be cleared after close", failures.snapshot().isEmpty())
            assertSame(
                "production cleanup must not overwrite socket field with null",
                leakedSocket,
                field.read(observed[0]),
            )
        }
    }
}
