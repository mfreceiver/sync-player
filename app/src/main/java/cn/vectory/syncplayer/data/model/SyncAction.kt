package cn.vectory.syncplayer.data.model

/**
 * Represents a single planned action during sync (dry run or real).
 */
data class SyncAction(
    val type: SyncActionType,
    val relativePath: String,
    val fileSize: Long = 0,
    val remoteModifiedTime: Long = 0
) {
    /** 按动作类型与相对路径生成唯一选择键，供预览排重与确认快照对齐使用。 */
    val selectionKey: String get() = "${type.name}:$relativePath"
}

enum class SyncActionType {
    DOWNLOAD,       // Remote has, local missing or different
    DELETE_LOCAL,   // Local has, remote missing
    DELETE_BOTH,    // Delete from both local and remote
    SKIP,           // Both identical, no action needed
}
