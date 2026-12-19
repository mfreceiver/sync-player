package cn.vectory.syncplayer.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navOptions
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.browser.BrowserScreen
import cn.vectory.syncplayer.browser.BrowserViewModel
import cn.vectory.syncplayer.browser.RETURN_FOCUS_BUNDLE_KEY
import cn.vectory.syncplayer.browser.ReturnFocusTarget
import cn.vectory.syncplayer.browser.SearchScreen
import cn.vectory.syncplayer.browser.buildNeighborWindow
import cn.vectory.syncplayer.browser.consumeReturnFocus
import cn.vectory.syncplayer.browser.observeReturnFocusBundle
import cn.vectory.syncplayer.browser.toReturnFocusTarget
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.imageviewer.ImageViewerScreen
import cn.vectory.syncplayer.imageviewer.ImageViewerViewModel
import cn.vectory.syncplayer.player.PlayerScreen
import cn.vectory.syncplayer.player.PlayerViewModel
import cn.vectory.syncplayer.settings.DebugLogScreen
import cn.vectory.syncplayer.settings.GainAnalysisScreen
import cn.vectory.syncplayer.settings.MetadataRebuildScreen
import cn.vectory.syncplayer.settings.SettingsScreen
import cn.vectory.syncplayer.settings.SettingsViewModel
import cn.vectory.syncplayer.settings.StorageManagementScreen
import cn.vectory.syncplayer.settings.StorageManagementViewModel
import cn.vectory.syncplayer.settings.SyncRelationEditScreen
import cn.vectory.syncplayer.settings.SyncRelationListScreen
import cn.vectory.syncplayer.settings.SyncRelationListViewModel
import cn.vectory.syncplayer.settings.SyncSourceEditScreen
import cn.vectory.syncplayer.settings.SyncSourceListScreen
import cn.vectory.syncplayer.settings.SyncSourceListViewModel
import cn.vectory.syncplayer.sync.HostFingerprintViewModel
import cn.vectory.syncplayer.sync.SyncPreviewScreen
import cn.vectory.syncplayer.sync.SyncPreviewViewModel
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.state.SubscriptionState

@Composable
fun AppNavHost(
    navController: NavHostController = rememberNavController(),
    onBackgroundSyncRequested: () -> Unit = {},
) {
    // P3：队列快照协调层 —— 导航前完成快照写入；进程恢复时在目标 ViewModel
    // 构造之前异步回填内存队列。
    val queueNav: QueueNavigationCoordinator = hiltViewModel()

    NavHost(
        navController = navController,
        startDestination = Route.Browser.route,
        enterTransition = { fadeIn(tween(200)) },
        exitTransition = { fadeOut(tween(200)) },
        popEnterTransition = { fadeIn(tween(200)) },
        popExitTransition = { fadeOut(tween(200)) }
    ) {
        composable(
            route = Route.Browser.route,
            arguments = listOf(
                navArgument("folder") { type = NavType.StringType; defaultValue = "" }
            )
        ) { backStackEntry ->
            val folder = backStackEntry.arguments?.getString("folder") ?: ""
            val viewModel: BrowserViewModel = hiltViewModel()
            val pendingReturnFocusBundle by backStackEntry.savedStateHandle
                .observeReturnFocusBundle()
                .collectAsStateWithLifecycle()
            val pendingReturnFocus = remember(pendingReturnFocusBundle) {
                pendingReturnFocusBundle?.toReturnFocusTarget()
            }
            val onConsumeReturnFocus: (String) -> Unit = remember(backStackEntry, viewModel) {
                { expectedRequestId ->
                    if (backStackEntry.savedStateHandle.consumeReturnFocus(expectedRequestId)) {
                        viewModel.clearMediaLaunchSnapshot()
                    }
                }
            }
            val drawerNavOptions = navOptions {
                popUpTo(Route.Browser.route) { inclusive = false }
                launchSingleTop = true
            }
            BrowserScreen(
                viewModel = viewModel,
                currentFolder = folder,
                pendingReturnFocus = pendingReturnFocus,
                onConsumeReturnFocus = onConsumeReturnFocus,
                onNavigateToPlayer = { videoItemId, videoIds ->
                    val currentFolder = viewModel.currentFolder.value
                    // P3：SavedStateHandle 只写小 token；完整 id 列表经快照文件
                    // 持久化，且写入必须在导航发生前完成（onReady 延续里导航）。
                    queueNav.navigateToPlayer(videoItemId, videoIds) { token ->
                        navController.navigate(Route.Player.create(videoItemId, currentFolder, "browser")) {
                            launchSingleTop = true
                        }
                        navController.currentBackStackEntry?.savedStateHandle?.set(
                            QUEUE_VIDEO_TOKEN_KEY,
                            token,
                        )
                    }
                },
                onNavigateToImageViewer = { imageItemId, imageIds ->
                    val currentFolder = viewModel.currentFolder.value
                    queueNav.navigateToImageViewer(imageItemId, imageIds) { token ->
                        navController.navigate(Route.ImageViewer.create(imageItemId, currentFolder, "browser")) {
                            launchSingleTop = true
                        }
                        navController.currentBackStackEntry?.savedStateHandle?.set(
                            QUEUE_IMAGE_TOKEN_KEY,
                            token,
                        )
                    }
                },
                onNavigateToSearch = {
                    val currentFolder = viewModel.currentFolder.value
                    navController.navigate(Route.Search.create(currentFolder))
                },
                onNavigateToPlaybackSettings = {
                    navController.navigate(Route.Settings.route, drawerNavOptions)
                },
                onNavigateToSyncPreview = { relationId ->
                    navController.navigate(Route.SyncPreview.create(relationId, "download"))
                },
                onNavigateToCreateSyncSource = {
                    navController.navigate(Route.SyncSourceEdit.createNew())
                },
                onNavigateToCreateSyncRelation = {
                    navController.navigate(Route.SyncRelationEdit.createNew())
                }
            )
            // Captured once per back-stack entry: read inside composition it would re-evaluate
            // on every recomposition and silently drop the handler when the entry underneath
            // this destination changes.
            val cameFromSearch = remember(backStackEntry) {
                navController.previousBackStackEntry?.destination?.route == Route.Search.route
            }
            if (cameFromSearch) {
                val currentFolder by viewModel.currentFolder.collectAsStateWithLifecycle()
                val browseMode by viewModel.browseMode.collectAsStateWithLifecycle()
                BackHandler(enabled = currentFolder == folder && browseMode == BrowserViewModel.BrowseMode.DIRECTORY) {
                    navController.popBackStack()
                }
            }
        }

        composable(
            route = Route.Player.route,
            arguments = listOf(
                navArgument("videoItemId") { type = NavType.LongType },
                navArgument("returnFolder") { type = NavType.StringType; defaultValue = "" },
                navArgument("fromRoute") { type = NavType.StringType; defaultValue = "browser" }
            ),
            enterTransition = { fadeIn(tween(0)) },
            exitTransition = { fadeOut(tween(0)) },
            popEnterTransition = { fadeIn(tween(0)) },
            popExitTransition = { fadeOut(tween(0)) }
        ) { backStackEntry ->
            val videoItemId = backStackEntry.arguments?.getLong("videoItemId") ?: return@composable
            val fromRoute = backStackEntry.arguments?.getString("fromRoute") ?: "browser"
            val returnFolder = backStackEntry.arguments?.getString("returnFolder").orEmpty()
            val exitPlayer: (Long, List<Long>, VideoItemEntity?) -> Unit =
                remember(navController, backStackEntry, fromRoute, returnFolder) {
                    { mediaId, queueIds, exitItem ->
                        exitMediaToOrigin(
                            navController = navController,
                            entry = backStackEntry,
                            request = MediaExitRequest(
                                fromRoute = fromRoute,
                                mediaId = mediaId,
                                mediaKind = MediaKind.VIDEO,
                                expectedFolder = returnFolder,
                                queueIds = queueIds,
                                exitItem = exitItem,
                            ),
                        )
                    }
                }
            val queueReady by key(backStackEntry) {
                produceState(false) {
                    queueNav.restoreVideoQueue(backStackEntry.savedStateHandle, videoItemId)
                    value = true
                }
            }
            if (!queueReady) {
                BackHandler {
                    exitPlayer(videoItemId, emptyList(), null)
                }
                NavigationLoading()
                return@composable
            }
            val viewModel: PlayerViewModel = hiltViewModel()
            PlayerScreen(
                viewModel = viewModel,
                videoItemId = videoItemId,
                onExit = {
                    exitPlayer(
                        viewModel.currentExitMediaId(videoItemId),
                        viewModel.allVideoIds.value,
                        viewModel.currentExitMediaItem(),
                    )
                }
            )
        }

        composable(
            route = Route.ImageViewer.route,
            arguments = listOf(
                navArgument("imageItemId") { type = NavType.LongType },
                navArgument("returnFolder") { type = NavType.StringType; defaultValue = "" },
                navArgument("fromRoute") { type = NavType.StringType; defaultValue = "browser" }
            ),
            enterTransition = { fadeIn(tween(0)) },
            exitTransition = { fadeOut(tween(0)) },
            popEnterTransition = { fadeIn(tween(0)) },
            popExitTransition = { fadeOut(tween(0)) }
        ) { backStackEntry ->
            val imageItemId = backStackEntry.arguments?.getLong("imageItemId") ?: return@composable
            val fromRoute = backStackEntry.arguments?.getString("fromRoute") ?: "browser"
            val returnFolder = backStackEntry.arguments?.getString("returnFolder").orEmpty()
            val exitImageViewer: (Long, List<Long>, VideoItemEntity?) -> Unit =
                remember(navController, backStackEntry, fromRoute, returnFolder) {
                    { mediaId, queueIds, exitItem ->
                        exitMediaToOrigin(
                            navController = navController,
                            entry = backStackEntry,
                            request = MediaExitRequest(
                                fromRoute = fromRoute,
                                mediaId = mediaId,
                                mediaKind = MediaKind.IMAGE,
                                expectedFolder = returnFolder,
                                queueIds = queueIds,
                                exitItem = exitItem,
                            ),
                        )
                    }
                }
            val queueReady by key(backStackEntry) {
                produceState(false) {
                    queueNav.restoreImageQueue(backStackEntry.savedStateHandle, imageItemId)
                    value = true
                }
            }
            if (!queueReady) {
                BackHandler {
                    exitImageViewer(imageItemId, emptyList(), null)
                }
                NavigationLoading()
                return@composable
            }
            val viewModel: ImageViewerViewModel = hiltViewModel()
            ImageViewerScreen(
                viewModel = viewModel,
                imageItemId = imageItemId,
                onExit = {
                    exitImageViewer(
                        viewModel.currentExitMediaId(imageItemId),
                        viewModel.allImageIds.value,
                        viewModel.currentExitMediaItem(),
                    )
                }
            )
        }

        composable(
            route = Route.SyncSourceList.route
        ) {
            val viewModel: SyncSourceListViewModel = hiltViewModel()
            SubscriptionGate(viewModel.loadState.collectAsStateWithLifecycle().value, viewModel::retry) {
                SyncSourceListScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToEdit = { sourceId ->
                        navController.navigate(Route.SyncSourceEdit.create(sourceId))
                    },
                    onNavigateToCreate = {
                        navController.navigate(Route.SyncSourceEdit.createNew())
                    }
                )
            }
        }

        composable(
            route = Route.SyncSourceEdit.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.LongType; defaultValue = 0L }
            )
        ) {
            SyncSourceEditScreen(
                onNavigateBack = { navController.popBackStack() },
                // AND-057: pop only the edit screen — lands on the list when it is
                // present, or on the entry below (e.g. Browser onboarding path).
                // The previous inclusive pop skipped the list and silently no-oped
                // when the list was absent.
                onNavigateToSourceList = { navController.popBackStack() }
            )
        }

        composable(
            route = Route.SyncRelationList.route
        ) {
            val viewModel: SyncRelationListViewModel = hiltViewModel()
            SubscriptionGate(viewModel.loadState.collectAsStateWithLifecycle().value, viewModel::retry) {
                SyncRelationListScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToEdit = { relationId ->
                        navController.navigate(Route.SyncRelationEdit.create(relationId))
                    },
                    onNavigateToCreate = {
                        navController.navigate(Route.SyncRelationEdit.createNew())
                    },
                    onNavigateToSyncPreview = { relationId ->
                        navController.navigate(Route.SyncPreview.create(relationId, "download"))
                    }
                )
            }
        }

        composable(
            route = Route.SyncRelationEdit.route,
            arguments = listOf(
                navArgument("relationId") { type = NavType.LongType; defaultValue = 0L }
            )
        ) {
            SyncRelationEditScreen(
                onNavigateBack = { navController.popBackStack() },
                onNavigateToRelationList = { navController.popBackStack() }
            )
        }

        composable(
            route = Route.SyncPreview.route,
            arguments = listOf(
                navArgument("relationId") { type = NavType.LongType; defaultValue = 0L },
                navArgument("initialTab") { type = NavType.StringType; defaultValue = "download" }
            )
        ) {
            val viewModel: SyncPreviewViewModel = hiltViewModel()
            val fingerprintViewModel: HostFingerprintViewModel = hiltViewModel()
            val fingerprint by fingerprintViewModel.fingerprint.collectAsStateWithLifecycle()
            SyncPreviewScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onBackgroundSyncRequested = onBackgroundSyncRequested,
                onNavigateToRelation = { relationId, initialTab ->
                    navController.navigate(Route.SyncPreview.create(relationId, initialTab)) {
                        popUpTo(Route.SyncPreview.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                fingerprint = fingerprint,
            )
        }


        composable(
            route = Route.Search.route,
            arguments = listOf(
                navArgument("folder") { type = NavType.StringType; defaultValue = "" }
            )
        ) { backStackEntry ->
            val folder = backStackEntry.arguments?.getString("folder") ?: ""
            SearchScreen(
                initialFolder = folder,
                onNavigateToFolder = { folderPath ->
                    navController.navigate(Route.Browser.create(folderPath)) {
                        launchSingleTop = true
                    }
                },
                onNavigateToPlayer = { videoItemId, videoIds ->
                    // P3：同 Browser 入口 —— token + 快照文件替代完整 id CSV。
                    queueNav.navigateToPlayer(videoItemId, videoIds) { token ->
                        navController.navigate(Route.Player.create(videoItemId, "", "search")) {
                            launchSingleTop = true
                        }
                        navController.currentBackStackEntry?.savedStateHandle?.set(
                            QUEUE_VIDEO_TOKEN_KEY,
                            token,
                        )
                    }
                },
                onNavigateToImageViewer = { imageItemId, imageIds ->
                    queueNav.navigateToImageViewer(imageItemId, imageIds) { token ->
                        navController.navigate(Route.ImageViewer.create(imageItemId, "", "search")) {
                            launchSingleTop = true
                        }
                        navController.currentBackStackEntry?.savedStateHandle?.set(
                            QUEUE_IMAGE_TOKEN_KEY,
                            token,
                        )
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Route.Settings.route
        ) {
            val viewModel: SettingsViewModel = hiltViewModel()
            SettingsScreen(
                viewModel = viewModel,
                onNavigateBack = { navController.popBackStack() },
                onNavigateToMetadataRebuild = { navController.navigate(Route.MetadataRebuild.route) },
                onNavigateToGainAnalysis = { navController.navigate(Route.GainAnalysis.create()) },
                onNavigateToSyncSourceList = { navController.navigate(Route.SyncSourceList.route) },
                onNavigateToSyncRelationList = { navController.navigate(Route.SyncRelationList.route) },
                onNavigateToStorageManagement = { navController.navigate(Route.StorageManagement.route) },
                onNavigateToDebugLog = { navController.navigate(Route.DebugLog.route) },
                onNavigateToAbout = { navController.navigate(Route.About.route) }
            )
        }

        composable(
            route = Route.GainAnalysis.route,
            arguments = listOf(
                navArgument("relationId") { type = NavType.LongType; defaultValue = 0L }
            )
        ) {
            GainAnalysisScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(Route.MetadataRebuild.route) {
            MetadataRebuildScreen(onBack = { navController.popBackStack() })
        }

        composable(Route.StorageManagement.route) {
            val viewModel: StorageManagementViewModel = hiltViewModel()
            val registration by viewModel.registrationNotice.collectAsStateWithLifecycle()
            val snackbar = remember { SnackbarHostState() }
            val notice = stringResource(R.string.storage_registration_residual_notice)
            LaunchedEffect(registration) {
                val id = registration ?: return@LaunchedEffect
                snackbar.showSnackbar(notice, duration = SnackbarDuration.Long, withDismissAction = true)
                viewModel.clearRegistrationNotice(id)
            }
            Box(Modifier.fillMaxSize()) {
                StorageManagementScreen(
                    viewModel = viewModel,
                    onNavigateBack = { navController.popBackStack() }
                )
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
            }
        }

        composable(Route.DebugLog.route) {
            DebugLogScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Route.About.route) {
            cn.vectory.syncplayer.settings.AboutScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}


@Composable
private fun NavigationLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun SubscriptionGate(state: SubscriptionState<*>, onRetry: () -> Unit, content: @Composable () -> Unit) {
    when (state) {
        SubscriptionState.Loading -> NavigationLoading()
        SubscriptionState.Failed -> FullScreenError(stringResource(R.string.subscription_load_failed), onRetry = onRetry)
        is SubscriptionState.Ready -> content()
    }
}

internal data class MediaExitRequest(
    val fromRoute: String,
    val mediaId: Long,
    val mediaKind: MediaKind,
    val expectedFolder: String,
    val queueIds: List<Long> = emptyList(),
    val exitItem: VideoItemEntity? = null,
)

internal fun exitMediaToOrigin(
    navController: NavHostController,
    entry: NavBackStackEntry,
    request: MediaExitRequest,
): Boolean {
    if (navController.currentBackStackEntry != entry) return false
    if (request.fromRoute == "search") {
        navController.popBackStack(Route.Search.route, inclusive = false)
    } else {
        publishBrowserReturnFocus(navController, request)
        navController.popBackStack(Route.Browser.route, inclusive = false)
    }
    return true
}

private fun publishBrowserReturnFocus(
    navController: NavHostController,
    request: MediaExitRequest,
) {
    val browserEntry = try {
        navController.getBackStackEntry(Route.Browser.route)
    } catch (_: IllegalArgumentException) {
        return
    }
    val (leftNeighbors, rightNeighbors) = buildNeighborWindow(request.queueIds, request.mediaId)
    val matchingExitItem = request.exitItem?.takeIf { it.id == request.mediaId }
    browserEntry.savedStateHandle[RETURN_FOCUS_BUNDLE_KEY] = ReturnFocusTarget(
        mediaId = request.mediaId,
        mediaKind = request.mediaKind,
        expectedFolder = request.expectedFolder,
        leftNeighborIds = leftNeighbors,
        rightNeighborIds = rightNeighbors,
        fileName = matchingExitItem?.fileName,
        relativePath = matchingExitItem?.relativePath,
        fileSize = matchingExitItem?.fileSize,
        duration = matchingExitItem?.duration,
        dateTaken = matchingExitItem?.dateTaken,
    ).toBundle()
}