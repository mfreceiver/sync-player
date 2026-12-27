package cn.vectory.syncplayer.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import cn.vectory.syncplayer.data.model.OrientationPreference
import javax.inject.Inject
import javax.inject.Singleton

// AND-059: without a corruption handler, `data` throws CorruptionException into
// every collector/reader — one damaged write takes the app down wherever prefs
// are touched. Replacing the file with empty prefs is the least-bad recovery:
// every consumer already has a default for every key.
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "player_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

@Singleton
class UserPreferencesRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.dataStore

    // Retired raw keys — declarations removed, values may linger in an existing player_prefs
    // file (ignored by Preferences DataStore): long_press_speed, max_concurrent_downloads,
    // connection_timeout, analyze_on_download, double_tap_action.
    // Never reuse a retired name with a different type (a type mismatch throws on read).
    private object Keys {
        val ORIENTATION = stringPreferencesKey("orientation")
        val DEFAULT_SORT_MODE = stringPreferencesKey("default_sort_mode")
        val DEFAULT_FILTER = stringPreferencesKey("default_filter")
        val BROWSE_MODE = stringPreferencesKey("browse_mode")
        val VIEW_MODE = stringPreferencesKey("view_mode")
        val GRID_COLUMNS = intPreferencesKey("grid_columns")
        val STAGGERED_COLUMNS = intPreferencesKey("staggered_columns")
        val VOLUME_BALANCE = booleanPreferencesKey("volume_balance")
        val AUTO_HIDE_CONTROLS = booleanPreferencesKey("auto_hide_player_controls")
        val QUICK_RECYCLE = booleanPreferencesKey("quick_recycle")
        val SECURE_LOCK_ENABLED = booleanPreferencesKey("secure_lock_enabled")
        val ONBOARDING_DISMISSED = booleanPreferencesKey("onboarding_dismissed")
        // 外部 SD v2（任务包 B）：默认写入卷 id（storage.VolumeIds.INTERNAL / external:<uuid>）。
        val DEFAULT_WRITE_VOLUME = stringPreferencesKey("default_write_volume")
        // 外部 SD v2（任务包 B）：已登记外部卷的 uuid 集合（启动/同步开始时重登记）。
        val REGISTERED_EXTERNAL_VOLUMES = stringSetPreferencesKey("registered_external_volumes")
    }

    val orientation: Flow<OrientationPreference?> = dataStore.data.map { it[Keys.ORIENTATION]?.let { name -> try { OrientationPreference.valueOf(name) } catch (_: IllegalArgumentException) { null } } }

    val defaultSortMode: Flow<String> = dataStore.data.map {
        it[Keys.DEFAULT_SORT_MODE] ?: "FILENAME_ASC"
    }

    val defaultFilter: Flow<String> = dataStore.data.map {
        it[Keys.DEFAULT_FILTER] ?: "ALL"
    }

    val viewMode: Flow<String> = dataStore.data.map {
        it[Keys.VIEW_MODE] ?: "LIST"
    }

    val gridColumns: Flow<Int> = dataStore.data.map {
        (it[Keys.GRID_COLUMNS] ?: 3).coerceIn(1, 5)
    }

    val staggeredColumns: Flow<Int> = dataStore.data.map {
        (it[Keys.STAGGERED_COLUMNS] ?: it[Keys.GRID_COLUMNS] ?: 3).coerceIn(1, 5)
    }

    val browseMode: Flow<String> = dataStore.data.map {
        it[Keys.BROWSE_MODE] ?: "DIRECTORY"
    }

    val volumeBalance: Flow<Boolean> = dataStore.data.map {
        it[Keys.VOLUME_BALANCE] ?: false
    }

    val quickRecycle: Flow<Boolean> = dataStore.data.map {
        it[Keys.QUICK_RECYCLE] ?: true
    }

    // Secure lock enabled flag
    val secureLockEnabled: Flow<Boolean> = dataStore.data.map {
        it[Keys.SECURE_LOCK_ENABLED] ?: false
    }

    val onboardingDismissed: Flow<Boolean> = dataStore.data.map {
        it[Keys.ONBOARDING_DISMISSED] ?: false
    }

    // 外部 SD v2：默认写入卷（新文件落卷）；existing 行始终写回自身卷，不受此偏好影响。
    // 空值/异常值归一到内部卷 id（fail-safe：读不到偏好时永不指向不存在的卷）。
    val defaultWriteVolume: Flow<String> = dataStore.data.map {
        it[Keys.DEFAULT_WRITE_VOLUME]?.takeIf { id -> id.isNotBlank() }
            ?: cn.vectory.syncplayer.storage.VolumeIds.INTERNAL
    }

    // 外部 SD v2：已登记外部卷 uuid 集合（SyncStoragePort 启动/同步开始时据此重登记）。
    val registeredExternalVolumes: Flow<Set<String>> = dataStore.data.map {
        it[Keys.REGISTERED_EXTERNAL_VOLUMES] ?: emptySet()
    }

    suspend fun getOrientation(): OrientationPreference? = orientation.first()
    suspend fun getDefaultSortMode(): String = defaultSortMode.first()
    suspend fun getDefaultFilter(): String = defaultFilter.first()
    suspend fun getViewMode(): String = viewMode.first()
    suspend fun getGridColumns(): Int = gridColumns.first()
    suspend fun getStaggeredColumns(): Int = staggeredColumns.first()
    suspend fun getVolumeBalance(): Boolean = volumeBalance.first()
    suspend fun getAutoHideControls(): Boolean = dataStore.data.first()[Keys.AUTO_HIDE_CONTROLS] ?: true

    suspend fun setAutoHideControls(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_HIDE_CONTROLS] = enabled }
    }

    suspend fun getQuickRecycle(): Boolean = quickRecycle.first()

    suspend fun getSecureLockEnabled(): Boolean = secureLockEnabled.first()

    suspend fun getBrowseMode(): String = browseMode.first()

    suspend fun setOrientation(pref: OrientationPreference) {
        dataStore.edit { it[Keys.ORIENTATION] = pref.name }
    }

    suspend fun setDefaultSortMode(mode: String) {
        dataStore.edit { it[Keys.DEFAULT_SORT_MODE] = mode }
    }

    suspend fun setDefaultFilter(filter: String) {
        dataStore.edit { it[Keys.DEFAULT_FILTER] = filter }
    }

    suspend fun setViewMode(mode: String) {
        dataStore.edit { it[Keys.VIEW_MODE] = mode }
    }

    suspend fun setGridColumns(columns: Int) {
        dataStore.edit { it[Keys.GRID_COLUMNS] = columns.coerceIn(1, 5) }
    }

    suspend fun setStaggeredColumns(columns: Int) {
        dataStore.edit { it[Keys.STAGGERED_COLUMNS] = columns.coerceIn(1, 5) }
    }

    suspend fun setVolumeBalance(enabled: Boolean) {
        dataStore.edit { it[Keys.VOLUME_BALANCE] = enabled }
    }

    suspend fun setQuickRecycle(enabled: Boolean) {
        dataStore.edit { it[Keys.QUICK_RECYCLE] = enabled }
    }

    suspend fun setSecureLockEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.SECURE_LOCK_ENABLED] = enabled }
    }

    suspend fun setBrowseMode(mode: String) {
        dataStore.edit { it[Keys.BROWSE_MODE] = mode }
    }

    suspend fun getOnboardingDismissed(): Boolean = onboardingDismissed.first()

    suspend fun setOnboardingDismissed(dismissed: Boolean) {
        dataStore.edit { it[Keys.ONBOARDING_DISMISSED] = dismissed }
    }

    suspend fun getDefaultWriteVolume(): String = defaultWriteVolume.first()

    suspend fun getRegisteredExternalVolumes(): Set<String> = registeredExternalVolumes.first()

    suspend fun setRegisteredExternalVolumes(uuids: Set<String>) {
        dataStore.edit { it[Keys.REGISTERED_EXTERNAL_VOLUMES] = uuids }
    }

    suspend fun setDefaultWriteVolume(volumeId: String) {
        dataStore.edit { it[Keys.DEFAULT_WRITE_VOLUME] = volumeId }
    }
}
