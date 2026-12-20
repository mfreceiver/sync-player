package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile

/** 与 [keptRemote] 对应、元数据一致的本地行：远端条目在场 ⇒ 既不下载也不删除。 */
internal val keptLocal = VideoItemEntity(
    id = 9L, syncRelationId = 1L, relativePath = "kept.mp4", fileName = "kept.mp4",
    fileSize = 10L, remoteModifiedTime = 1000L,
)

/**
 * ADR-052 空远端保护：远端一个媒体都没有时不可能证明本地行缺席。用例里「待删行不在远端」的
 * 场景让远端仍带着这个已同步的媒体文件，根索引才是非空的；它与 [keptLocal] 元数据一致，不会
 * 给计划添 download / delete。
 */
internal val keptRemote = RemoteFile(
    path = keptLocal.relativePath, name = keptLocal.fileName, isDirectory = false,
    size = keptLocal.fileSize, lastModified = checkNotNull(keptLocal.remoteModifiedTime),
)
