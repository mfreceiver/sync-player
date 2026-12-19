package cn.vectory.syncplayer.domain.sync

/** Canonical SMB path, or null for ambiguous segments and separators. */
fun normalizeSmbPath(raw: String): String? {
    if (raw == "/" || raw.isEmpty()) return "/"
    if (raw.any { it in "?#\\" }) return null
    val path = raw.removePrefix("/")
    if (path.isEmpty()) return null
    if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return path
}
