package cn.vectory.syncplayer.data.model

/**
 * A file/directory entry on the remote server.
 *
 * [blockedSubtree]（ADR-052）：只出现在递归扫描（`listFiles` / `scanFiles`）的流里，表示
 * 「路径确定存在、但其下的内容没有被枚举」的远端对象——不跟随的链接、与媒体文件同名的目录。
 * 它不是媒体文件：扫描器不把它计入远端索引，而是把它的 `path` 记为**阻断路径**，该路径本身
 * 及其全部后代都不得派生本地删除。浏览等其它接口不产生这种条目。
 */
data class RemoteFile(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val lastModified: Long = 0,
    val blockedSubtree: Boolean = false,
)
