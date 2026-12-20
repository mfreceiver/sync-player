package cn.vectory.syncplayer.sync.smb

import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.sync.MAX_QUARANTINE_SCAN_DEPTH
import cn.vectory.syncplayer.sync.QUARANTINE_DIRECTORY
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.sync.syncMediaKind
import jcifs.smb.SmbFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * SMB 递归枚举：E8 不可恢复失败语义 + R1 取消检查点 + ADR-052 枚举完整性。
 *
 * 从 [SmbFileClient] 移出为独立单元：传输客户端只管连接与相对路径换算，这里只管
 * 「把一棵远端树完整地枚举出来」。
 *
 * R1 注意：jcifs 底层阻塞调用本身不可中断——checkpoint 只能让取消在**下一个
 * 条目/目录边界**生效（跳过剩余遍历、不再发起后续 listFiles，减少无用功）；
 * 正在进行的网络调用仍会跑完。与 [SftpFileClient] 每目录入口检查点（CQ-001）对齐。
 *
 * @param toRelativePath 把条目 URL 换算成相对扫描根的路径（锚定校验由调用方负责，异常上抛）。
 */
internal suspend fun listSmbTree(
    dir: SmbFile,
    toRelativePath: (SmbFile) -> String,
    emit: suspend (RemoteFile) -> Unit,
) {
    // R1: 递归入口检查点——已取消则立即以 CE 终结（CE 必须穿透，不得被吞）。
    currentCoroutineContext().ensureActive()
    val children = verifiedChildren(dir)
    for (child in children) {
        // R1: 条目边界检查点——取消在下一个条目生效，不再处理/枚举后续条目。
        currentCoroutineContext().ensureActive()
        // E8 (c): 单条目属性读取异常（length/lastModified/isDirectory 等）直接上抛，
        // 不再 Log.w 后跳过——静默跳过单文件同样会产生残缺快照。
        val name = child.name.trimEnd('/')
        if (name.equals(QUARANTINE_DIRECTORY, ignoreCase = true)) {
            if (!quarantineClean(child, dir)) {
                // 探针期间被取消 ⇒ 以 CE 终结，而不是报成隔离区阻断。
                currentCoroutineContext().ensureActive()
                throw RemoteScanQuarantineBlockedException(remotePath = dir.path)
            }
        } else if (child.isDirectory && syncMediaKind(name) != MediaKind.OTHER) {
            // ADR-052：与媒体文件同名的目录——本地同一个相对路径既可能是它、也可能是它下面的
            // 文件，无法从远端证明「这个路径下没有媒体」。记为阻断路径，不递归。
            emit(blockedSubtree(child, name, toRelativePath(child)))
        } else if (child.isDirectory) {
            listSmbTree(child, toRelativePath, emit)
        } else if (syncMediaKind(name) != MediaKind.OTHER) {
            emit(mediaFile(child, name, toRelativePath(child)))
        }
    }
}

/**
 * E8 (a)：列目录异常直接上抛，不得吞掉（原子树静默丢失会触发误删）；listFiles() 返回 null
 * 同样视为不可恢复的不完整。
 *
 * ADR-052（机制见 ADR-043）：jcifs 在后续分页失败时静默提前结束枚举，单次列表不能证明
 * 完整。每一层用第二次独立枚举核对名字集合，失败或不一致一律按未完成处理。
 */
private suspend fun verifiedChildren(dir: SmbFile): Array<SmbFile> {
    val children = dir.listFiles() ?: throw RemoteScanIncompleteException(remotePath = dir.path)
    if (childNames(children) != childNames(listedAgain(dir))) {
        throw RemoteScanIncompleteException(remotePath = dir.path)
    }
    return children
}

/** 第二次独立枚举：失败按未完成上抛（CE 原样传播），null 交给名字集合比对判为不一致。 */
private suspend fun listedAgain(dir: SmbFile): Array<SmbFile>? = try {
    dir.listFiles()
} catch (e: CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    currentCoroutineContext().ensureActive()
    throw RemoteScanIncompleteException(remotePath = dir.path, cause = e)
}

private fun childNames(entries: Array<SmbFile>?): Set<String>? =
    entries?.asSequence()?.map { it.name.trimEnd('/') }?.toSet()

/** 隔离目录探针：必须存在且为空；属性读取失败同样按阻断处理（CE 原样传播）。 */
private suspend fun quarantineClean(quarantine: SmbFile, dir: SmbFile): Boolean = try {
    quarantine.isDirectory && isSmbDirClean(quarantine)
} catch (e: CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    currentCoroutineContext().ensureActive()
    throw RemoteScanQuarantineBlockedException(remotePath = dir.path, cause = e)
}

/** 目录递归为空才算干净；任何一层枚举不完整、或超过最大深度，一律按「不干净」处理。 */
internal suspend fun isSmbDirClean(dir: SmbFile, depth: Int = 0): Boolean {
    currentCoroutineContext().ensureActive()
    val entries = if (depth > MAX_QUARANTINE_SCAN_DEPTH) null else completeEntries(dir)
    return entries != null && entries.all { child ->
        currentCoroutineContext().ensureActive()
        child.use { entry -> entry.isDirectory && isSmbDirClean(entry, depth + 1) }
    }
}

/**
 * jcifs swallows mid-pagination `CIFSException`s and silently ends the enumeration
 * (`DirFileEntryEnumIteratorBase.next()`), so a single listing cannot prove completeness.
 * Enumerate twice through two independent queries and require the same name set;
 * any mismatch or failure fails closed.
 */
private suspend fun completeEntries(dir: SmbFile): List<SmbFile>? {
    val entries = dir.listFiles() ?: return null
    currentCoroutineContext().ensureActive()
    val names = dir.list() ?: return null
    return entries.takeIf { listed -> listed.map { it.name }.toSet() == names.toSet() }?.toList()
}

private fun blockedSubtree(directory: SmbFile, name: String, relPath: String): RemoteFile =
    RemoteFile(
        path = relPath,
        name = name,
        isDirectory = true,
        lastModified = directory.lastModified,
        blockedSubtree = true,
    )

/**
 * 媒体文件条目。条目自身的一致性：长度不可知、或相对路径的最后一段不是条目名（URL 编解码
 * 歧义），都说明这条记录不能作为「在场 / 缺席」的证据。
 */
private fun mediaFile(file: SmbFile, name: String, relPath: String): RemoteFile {
    val size = file.length()
    if (size < 0 || relPath.substringAfterLast('/') != name) {
        throw RemoteScanIncompleteException(remotePath = relPath)
    }
    return RemoteFile(
        path = relPath,
        name = name,
        isDirectory = false,
        size = size,
        lastModified = file.lastModified
    )
}
