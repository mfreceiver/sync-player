package cn.vectory.syncplayer.ui.util

/** SHA-256 指纹按 4 字符分组、统一 SHA256: 前缀，仅用于展示。 */
internal fun groupSha256Fingerprint(fingerprint: String): String =
    "SHA256:" + fingerprint.removePrefix("SHA256:").chunked(4).joinToString(" ")
