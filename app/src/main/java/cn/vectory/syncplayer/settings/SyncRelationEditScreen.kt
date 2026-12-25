package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.GlassScaffold
import cn.vectory.syncplayer.ui.glass.GlassAlertDialog
import cn.vectory.syncplayer.ui.glass.GlassDropdownMenu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import cn.vectory.syncplayer.ui.theme.LocalExtendedColors
import cn.vectory.syncplayer.sync.RemoteBrowseError
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.syncErrorMessage
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.FormResultText
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.components.rememberNavigatingBackState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle



@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncRelationEditScreen(
    onNavigateBack: () -> Unit,
    onNavigateToRelationList: () -> Unit = {},
    viewModel: SyncRelationEditViewModel = hiltViewModel()
) {
    val extendedColors = LocalExtendedColors.current
    val name by viewModel.name.collectAsStateWithLifecycle()
    val remotePathFocus = remember { FocusRequester() }
    val localBasePathFocus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var nameTouched by remember { mutableStateOf(false) }
    var remotePathTouched by remember { mutableStateOf(false) }
    var localBasePathTouched by remember { mutableStateOf(false) }
    val sources by viewModel.availableSources.collectAsStateWithLifecycle()
    val selectedSourceId by viewModel.selectedSourceId.collectAsStateWithLifecycle()
    val remotePath by viewModel.remotePath.collectAsStateWithLifecycle()
    val protocol = sources.find { it.id == selectedSourceId }?.protocol
    val invalidRemote = remember(protocol, remotePath) {
        protocol != null && normalizeRemotePath(remotePath, protocol) == null
    }
    val basePathIssue by viewModel.basePathIssue.collectAsStateWithLifecycle()
    val localBasePath by viewModel.localBasePath.collectAsStateWithLifecycle()
    val remoteDirs by viewModel.remoteDirectories.collectAsStateWithLifecycle()
    val currentRemotePath by viewModel.currentRemoteBrowsePath.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val browseError by viewModel.browseError.collectAsStateWithLifecycle()
    val isBrowsing by viewModel.isBrowsing.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTesting.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val saveResult by viewModel.saveResult.collectAsStateWithLifecycle()
    val loadState by viewModel.loadState.collectAsStateWithLifecycle()
    val credentialsRequired by viewModel.credentialsRequired.collectAsStateWithLifecycle()
    val canSelectRemotePath by viewModel.canSelectRemotePath.collectAsStateWithLifecycle()
    val hasUnsavedChanges by viewModel.hasUnsavedChanges.collectAsStateWithLifecycle()

    var showRemoteBrowser by remember { mutableStateOf(false) }
    var sourceExpanded by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    val navigatingBack = rememberNavigatingBackState()
    val closeRemoteBrowser = {
        viewModel.cancelRemoteBrowse()
        showRemoteBrowser = false
    }
    val requestBack = {
        when {
            showRemoteBrowser -> closeRemoteBrowser()
            showDeleteDialog -> showDeleteDialog = false
            sourceExpanded -> sourceExpanded = false
            hasUnsavedChanges -> showDiscardDialog = true
            else -> navigatingBack.navigateBack(onNavigateBack)
        }
    }
    BackHandler(enabled = !showRemoteBrowser && !showDeleteDialog && !showDiscardDialog && !sourceExpanded) {
        requestBack()
    }
    if (showDiscardDialog) {
        GlassAlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text(stringResource(R.string.relation_discard_title)) },
            text = { Text(stringResource(R.string.relation_discard_message)) },
            confirmButton = { TextButton(onClick = {
                showDiscardDialog = false
                navigatingBack.navigateBack(onNavigateBack)
            }) {
                Text(stringResource(R.string.relation_discard_confirm))
            } },
            dismissButton = { TextButton(onClick = { showDiscardDialog = false }) {
                Text(stringResource(R.string.relation_discard_cancel))
            } },
        )
    }

    GlassScaffold(
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0),
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
                title = { Text(if (viewModel.relationId > 0) stringResource(R.string.relation_edit) else stringResource(R.string.relation_new)) },
                navigationIcon = {
                    IconButton(onClick = requestBack, enabled = !navigatingBack.isNavigatingBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        if (loadState == RelationEditLoadState.FAILED) {
            FullScreenError(
                message = stringResource(R.string.relation_edit_load_failed),
                onRetry = { viewModel.retryLoad() },
                modifier = Modifier.padding(padding)
            )
            return@GlassScaffold
        }
        if (loadState == RelationEditLoadState.LOADING) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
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
            OutlinedTextField(
                value = name,
                enabled = !isSaving,
                onValueChange = { viewModel.setName(it) },
                label = { Text(stringResource(R.string.relation_friendly_name)) },
                placeholder = { Text(stringResource(R.string.relation_name_placeholder), color = extendedColors.placeholderGrey) },
                modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) nameTouched = true },
                isError = nameTouched && name.isBlank(),
                supportingText = {
                    if (nameTouched && name.isBlank()) Text(stringResource(R.string.settings_field_required))
                },
                keyboardActions = KeyboardActions(onNext = { remotePathFocus.requestFocus() }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                singleLine = true
            )

            ExposedDropdownMenuBox(
                expanded = sourceExpanded,
                onExpandedChange = { if (!isSaving) sourceExpanded = it }
            ) {
                OutlinedTextField(
                    enabled = !isSaving,
                    value = sources.find { it.id == selectedSourceId }?.name ?: stringResource(R.string.relation_select_source),
                    onValueChange = {},
                    label = { Text(stringResource(R.string.relation_source)) },
                    readOnly = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = !isSaving),
                    trailingIcon = {
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = stringResource(R.string.relation_expand))
                    }
                )
                GlassDropdownMenu(expanded = sourceExpanded, onDismissRequest = { sourceExpanded = false }) {
                    sources.forEach { source ->
                        DropdownMenuItem(
                            text = { Text("${source.name} (${source.protocol.name})") },
                            onClick = {
                                viewModel.selectSource(source.id)
                                sourceExpanded = false
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    enabled = !isSaving,
                    value = remotePath,
                    onValueChange = { viewModel.setRemotePath(it) },
                    label = { Text(stringResource(R.string.relation_remote_dir)) },
                    placeholder = { Text(stringResource(R.string.relation_remote_dir_placeholder), color = extendedColors.placeholderGrey) },
                    modifier = Modifier.weight(1f).focusRequester(remotePathFocus)
                        .onFocusChanged { if (it.isFocused) remotePathTouched = true },
                    isError = remotePathTouched && (remotePath.isBlank() || invalidRemote),
                    supportingText = {
                        if (remotePathTouched) {
                            when {
                                remotePath.isBlank() -> Text(stringResource(R.string.settings_field_required))
                                invalidRemote -> Text(stringResource(R.string.relation_invalid_remote_path))
                                else -> Unit
                            }
                        }
                    },
                    keyboardActions = KeyboardActions(onNext = { localBasePathFocus.requestFocus() }),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    singleLine = true
                )
                IconButton(enabled = !isSaving, onClick = {
                    showRemoteBrowser = true
                    viewModel.browseRemote()
                }) {
                    Icon(Icons.Filled.FolderOpen, contentDescription = stringResource(R.string.relation_browse))
                }
            }

            OutlinedTextField(
                enabled = !isSaving,
                value = localBasePath,
                onValueChange = { viewModel.setLocalBasePath(it) },
                label = { Text(stringResource(R.string.relation_local_base_dir)) },
                placeholder = { Text(stringResource(R.string.relation_local_dir_placeholder), color = extendedColors.placeholderGrey) },
                supportingText = {
                    val message = basePathIssue ?: if (localBasePathTouched && localBasePath.isBlank()) {
                        R.string.settings_field_required
                    } else {
                        R.string.relation_local_path_supporting
                    }
                    Text(stringResource(message))
                },
                modifier = Modifier.fillMaxWidth().focusRequester(localBasePathFocus)
                    .onFocusChanged { if (it.isFocused) localBasePathTouched = true },
                isError = basePathIssue != null || (localBasePathTouched && localBasePath.isBlank()),
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                singleLine = true
            )

            val storageInfo by viewModel.storageInfo.collectAsStateWithLifecycle()
            storageInfo?.let { info ->
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.relation_current_storage, info.typeLabel),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.relation_storage_path, info.pathLabel),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { viewModel.testRemotePath() },
                    enabled = !isSaving && !isTesting && selectedSourceId > 0L
                        && !invalidRemote && remotePath.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isTesting) stringResource(R.string.relation_testing) else stringResource(R.string.relation_test_remote))
                }
                Button(
                    onClick = { viewModel.save() },
                    // AND-057: same saved-gate as the source editor — repeat taps
                    // after a successful save must not insert duplicates.
                    enabled = !isSaving && saveResult !is RelationSaveResult.Saved
                            && name.isNotBlank() && selectedSourceId > 0L
                            && !invalidRemote && remotePath.isNotBlank() && localBasePath.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isSaving) stringResource(R.string.common_saving) else stringResource(R.string.common_save))
                }
            }

            if (viewModel.relationId > 0L) {
                OutlinedButton(
                    onClick = { showDeleteDialog = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.common_delete),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.common_delete))
                }
            }

            AnimatedFormResult(testResult) { result ->
                FormResultText(
                    message = relationTestResultText(result),
                    isSuccess = result is RelationTestResult.DirAccessible
                )
            }
            AnimatedFormResult(error.takeIf { basePathIssue == null }) {
                FormResultText(message = it, isSuccess = false)
            }
            AnimatedFormResult(saveResult) { result ->
                FormResultText(
                    message = relationSaveResultText(result),
                    isSuccess = result is RelationSaveResult.Saved || result is RelationSaveResult.Deleted
                )
            }
        }
    }

    LaunchedEffect(saveResult) {
        // F09: 仅保存成功返回列表（类型驱动；与原字符串匹配行为等价——删除成功不导航）。
        if (saveResult is RelationSaveResult.Saved) {
            onNavigateToRelationList()
        }
    }

    if (showDeleteDialog) {
        GlassAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.relation_delete_confirm_title)) },
            text = { Text(stringResource(R.string.relation_delete_confirm_text)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRelation()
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

    // Remote browser dialog
    if (showRemoteBrowser) {
        GlassAlertDialog(
            onDismissRequest = closeRemoteBrowser,
            title = { Text(stringResource(R.string.relation_browse_remote)) },
            text = {
                Column {
                    Text(stringResource(R.string.relation_current_path, currentRemotePath), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    if (currentRemotePath != "/") {
                        TextButton(enabled = !isBrowsing && !isTesting, onClick = { viewModel.navigateRemoteUp() }) {
                            Text(stringResource(R.string.relation_parent_dir))
                        }
                    }
                    if (credentialsRequired) {
                        FormResultText(stringResource(R.string.relation_credentials_recovery), isSuccess = false)
                    } else if (error != null) {
                        FormResultText(error!!, isSuccess = false)
                    } else if (isBrowsing) {
                        Box(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                            items(remoteDirs, key = { it.name }) { dir ->
                                TextButton(
                                    enabled = !isBrowsing && !isTesting && canSelectRemotePath,
                                    onClick = { viewModel.navigateRemoteInto(dir.name) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            Icons.Filled.Folder,
                                            contentDescription = null,
                                            tint = extendedColors.folderAmber,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(dir.name)
                                    }
                                }
                            }
                            if (remoteDirs.isEmpty() && canSelectRemotePath) {
                                item {
                                    Text(
                                        stringResource(R.string.relation_no_subdirs),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
                                    )
                                }
                            }
                            if (remoteDirs.isEmpty() && !canSelectRemotePath) {
                                item {
                                    FormResultText(
                                        stringResource(
                                            when (browseError) {
                                                RemoteBrowseError.HOST_KEY_MISMATCH ->
                                                    R.string.sync_error_host_key_mismatch
                                                RemoteBrowseError.PATH_NOT_FOUND ->
                                                    R.string.relation_remote_path_not_found
                                                RemoteBrowseError.TIMEOUT -> R.string.relation_remote_timeout
                                                else -> R.string.relation_remote_browse_failed
                                            }
                                        ), isSuccess = false
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = canSelectRemotePath && !isBrowsing && !isTesting, onClick = {
                    if (viewModel.selectRemotePath()) showRemoteBrowser = false
                }) {
                    Text(stringResource(R.string.relation_select_dir))
                }
            },
            dismissButton = {
                TextButton(onClick = closeRemoteBrowser) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }


 }

/**
 * F09: 类型化结果 → 展示文案。只复用既有 string 资源；错误细节按 F02 模式
 * （SyncRelationListScreen.syncOutcomeErrorText）用结构化码经共享的
 * [syncErrorMessage] 码→资源映射重建（不重写 mapper）。AccessFailed 的码分组
 * 镜像 classifyRemoteError 三分类；文案不含主机名（[syncErrorMessage] 不格式化 host）。
 */
@Composable
private fun relationTestResultText(result: RelationTestResult): String =
    when (result) {
        is RelationTestResult.CredentialsRequired -> stringResource(R.string.relation_credentials_recovery)
        is RelationTestResult.DirAccessible -> stringResource(R.string.relation_dir_accessible)
        is RelationTestResult.PreconditionFailed -> when (result.reason) {
            RelationTestResult.PreconditionFailed.Reason.NO_SOURCE ->
                stringResource(R.string.relation_select_source_first)
            RelationTestResult.PreconditionFailed.Reason.NO_PATH ->
                stringResource(R.string.relation_input_remote_first)
        }
        is RelationTestResult.AccessFailed -> when (result.code) {
            SyncErrorCode.PATH_NOT_FOUND -> stringResource(R.string.relation_dir_not_exist)
            SyncErrorCode.TIMEOUT,
            SyncErrorCode.UNKNOWN_HOST,
            SyncErrorCode.NETWORK_UNAVAILABLE -> stringResource(R.string.relation_timeout_check_network)
            else -> stringResource(
                R.string.relation_access_failed,
                syncErrorMessage(SyncException(result.code, SyncOperation.CONNECT), LocalContext.current)
            )
        }
    }

@Composable
private fun relationSaveResultText(result: RelationSaveResult): String = when (result) {
    is RelationSaveResult.Saved -> stringResource(R.string.relation_save_success)
    is RelationSaveResult.Deleted -> stringResource(R.string.relation_delete_success)
    is RelationSaveResult.DeleteFailed -> stringResource(R.string.relation_delete_failed)
}
