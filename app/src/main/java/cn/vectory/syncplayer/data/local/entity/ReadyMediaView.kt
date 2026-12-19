package cn.vectory.syncplayer.data.local.entity

import androidx.room.DatabaseView
import androidx.room.Embedded

@DatabaseView(
    viewName = "ready_media",
    value = "SELECT * FROM video_item WHERE storageState = 'READY'"
)
data class ReadyMediaView(@Embedded val item: VideoItemEntity)
