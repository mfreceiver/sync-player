package cn.vectory.syncplayer.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import cn.vectory.syncplayer.domain.model.MediaKind

@Entity(
    tableName = "scan",
    foreignKeys = [ForeignKey(
        entity = SyncRelationEntity::class,
        parentColumns = ["id"],
        childColumns = ["relationId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("relationId")]
)
data class ScanEntity(
    val relationId: Long,
    val sessionId: String,
    val state: String = "OPEN",
    @PrimaryKey(autoGenerate = true) val id: Long = 0
)

@Entity(
    tableName = "scan_entry",
    primaryKeys = ["scanId", "remoteRelativePath"],
    foreignKeys = [ForeignKey(
        entity = ScanEntity::class,
        parentColumns = ["id"],
        childColumns = ["scanId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class ScanEntryEntity(
    val scanId: Long,
    val remoteRelativePath: String,
    val name: String,
    val sizeBytes: Long,
    val mtimeMillis: Long,
    val isDirectory: Boolean,
    val mediaKind: MediaKind
)
