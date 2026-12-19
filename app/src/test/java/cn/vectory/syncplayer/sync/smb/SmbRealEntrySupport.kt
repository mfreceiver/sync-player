package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.sync.RemoteFileClient
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import jcifs.CIFSContext
import jcifs.SmbConstants
import jcifs.SmbResource
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.SmbFile
import java.util.Properties

internal fun realSmbCifsContext(): CIFSContext {
    val props = Properties().apply {
        setProperty("jcifs.smb.client.attrExpirationPeriod", "60000")
    }
    return BaseContext(PropertyConfiguration(props))
}

/**
 * Invokes jcifs-ng 2.1.10's package-private child entry constructor used by
 * [jcifs.smb.DirFileEntryAdapterIterator.adapt] so tests exercise real jcifs
 * directory naming (`name + "/"`) and locator parsing offline.
 */
internal fun realSmbEntry(
    parent: SmbFile,
    childName: String,
    isDirectory: Boolean = true,
    length: Long = 0L
): SmbFile {
    val ctor = SmbFile::class.java.getDeclaredConstructor(
        SmbResource::class.java,
        String::class.java,
        Boolean::class.javaPrimitiveType,
        Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType
    )
    ctor.isAccessible = true
    val attrs = if (isDirectory) SmbConstants.ATTR_DIRECTORY else SmbConstants.ATTR_NORMAL
    val now = 1_700_000_000_000L
    return ctor.newInstance(
        parent,
        childName,
        true,
        SmbConstants.TYPE_FILESYSTEM,
        attrs,
        now,
        now,
        now,
        length
    )
}

internal fun stubRealSmbDir(realParent: SmbFile, children: () -> Array<SmbFile>): SmbFile =
    mockk<SmbFile>(relaxed = true).also { dir ->
        every { dir.connect() } just Runs
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        every { dir.url } returns realParent.url
        every { dir.path } returns realParent.path
        every { dir.locator } returns realParent.locator
        every { dir.listFiles() } answers { children() }
    }

internal fun stubOnlineNetwork(context: Context) {
    val cm = mockk<ConnectivityManager>()
    val network = mockk<android.net.Network>()
    val caps = mockk<NetworkCapabilities>()
    every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
    every { cm.activeNetwork } returns network
    every { cm.getNetworkCapabilities(network) } returns caps
    every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
}

internal class RecordingRemoteFileClient(
    private val delegate: RemoteFileClient,
    val listedDirectories: MutableList<String> = mutableListOf(),
    val connectedPaths: MutableList<String> = mutableListOf()
) : RemoteFileClient by delegate {

    override suspend fun connect(source: SyncSource, remotePath: String) {
        connectedPaths += remotePath
        delegate.connect(source, remotePath)
    }

    override suspend fun listDirectories(path: String): List<RemoteFile> {
        listedDirectories += path
        return delegate.listDirectories(path)
    }
}
