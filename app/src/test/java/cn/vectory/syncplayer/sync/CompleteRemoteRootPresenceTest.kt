package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.ScanEntry
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.sync.SyncRemoteScanner.CompleteRemoteRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-052：尾扫根索引的 [CompleteRemoteRoot.presence] 是镜像删除唯一的「远端是否还有这个路径」
 * 判定。它必须在本地索引上给出可证明的结论：说不清的一律 Unknown，不得落入 ProvenAbsent。
 */
class CompleteRemoteRootPresenceTest {

    private fun entry(path: String) = ScanEntry(
        remoteRelativePath = path,
        name = path.substringAfterLast('/'),
        sizeBytes = 10L,
        mtimeMillis = 1_000L,
        isDirectory = false,
        mediaKind = MediaKind.VIDEO,
    )

    private fun root(
        vararg paths: String,
        blocked: Set<String> = emptySet(),
        protocol: SyncProtocol = SyncProtocol.SFTP,
        remoteRoot: String = "media",
    ) = CompleteRemoteRoot(paths.associateWith { entry(it) }, blocked, protocol, remoteRoot)

    @Test
    fun `exact remote file is Present and sibling is ProvenAbsent`() {
        val index = root("a/one.mp4", "b/two.mp4")
        assertEquals(RemotePresence.Present, index.presence("a/one.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("a/gone.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("c/new.mp4"))
        assertFalse(index.isEmpty)
    }

    @Test
    fun `blocked path itself and any descendant are Unknown but outsiders stay ProvenAbsent`() {
        val index = root("keep.mp4", blocked = setOf("clip.mp4", "nested/dir.mkv/"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("clip.mp4"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("clip.mp4/inner.mp4"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("nested/dir.mkv/x.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("other/gone.mp4"))
    }

    @Test
    fun `blocked path only blocks its subtree not a string prefix`() {
        val index = root("keep.mp4", blocked = setOf("clip.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("clip.mp4.bak.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("clip.mp4s/x.mp4"))
    }

    @Test
    fun `case alias of a remote file or blocked path is Unknown`() {
        val index = root("a/One.MP4", blocked = setOf("Dir.MKV"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("a/one.mp4"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("dir.mkv/inside.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("a/two.mp4"))
    }

    @Test
    fun `non canonical candidate path is Unknown even when nothing matches`() {
        val index = root("a/one.mp4")
        for (bad in listOf(
            "", "a//b.mp4", "/a/b.mp4", "a/b.mp4/", "a/../b.mp4", "a/./b.mp4", "a/$QUARANTINE_DIRECTORY/b.mp4"
        )) {
            assertEquals(bad, RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence(bad))
        }
    }

    @Test
    fun `SMB candidate or root with URL meta characters is Unknown`() {
        val index = root("a/one.mp4", protocol = SyncProtocol.SMB, remoteRoot = "share/media")
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("100% clip.mp4"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("what.is#this.mp4"))
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), index.presence("a?b.mp4"))
        assertEquals(RemotePresence.ProvenAbsent, index.presence("a/gone.mp4"))

        val metaRoot = root("a/one.mp4", protocol = SyncProtocol.SMB, remoteRoot = "share/50% off")
        assertEquals(RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE), metaRoot.presence("a/gone.mp4"))

        val sftp = root("a/one.mp4", protocol = SyncProtocol.SFTP)
        assertEquals(RemotePresence.ProvenAbsent, sftp.presence("100% clip.mp4"))
    }

    @Test
    fun `empty remote root proves nothing and reports empty`() {
        val index = root()
        assertTrue(index.isEmpty)
        assertEquals(RemotePresence.ProvenAbsent, index.presence("anything.mp4"))
    }

    @Test
    fun `empty index with only blocked paths still counts as empty remote`() {
        val index = root(blocked = setOf("clip.mp4"))
        assertTrue(index.isEmpty)
    }

    @Test
    fun `matchesDownload requires exact size and mtime of the indexed entry`() {
        val index = root("a/one.mp4")
        val action = SyncAction(
            type = SyncActionType.DOWNLOAD,
            relativePath = "a/one.mp4",
            fileSize = 10L,
            remoteModifiedTime = 1_000L,
        )
        assertTrue(index.matchesDownload(action))
        assertFalse(index.matchesDownload(action.copy(fileSize = 11L)))
        assertFalse(index.matchesDownload(action.copy(remoteModifiedTime = 2_000L)))
        assertFalse(index.matchesDownload(action.copy(relativePath = "a/two.mp4")))
    }
}
