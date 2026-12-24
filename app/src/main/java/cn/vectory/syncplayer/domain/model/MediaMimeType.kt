package cn.vectory.syncplayer.domain.model

/** MIME type used both by the provider and share intents. */
fun mediaMimeType(fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return videoMimeType(extension) ?: imageMimeType(extension) ?: otherMimeType(extension)
}

private fun videoMimeType(extension: String): String? = when (extension) {
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "ts" -> "video/mp2t"
    "avi" -> "video/x-msvideo"
    "flv" -> "video/x-flv"
    "wmv" -> "video/x-ms-wmv"
    "3gp" -> "video/3gpp"
    "mpeg", "mpg" -> "video/mpeg"
    else -> null
}

private fun imageMimeType(extension: String): String? = when (extension) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "bmp" -> "image/bmp"
    "webp" -> "image/webp"
    "heic" -> "image/heic"
    "heif" -> "image/heif"
    else -> null
}

private fun otherMimeType(extension: String): String = when (extension) {
    "mp3" -> "audio/mpeg"
    "flac" -> "audio/flac"
    "wav" -> "audio/wav"
    "aac" -> "audio/aac"
    "ogg" -> "audio/ogg"
    "srt", "ass", "nfo", "txt" -> "text/plain"
    else -> "application/octet-stream"
}
