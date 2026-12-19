package cn.vectory.syncplayer.sync.smb

import kotlinx.coroutines.CancellationException
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.net.Socket

internal const val SMB_TRANSPORT_IMPL_CLASS_NAME = "jcifs.smb.SmbTransportImpl"
internal const val SMB_SOCKET_FIELD_NAME = "socket"

internal enum class SmbSocketSkip {
    UNSUPPORTED_TYPE,
    FIELD_MISSING,
    FIELD_MISMATCH,
    ACCESS_DENIED,
    READ_FAILED,
    CLOSE_FAILED,
    OWNER_MISMATCH,
    STILL_ACTIVE,
    UNAVAILABLE,
}

/**
 * Controlled read-only accessor for `jcifs.smb.SmbTransportImpl`'s private `socket` field.
 * Never walks superclasses, never scans alternative fields, and never mutates the field value.
 */
internal sealed interface SmbSocketField {
    class Readable(val read: (Any) -> Socket?) : SmbSocketField
    data class Unavailable(val reason: SmbSocketSkip) : SmbSocketField

    companion object {
        fun resolve(
            type: Class<*>,
            expectedClassName: String? = SMB_TRANSPORT_IMPL_CLASS_NAME,
            openAccess: (Field) -> Unit = { it.isAccessible = true },
        ): SmbSocketField {
            if (expectedClassName != null && type.name != expectedClassName) {
                return Unavailable(SmbSocketSkip.UNSUPPORTED_TYPE)
            }
            val fieldResult = runOrdinary { type.getDeclaredField(SMB_SOCKET_FIELD_NAME) }
            val field = fieldResult.getOrNull()
            return when {
                field == null -> unavailableForLookup(fieldResult.exceptionOrNull())
                !isExpectedSocketField(field) -> Unavailable(SmbSocketSkip.FIELD_MISMATCH)
                runOrdinary { openAccess(field) }.isFailure -> Unavailable(SmbSocketSkip.ACCESS_DENIED)
                else -> Readable { target -> field.get(target) as Socket? }
            }
        }

        private fun unavailableForLookup(failure: Throwable?): Unavailable {
            val reason = if (failure is NoSuchFieldException) {
                SmbSocketSkip.FIELD_MISSING
            } else {
                SmbSocketSkip.ACCESS_DENIED
            }
            return Unavailable(reason)
        }

        private fun isExpectedSocketField(field: Field): Boolean {
            val modifiers = field.modifiers
            return field.type == Socket::class.java &&
                Modifier.isPrivate(modifiers) &&
                !Modifier.isStatic(modifiers)
        }
    }
}

internal fun isOrdinaryException(failure: Throwable): Boolean =
    failure is Exception && failure !is CancellationException

internal inline fun <T> runOrdinary(block: () -> T): Result<T> {
    val result = runCatching(block)
    result.exceptionOrNull()?.let { failure ->
        if (!isOrdinaryException(failure)) throw failure
    }
    return result
}
