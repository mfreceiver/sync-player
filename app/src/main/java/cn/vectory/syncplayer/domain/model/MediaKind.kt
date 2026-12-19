package cn.vectory.syncplayer.domain.model

enum class MediaKind {
    VIDEO, IMAGE, OTHER, UNKNOWN;

    companion object {
        /**
         * 媒体类型判定的单一真源（neon P3-3：与 ui/util/VideoUtils 的扩展名集合对齐，
         * 后者已改为委托本函数）。UI 浏览过滤与同步扫描共用同一份清单。
         */
        fun fromFileName(name: String): MediaKind =
            when (name.substringAfterLast('.', "").lowercase()) {
                "mp4", "mkv", "webm", "mov", "m4v", "ts", "avi",
                "flv", "wmv", "3gp", "mpeg", "mpg" -> VIDEO
                "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp" -> IMAGE
                else -> OTHER
            }
    }
}
