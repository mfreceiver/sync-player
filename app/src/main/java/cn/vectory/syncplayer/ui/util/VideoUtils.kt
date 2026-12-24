package cn.vectory.syncplayer.ui.util

import cn.vectory.syncplayer.domain.model.MediaKind

/** 扩展名清单的单一真源在 [MediaKind.fromFileName]；本文件只提供 UI 侧便捷谓词。 */

internal fun isVideoFile(fileName: String): Boolean =
    MediaKind.fromFileName(fileName) == MediaKind.VIDEO

internal fun isImageFile(fileName: String): Boolean =
    MediaKind.fromFileName(fileName) == MediaKind.IMAGE

internal fun isMediaFile(fileName: String): Boolean = isVideoFile(fileName) || isImageFile(fileName)

internal fun extractParentPath(relativePath: String): String {
    val lastSlash = relativePath.lastIndexOf('/')
    return if (lastSlash >= 0) relativePath.substring(0, lastSlash) else ""
}

internal fun getMimeType(fileName: String): String =
    cn.vectory.syncplayer.domain.model.mediaMimeType(fileName)
