package cn.vectory.syncplayer.sync.smb

import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation

internal data class SmbEndpoint(val host: String, val authority: String, val port: Int)

private const val DEFAULT_PORT = 445
private const val MAX_PORT = 65535

private fun invalidEndpoint(): Nothing = throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT)

private fun splitAuthority(host: String): Pair<String, String?> {
    if (host.isEmpty() || host.any { it.isWhitespace() || it in "/\\?#@%" }) invalidEndpoint()
    if (host.startsWith('[')) {
        val end = host.indexOf(']')
        if (end < 0) invalidEndpoint()
        val rest = host.substring(end + 1)
        if (rest.isNotEmpty() && !rest.startsWith(':')) invalidEndpoint()
        return host.substring(0, end + 1) to if (rest.isEmpty()) null else rest.substring(1)
    }
    return if (host.count { it == ':' } == 1) {
        host.substringBefore(':') to host.substringAfter(':')
    } else {
        host to null
    }
}

private fun formatHost(host: String): String {
    val ipv6 = host.startsWith('[') || host.count { it == ':' } >= 2
    if (ipv6) {
        val formatted = if (host.startsWith('[')) host else "[$host]"
        if (!runCatching { java.net.URI("http://$formatted/").host != null }.getOrDefault(false)) invalidEndpoint()
        return formatted
    }
    val candidate = host.removeSuffix(".")
    val valid = candidate.isNotEmpty() && candidate.split('.').all { label ->
        label.isNotEmpty() && label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
    if (!valid) invalidEndpoint()
    return host
}

internal fun authority(host: String, port: Int): SmbEndpoint {
    val (bareHost, embedded) = splitAuthority(host)
    val formatted = formatHost(bareHost)
    if (embedded != null && (embedded.isEmpty() || embedded.any { it !in '0'..'9' })) invalidEndpoint()
    if (port !in 0..MAX_PORT) throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT, host = bareHost)
    val selected = embedded?.toIntOrNull() ?: if (embedded == null) port else invalidEndpoint()
    if (selected !in 0..MAX_PORT) throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT, host = bareHost)
    val effective = if (selected == 0) DEFAULT_PORT else selected
    val result = if (effective == DEFAULT_PORT) formatted else "$formatted:$effective"
    return SmbEndpoint(bareHost, result, effective)
}
