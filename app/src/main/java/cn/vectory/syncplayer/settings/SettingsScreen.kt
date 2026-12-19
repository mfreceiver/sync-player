package cn.vectory.syncplayer.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.BuildConfig
import cn.vectory.syncplayer.ui.components.NavigatingBackTopBar
import cn.vectory.syncplayer.ui.components.rememberNavigatingBackState
import cn.vectory.syncplayer.R

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
    onNavigateToMetadataRebuild: () -> Unit = {},
    onNavigateToGainAnalysis: () -> Unit = {},
    onNavigateToSyncSourceList: () -> Unit = {},
    onNavigateToSyncRelationList: () -> Unit = {},
    onNavigateToStorageManagement: () -> Unit = {},
    onNavigateToDebugLog: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
) {
    val settingsState by viewModel.settingsState.collectAsStateWithLifecycle()
    val authCapabilityInfo by viewModel.authCapabilityInfo.collectAsStateWithLifecycle()
    val defaultWriteVolume by viewModel.defaultWriteVolume.collectAsStateWithLifecycle()
    val currentContext = LocalContext.current
    val navigatingBack = rememberNavigatingBackState()
    // Re-read on every resume: the user changes this in system settings, not in-app.
    var notificationsGranted by remember { mutableStateOf(hasNotificationPermission(currentContext)) }

    LifecycleResumeEffect(Unit) {
        viewModel.refreshAuthCapability()
        viewModel.refreshDefaultWriteVolume()
        notificationsGranted = hasNotificationPermission(currentContext)
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            NavigatingBackTopBar(
                title = { Text(stringResource(R.string.settings_title)) },
                state = navigatingBack,
                onBack = onNavigateBack
            )
        }
    ) { padding ->
        if (settingsState == null) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        val state = settingsState!!
        val locationLabel = stringResource(
            when (defaultWriteVolume) {
                DefaultWriteVolumeState.LOADING -> R.string.settings_default_volume_loading
                DefaultWriteVolumeState.INTERNAL -> R.string.storage_current_internal
                DefaultWriteVolumeState.EXTERNAL_READY -> R.string.storage_volume_external
                DefaultWriteVolumeState.EXTERNAL_UNAVAILABLE -> R.string.settings_default_volume_external_unavailable
                DefaultWriteVolumeState.UNKNOWN -> R.string.settings_default_volume_unknown
            }
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                stringResource(R.string.settings_section_sync),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_configure_source)) },
                leadingContent = { Icon(Icons.Default.Cloud, contentDescription = null) },
                modifier = Modifier.clickable { onNavigateToSyncSourceList() }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_configure_sync)) },
                leadingContent = { Icon(Icons.Default.Sync, contentDescription = null) },
                modifier = Modifier.clickable { onNavigateToSyncRelationList() }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.storage_management)) },
                supportingContent = { Text(stringResource(R.string.storage_management_desc, locationLabel)) },
                leadingContent = { Icon(Icons.Default.Folder, contentDescription = null) },
                modifier = Modifier.clickable { onNavigateToStorageManagement() }
            )

            // The first background sync asks once; a dismissed prompt must not become a dead end.
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_notifications)) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (notificationsGranted) R.string.settings_notifications_granted
                            else R.string.settings_notifications_denied
                        )
                    )
                },
                leadingContent = { Icon(Icons.Default.Notifications, contentDescription = null) },
                modifier = Modifier.clickable { openNotificationSettings(currentContext) },
                trailingContent = {
                    if (!notificationsGranted) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                    }
                }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_show_onboarding)) },
                supportingContent = { Text(stringResource(R.string.settings_show_onboarding_desc)) },
                leadingContent = { Icon(Icons.Default.Lightbulb, contentDescription = null) },
                modifier = Modifier.clickable { viewModel.resetOnboardingDismissed() }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Text(
                stringResource(R.string.settings_section_playback),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_quick_recycle)) },
                supportingContent = { Text(stringResource(R.string.settings_quick_recycle_desc)) },
                leadingContent = { Icon(Icons.Default.Delete, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = state.quickRecycle,
                        onCheckedChange = { viewModel.setQuickRecycle(it) }
                    )
                }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_volume_balance)) },
                supportingContent = { Text(stringResource(R.string.settings_volume_balance_desc)) },
                leadingContent = { Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null) },
                trailingContent = {
                    // AND-076: two unrelated actions on one row was ambiguous —
                    // the row now toggles the setting (matching switch-row
                    // convention), and the chevron is the navigation affordance.
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = state.volumeBalance,
                            onCheckedChange = { viewModel.setVolumeBalance(it) }
                        )
                        IconButton(onClick = onNavigateToGainAnalysis) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.gain_title)
                            )
                        }
                    }
                },
                modifier = Modifier.clickable { viewModel.setVolumeBalance(!state.volumeBalance) }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_orientation_follow_system)) },
                supportingContent = { Text(stringResource(R.string.settings_orientation_follow_system_desc)) },
                leadingContent = { Icon(Icons.Default.ScreenRotation, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = state.followSystemOrientation,
                        onCheckedChange = { viewModel.setFollowSystemOrientation(it) }
                    )
                },
                modifier = Modifier.clickable { viewModel.setFollowSystemOrientation(!state.followSystemOrientation) }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Text(
                stringResource(R.string.settings_section_system),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_app_lock)) },
                supportingContent = {
                    val cap = authCapabilityInfo
                    if (!cap.canAuthenticate) {
                        Text(stringResource(R.string.settings_no_auth), color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(stringResource(R.string.settings_auth_support, cap.description))
                    }
                },
                leadingContent = { Icon(Icons.Default.Lock, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = state.secureLockEnabled,
                        onCheckedChange = { checked ->
                            val activity = currentContext as? FragmentActivity
                            if (activity != null) {
                                viewModel.authenticateAndToggle(activity, checked)
                            }
                        },
                        enabled = authCapabilityInfo.canAuthenticate
                    )
                }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Text(
                stringResource(R.string.settings_section_maintenance),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_rebuild_metadata)) },
                supportingContent = { Text(stringResource(R.string.settings_rebuild_metadata_desc)) },
                leadingContent = { Icon(Icons.Default.Build, contentDescription = null) },
                modifier = Modifier.clickable { onNavigateToMetadataRebuild() }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.debug_log_title)) },
                leadingContent = { Icon(Icons.Default.BugReport, contentDescription = null) },
                modifier = Modifier.clickable { onNavigateToDebugLog() }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_app_version)) },
                leadingContent = { Icon(Icons.Default.Info, contentDescription = null) },
                trailingContent = {
                    Text(
                        BuildConfig.VERSION_NAME,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                // AND-079: AboutScreen (version + sync-log viewer) was unreachable —
                // the version row is its natural entry point.
                modifier = Modifier.clickable { onNavigateToAbout() }
            )

        }
    }
}

private fun hasNotificationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun openNotificationSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    )
}
