package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.GlassScaffold
import cn.vectory.syncplayer.ui.glass.GlassAlertDialog

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import cn.vectory.syncplayer.ui.components.DetailCard
import cn.vectory.syncplayer.ui.theme.LocalExtendedColors
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.syncErrorMessage
import cn.vectory.syncplayer.ui.components.FormResultText
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.components.NavigatingBackTopBar
import cn.vectory.syncplayer.ui.components.rememberNavigatingBackState
import cn.vectory.syncplayer.ui.util.groupSha256Fingerprint
import java.text.DateFormat
import java.util.Date
import java.util.Locale



@Composable
fun SyncSourceEditScreen(
    onNavigateBack: () -> Unit,
    onNavigateToSourceList: () -> Unit,
    viewModel: SyncSourceEditViewModel = hiltViewModel()
) {
    val extendedColors = LocalExtendedColors.current
    val name by viewModel.name.collectAsStateWithLifecycle()
    val hostFocus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var nameTouched by remember { mutableStateOf(false) }
    var hostTouched by remember { mutableStateOf(false) }
    var portTouched by remember { mutableStateOf(false) }
    val protocol by viewModel.protocol.collectAsStateWithLifecycle()
    val host by viewModel.host.collectAsStateWithLifecycle()
    val port by viewModel.port.collectAsStateWithLifecycle()
    val validPort = validSourcePort(port) != null
    val username by viewModel.username.collectAsStateWithLifecycle()
    val password by viewModel.password.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTesting.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val saveResult by viewModel.saveResult.collectAsStateWithLifecycle()
    val loadState by viewModel.loadState.collectAsStateWithLifecycle()
    val emptyPasswordConfirmed by viewModel.emptyPasswordConfirmed.collectAsStateWithLifecycle()
    val hostFingerprint by viewModel.hostFingerprint.collectAsStateWithLifecycle()
    val retrustResult by viewModel.retrustResult.collectAsStateWithLifecycle()
    val isRetrusting by viewModel.isRetrusting.collectAsStateWithLifecycle()
    val recovery = loadState == SourceEditLoadState.CREDENTIAL_RECOVERY
    val credentialInputReady = !recovery || password.isNotEmpty() || emptyPasswordConfirmed
    val emptyPasswordLabel = stringResource(R.string.source_confirm_empty_password)

    val sourceId = viewModel.sourceId
    var passwordVisible by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var retrustFingerprint by remember { mutableStateOf<HostFingerprint?>(null) }
    val navigatingBack = rememberNavigatingBackState()

    retrustFingerprint?.let { fingerprint ->
        GlassAlertDialog(
            onDismissRequest = { retrustFingerprint = null },
            title = { Text(stringResource(R.string.source_retrust_title)) },
            text = { Text(stringResource(R.string.source_retrust_message, fingerprint.host, fingerprint.port,
                groupSha256Fingerprint(fingerprint.sha256Fingerprint))) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.retrustHostKey(fingerprint)
                    retrustFingerprint = null
                }) { Text(stringResource(R.string.source_retrust_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { retrustFingerprint = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    GlassScaffold(
        topBar = {
            NavigatingBackTopBar(
                title = { Text(if (sourceId > 0L) stringResource(R.string.source_edit) else stringResource(R.string.source_new)) },
                state = navigatingBack,
                onBack = onNavigateBack
            )
        }
    ) { padding ->
        if (loadState == SourceEditLoadState.FAILED) {
            FullScreenError(
                message = stringResource(R.string.source_edit_load_failed),
                onRetry = { viewModel.retryLoad() },
                modifier = Modifier.padding(padding)
            )
            return@GlassScaffold
        }
        if (loadState == SourceEditLoadState.LOADING) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = androidx.compose.ui.Alignment.Center) {
                CircularProgressIndicator()
            }
            return@GlassScaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime).only(WindowInsetsSides.Bottom))
                .verticalScroll(rememberScrollState())
                .padding(
                    PaddingValues(
                        start = padding.calculateStartPadding(LocalLayoutDirection.current),
                        top = padding.calculateTopPadding(),
                        end = padding.calculateEndPadding(LocalLayoutDirection.current),
                    )
                )
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            hostFingerprint?.let { fingerprint ->
                HostFingerprintCard(fingerprint, enabled = !isRetrusting && !isSaving) {
                    retrustFingerprint = fingerprint
                }
            }
            when (val result = retrustResult) {
                HostKeyRetrustResult.Changed -> if (hostFingerprint != null) {
                    FormResultText(stringResource(R.string.source_retrust_changed), isSuccess = false)
                }
                is HostKeyRetrustResult.Failed -> {
                    FormResultText(resolvedSyncErrorText(result.code, SyncOperation.CONNECT), isSuccess = false)
                }
                HostKeyRetrustResult.Cleared,
                HostKeyRetrustResult.AlreadyRemoved,
                null -> Unit
            }
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    if (recovery) {
                        FormResultText(stringResource(R.string.source_credentials_recovery), isSuccess = false)
                        Spacer(Modifier.height(12.dp))
                    }
                    OutlinedTextField(
                        value = name,
                        enabled = !isSaving,
                        onValueChange = { viewModel.setName(it) },
                        label = { Text(stringResource(R.string.source_name)) },
                        placeholder = { Text(stringResource(R.string.source_name_placeholder), color = extendedColors.placeholderGrey) },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) nameTouched = true },
                        isError = nameTouched && name.isBlank(),
                        supportingText = {
                            if (nameTouched && name.isBlank()) Text(stringResource(R.string.settings_field_required))
                        },
                        keyboardActions = KeyboardActions(onNext = { hostFocus.requestFocus() }),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        singleLine = true
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = protocol == SyncProtocol.SMB,
                            enabled = !isSaving,
                            onClick = { viewModel.setProtocol(SyncProtocol.SMB) },
                            label = { Text("SMB") }
                        )
                        FilterChip(
                            selected = protocol == SyncProtocol.SFTP,
                            enabled = !isSaving,
                            onClick = { viewModel.setProtocol(SyncProtocol.SFTP) },
                            label = { Text("SFTP") }
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = host,
                        enabled = !isSaving,
                        onValueChange = { viewModel.setHost(it) },
                        label = { Text(stringResource(R.string.source_server)) },
                        placeholder = { Text(stringResource(R.string.source_server_placeholder), color = extendedColors.placeholderGrey) },
                        modifier = Modifier.fillMaxWidth().focusRequester(hostFocus)
                            .onFocusChanged { if (it.isFocused) hostTouched = true },
                        isError = hostTouched && host.isBlank(),
                        supportingText = {
                            if (hostTouched && host.isBlank()) Text(stringResource(R.string.settings_field_required))
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        singleLine = true
                    )

                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = port,
                        enabled = !isSaving,
                        onValueChange = { viewModel.setPort(it) },
                        label = { Text(stringResource(R.string.source_port)) },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) portTouched = true },
                        isError = portTouched && !validPort,
                        supportingText = {
                            if (portTouched && !validPort) Text(stringResource(R.string.settings_port_invalid))
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number, imeAction = ImeAction.Next
                        )
                    )

                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = username,
                        enabled = !isSaving,
                        onValueChange = { viewModel.setUsername(it) },
                        label = { Text(stringResource(R.string.source_username)) },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        singleLine = true
                    )

                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password,
                        enabled = !isSaving,
                        onValueChange = { viewModel.setPassword(it) },
                        label = { Text(stringResource(R.string.source_password)) },
                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        singleLine = true,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(enabled = !isSaving, onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    imageVector = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (passwordVisible) stringResource(R.string.source_hide_password) else stringResource(R.string.source_show_password)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(12.dp))
                    if (recovery && password.isEmpty()) {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(
                                checked = emptyPasswordConfirmed,
                                enabled = !isSaving,
                                onCheckedChange = viewModel::confirmEmptyPassword,
                                modifier = Modifier.semantics {
                                    contentDescription = emptyPasswordLabel
                                }
                            )
                            Text(stringResource(R.string.source_confirm_empty_password))
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = viewModel::testConnection,
                            enabled = !isTesting && !isSaving && credentialInputReady && host.isNotBlank() && validPort,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isTesting) stringResource(R.string.source_testing) else stringResource(R.string.source_test_connection))
                        }
                        Button(
                            onClick = viewModel::save,
                            // AND-057: after a successful save the screen navigates
                            // away; if navigation is deferred a frame or fails, a
                            // repeat tap must not insert a duplicate row (@Upsert
                            // with autoGenerate id=0 inserts each time).
                            enabled = !isSaving && saveResult !is SourceSaveResult.Saved
                                && credentialInputReady && name.isNotBlank() && host.isNotBlank() && validPort,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isSaving) stringResource(R.string.common_saving) else stringResource(R.string.common_save))
                        }
                    }

                    if (sourceId > 0L) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { showDeleteDialog = true },
                            enabled = !isSaving,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = stringResource(R.string.common_delete),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.source_delete_source))
                        }
                    }

                    AnimatedFormResult(testResult) { result ->
                        Spacer(Modifier.height(8.dp))
                        FormResultText(
                            message = sourceTestResultText(result),
                            isSuccess = result is SourceTestResult.Connected
                        )
                    }
                    AnimatedFormResult(saveResult) { result ->
                        Spacer(Modifier.height(4.dp))
                        FormResultText(
                            message = sourceSaveResultText(result),
                            isSuccess = when (result) {
                                is SourceSaveResult.Saved, is SourceSaveResult.Deleted -> true
                                is SourceSaveResult.BlockedByRelations,
                                is SourceSaveResult.SaveFailed,
                                is SourceSaveResult.DeleteFailed -> false
                            }
                        )
                    }
                }
        }
    }

    if (showDeleteDialog) {
        GlassAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.source_delete_confirm_title)) },
            text = { Text(stringResource(R.string.source_delete_confirm_text)) },
            confirmButton = {
                TextButton(enabled = !isSaving, onClick = {
                    viewModel.deleteSource()
                    showDeleteDialog = false
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    LaunchedEffect(saveResult) {
        // F09: 仅保存成功返回列表（类型驱动；与原字符串匹配行为等价）。
        if (saveResult is SourceSaveResult.Saved) {
            onNavigateToSourceList()
        }
    }
}

/**
 * F09: 类型化结果 → 展示文案。只复用既有 string 资源；错误细节按 F02 模式用
 * 结构化码经共享的 [syncErrorMessage] 码→资源映射重建（不重写 mapper）。
 * 文案不含主机名：[syncErrorMessage] 不格式化 host（凭证不泄漏）。
 */
@Composable
private fun sourceTestResultText(result: SourceTestResult): String = when (result) {
    is SourceTestResult.Connected -> stringResource(R.string.source_connect_success)
    is SourceTestResult.TestFailed -> stringResource(
        R.string.source_connect_failed,
        resolvedSyncErrorText(result.code, SyncOperation.CONNECT)
    )
}

@Composable
private fun sourceSaveResultText(result: SourceSaveResult): String = when (result) {
    is SourceSaveResult.Saved -> stringResource(R.string.source_save_success)
    is SourceSaveResult.Deleted -> stringResource(R.string.source_delete_success)
    is SourceSaveResult.BlockedByRelations ->
        stringResource(R.string.source_has_relations, result.relationCount)
    is SourceSaveResult.SaveFailed -> stringResource(
        R.string.source_save_failed,
        resolvedSyncErrorText(result.code, SyncOperation.DOWNLOAD)
    )
    is SourceSaveResult.DeleteFailed -> stringResource(
        R.string.source_delete_failed,
        resolvedSyncErrorText(result.code, SyncOperation.DELETE)
    )
}

@Composable
private fun resolvedSyncErrorText(code: SyncErrorCode, operation: SyncOperation): String =
    syncErrorMessage(SyncException(code, operation), LocalContext.current)

/**
 * 已信任 SSH 主机指纹卡片：文本由本页拼装，容器是无业务类型的 [DetailCard]。
 */
@Composable
private fun HostFingerprintCard(
    fingerprint: HostFingerprint, modifier: Modifier = Modifier, enabled: Boolean, onRetrust: () -> Unit
) {
    val acceptedAt = remember(fingerprint.acceptedAtEpochMs) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.getDefault())
            .format(Date(fingerprint.acceptedAtEpochMs))
    }
    DetailCard(modifier = modifier) {
        Text(
            stringResource(R.string.source_fingerprint_trusted, fingerprint.host, fingerprint.port),
            style = MaterialTheme.typography.labelLarge,
        )
        Text(
            stringResource(
                R.string.source_fingerprint_value,
                fingerprint.keyAlgo,
                groupSha256Fingerprint(fingerprint.sha256Fingerprint),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.source_fingerprint_accepted_at, acceptedAt),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.source_fingerprint_rotation),
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = onRetrust, enabled = enabled) { Text(stringResource(R.string.source_retrust_action)) }
    }
}
