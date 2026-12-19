package cn.vectory.syncplayer.di

import android.content.Context
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.sync.syncErrorResources

/**
 * 升级修复（ADR-010）：v13.6.0 及更早版本把服务器主机名格式化进 UNKNOWN_HOST / CONNECTION_REFUSED /
 * TIMEOUT 三条文案，并由同步引擎作为 `sync_log.errorMessage` 原样落库（该列只有文本，没有错误码）。
 * Room 停在 v6，这些行会跨升级存活并出现在同步历史里（红线 4：敏感信息不进 UI）。
 *
 * 每次打开数据库时把命中旧行的文案改写为真值表 [syncErrorResources] 的 `.message`；日志行本身与
 * 其他列不动。幂等：通用文案不匹配旧格式，重复打开不会再改写。
 *
 * 旧格式自 v11.2.0 引入、移除前从未改写，且只有 `values/` 一种语言，因此 [LEGACY_HOST_ERRORS]
 * 就是可能落库的全部带主机名文案。这里的字面量是匹配模式，不是展示文案（展示文案仍只来自 strings.xml）。
 */
internal class SyncLogLegacyErrorScrubCallback(private val context: Context) : RoomDatabase.Callback() {

    override fun onOpen(db: SupportSQLiteDatabase) {
        LEGACY_HOST_ERRORS.forEach { (code, legacyFormat) ->
            db.execSQL(
                "UPDATE sync_log SET errorMessage = ? WHERE errorMessage LIKE ?",
                arrayOf<Any?>(
                    context.getString(syncErrorResources(code).message),
                    // 字面量部分不含 LIKE 通配符；`%s` 是主机名，匹配任意串。
                    legacyFormat.replace("%s", "%"),
                ),
            )
        }
    }

    private companion object {
        /** v13.6.0 的旧文案格式（`%s` = 服务器主机名）→ 对应错误码。 */
        val LEGACY_HOST_ERRORS: List<Pair<SyncErrorCode, String>> = listOf(
            SyncErrorCode.UNKNOWN_HOST to "无法解析主机地址: %s",
            SyncErrorCode.CONNECTION_REFUSED to "连接被拒绝，请检查主机地址 %s 是否可达",
            SyncErrorCode.TIMEOUT to "连接超时，请检查网络连接和主机地址 %s",
        )
    }
}
