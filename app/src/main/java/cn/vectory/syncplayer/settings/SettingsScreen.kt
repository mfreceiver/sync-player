package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassScaffold
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.semantics.Role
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
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings
import cn.vectory.syncplayer.ui.glass.glassSurface
import androidx.compose.ui.graphics.Color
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
    val glassSettings = LocalGlassSettings.current
    // Re-read on every resume: the user changes this in system settings, not in-app.
    var notificationsGranted by remember { mutableStateOf(hasNotificationPermission(currentContext)) }

    LifecycleResumeEffect(Unit) {
        viewModel.refreshAuthCapability()
        viewModel.refreshDefaultWriteVolume()
        notificationsGranted = hasNotificationPermission(currentContext)
        onPauseOrDispose { }
    }

    GlassScaffold(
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
            return@GlassScaffold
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
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = GlassTokens.gutter),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                stringResource(R.string.settings_section_sync),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
            )
            Column(Modifier.fillMaxWidth().glassSurface(GlassRole.Card, GlassTokens.cardRadius)) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_configure_source)) },
                    leadingContent = { Icon(Icons.Default.Cloud, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToSyncSourceList() }
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_configure_sync)) },
                    leadingContent = { Icon(Icons.Default.Sync, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToSyncRelationList() }
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.storage_management)) },
                    supportingContent = { Text(stringResource(R.string.storage_management_desc, locationLabel)) },
                    leadingContent = { Icon(Icons.Default.Folder, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToStorageManagement() }
                )

                SettingsDivider()
                // The first background sync asks once; a dismissed prompt must not become a dead end.
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_show_onboarding)) },
                    supportingContent = { Text(stringResource(R.string.settings_show_onboarding_desc)) },
                    leadingContent = { Icon(Icons.Default.Lightbulb, contentDescription = null) },
                    modifier = Modifier.clickable { viewModel.resetOnboardingDismissed() }
                )
            }

            Text(
                stringResource(R.string.settings_section_playback),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            Column(Modifier.fillMaxWidth().glassSurface(GlassRole.Card, GlassTokens.cardRadius)) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_quick_recycle)) },
                    supportingContent = { Text(stringResource(R.string.settings_quick_recycle_desc)) },
                    leadingContent = { Icon(Icons.Default.Delete, contentDescription = null) },
                    trailingContent = {
                        Switch(
                            checked = state.quickRecycle,
                            onCheckedChange = null
                        )
                    },
                    modifier = Modifier.toggleable(
                        value = state.quickRecycle,
                        role = Role.Switch,
                        onValueChange = viewModel::setQuickRecycle
                    )
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                                onCheckedChange = null
                            )
                            IconButton(onClick = onNavigateToGainAnalysis) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = stringResource(R.string.gain_title)
                                )
                            }
                        }
                    },
                    modifier = Modifier.toggleable(
                        value = state.volumeBalance,
                        role = Role.Switch,
                        onValueChange = viewModel::setVolumeBalance
                    )
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_orientation_follow_system)) },
                    supportingContent = { Text(stringResource(R.string.settings_orientation_follow_system_desc)) },
                    leadingContent = { Icon(Icons.Default.ScreenRotation, contentDescription = null) },
                    trailingContent = {
                        Switch(
                            checked = state.followSystemOrientation,
                            onCheckedChange = null
                        )
                    },
                    modifier = Modifier.toggleable(
                        value = state.followSystemOrientation,
                        role = Role.Switch,
                        onValueChange = viewModel::setFollowSystemOrientation
                    )
                )
            }

            Text(
                stringResource(R.string.settings_section_system),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            Column(Modifier.fillMaxWidth().glassSurface(GlassRole.Card, GlassTokens.cardRadius)) {
                if (glassSettings != null) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(stringResource(R.string.settings_reduce_transparency)) },
                        supportingContent = { Text(stringResource(R.string.settings_reduce_transparency_desc)) },
                        trailingContent = {
                            Switch(checked = glassSettings.reduceTransparency, onCheckedChange = null)
                        },
                        modifier = Modifier.toggleable(
                            value = glassSettings.reduceTransparency,
                            role = Role.Switch,
                            onValueChange = { glassSettings.reduceTransparency = it },
                        ),
                    )
                    SettingsDivider()
                }

                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                            onCheckedChange = null,
                            enabled = authCapabilityInfo.canAuthenticate
                        )
                    },
                    modifier = Modifier.toggleable(
                        value = state.secureLockEnabled,
                        enabled = authCapabilityInfo.canAuthenticate,
                        role = Role.Switch,
                        onValueChange = { checked ->
                            val activity = currentContext as? FragmentActivity
                            if (activity != null) viewModel.authenticateAndToggle(activity, checked)
                        }
                    )
                )
            }

            Text(
                stringResource(R.string.settings_section_maintenance),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
            )

            Column(Modifier.fillMaxWidth().glassSurface(GlassRole.Card, GlassTokens.cardRadius)) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.settings_rebuild_metadata)) },
                    supportingContent = { Text(stringResource(R.string.settings_rebuild_metadata_desc)) },
                    leadingContent = { Icon(Icons.Default.Build, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToMetadataRebuild() }
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.debug_log_title)) },
                    leadingContent = { Icon(Icons.Default.BugReport, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigateToDebugLog() }
                )
                SettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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

@Composable
internal fun SettingsGlassCard(
    modifier: Modifier = Modifier,
    colors: CardColors = CardDefaults.cardColors(containerColor = Color.Transparent),
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.glassSurface(GlassRole.Card, GlassTokens.cardRadius),
        shape = RoundedCornerShape(GlassTokens.cardRadius),
        colors = colors,
        content = content,
    )
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = GlassTokens.gutter),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
        thickness = 0.5.dp,
    )
}
