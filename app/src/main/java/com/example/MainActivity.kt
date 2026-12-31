package com.example

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.signOut
import com.example.data.McpRepository
import com.example.data.PreferencesStore
import com.example.data.UiState
import com.example.data.WorkerApiClient
import com.example.service.McpAgentService
import com.example.ui.ActivityLogScreen
import com.example.ui.AuthScreen
import com.example.ui.HomeScreen
import com.example.ui.KeysScreen
import com.example.ui.PhoneMcpViewModel
import com.example.ui.theme.PhoneMcpTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch

private enum class AppTab(
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
) {
    HOME(R.string.nav_home, Icons.Filled.Router, Icons.Outlined.Router, "nav_home"),
    KEYS(R.string.nav_keys, Icons.Filled.Key, Icons.Outlined.Key, "nav_keys"),
    ACTIVITY(R.string.nav_activity, Icons.Filled.History, Icons.Outlined.History, "nav_activity"),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        setContent {
            PhoneMcpTheme(darkTheme = false) {
                PhoneMcpRoot()
            }
        }
    }
}

@Composable
private fun PhoneMcpRoot() {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose {
            Firebase.auth.removeAuthStateListener(listener)
        }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = { currentUser = Firebase.auth.currentUser })
    } else {
        key(user.uid) {
            AuthenticatedShell(
                currentUserId = user.uid,
                userEmail = user.email.orEmpty(),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AuthenticatedShell(
    currentUserId: String,
    userEmail: String,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    val viewModel: PhoneMcpViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                PhoneMcpViewModel(
                    repository = McpRepository(db),
                    prefs = PreferencesStore(app),
                    workerClient = WorkerApiClient(),
                    currentUserId = currentUserId,
                    appContext = app,
                )
            }
        },
    )

    val deviceState by viewModel.deviceState.collectAsStateWithLifecycle()
    val keysState by viewModel.keysState.collectAsStateWithLifecycle()
    val logsState by viewModel.logsState.collectAsStateWithLifecycle()
    val workerHealth by viewModel.workerHealth.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()
    val newlyCreatedKey by viewModel.newlyCreatedKey.collectAsStateWithLifecycle()
    val localDeviceStatus by viewModel.localDeviceStatus.collectAsStateWithLifecycle()
    val allowedNotificationPackages by viewModel.allowedNotificationPackages.collectAsStateWithLifecycle()
    val safFolderUris by viewModel.safFolderUris.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()

    var currentTab by rememberSaveable { mutableStateOf(AppTab.HOME) }

    BackHandler(enabled = currentTab != AppTab.HOME) {
        currentTab = AppTab.HOME
    }

    LaunchedEffect(toastMessage) {
        val msg = toastMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeToast()
    }

    val workerUrl = (deviceState as? UiState.Success)?.data?.workerUrl.orEmpty()
    val activeKeysCount = (keysState as? UiState.Success)?.data?.count {
        !it.revoked && (it.expiresAt?.toDate()?.time ?: Long.MAX_VALUE) > System.currentTimeMillis()
    } ?: 0

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 700.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
                    AppTab.entries.forEach { tab ->
                        val selected = currentTab == tab
                        NavigationRailItem(
                            selected = selected,
                            onClick = { currentTab = tab },
                            icon = {
                                Icon(
                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = stringResource(tab.labelRes),
                                )
                            },
                            label = { Text(stringResource(tab.labelRes)) },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                            modifier = Modifier.testTag(tab.testTag),
                        )
                    }
                }
            }

            Scaffold(
                modifier = Modifier.weight(1f),
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                        ),
                        title = {
                            Column {
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                if (userEmail.isNotBlank()) {
                                    Text(
                                        text = userEmail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = {
                                    McpAgentService.stop(context)
                                    signOut(credentialManager, scope)
                                },
                                modifier = Modifier.testTag("sign_out_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.Logout,
                                    contentDescription = stringResource(R.string.sign_out),
                                )
                            }
                        },
                    )
                },
                bottomBar = {
                    if (!useRail) {
                        NavigationBar(
                            windowInsets = WindowInsets.navigationBars,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        ) {
                            AppTab.entries.forEach { tab ->
                                val selected = currentTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { currentTab = tab },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = stringResource(tab.labelRes),
                                        )
                                    },
                                    label = { Text(stringResource(tab.labelRes)) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ),
                                    modifier = Modifier.testTag(tab.testTag),
                                )
                            }
                        }
                    }
                },
            ) { innerPadding ->
                val showNotice: (String) -> Unit = { msg ->
                    scope.launch { snackbarHostState.showSnackbar(msg) }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    when (currentTab) {
                        AppTab.HOME -> HomeScreen(
                            currentUserId = currentUserId,
                            deviceState = deviceState,
                            workerHealth = workerHealth,
                            activeKeysCount = activeKeysCount,
                            localDeviceStatus = localDeviceStatus,
                            allowedNotificationPackages = allowedNotificationPackages,
                            safFolderUris = safFolderUris,
                            updateState = updateState,
                            isBusy = isBusy,
                            onToggleAccess = viewModel::setAccessEnabled,
                            onCheckForUpdate = viewModel::checkForUpdate,
                            onDownloadUpdate = viewModel::downloadUpdate,
                            onUpdateInstallerLaunched = viewModel::onUpdateInstallerLaunched,
                            onSaveWorkerUrl = viewModel::saveWorkerUrl,
                            onPingHealth = viewModel::pingWorkerHealth,
                            onToggleTool = viewModel::setToolEnabled,
                            onTestLocalStatus = viewModel::runLocalDeviceStatusCheck,
                            onDismissLocalStatus = viewModel::dismissLocalDeviceStatus,
                            onStopEverything = { viewModel.stopEverything(workerUrl) },
                            onAddAllowedApp = viewModel::addAllowedNotificationApp,
                            onRemoveAllowedApp = viewModel::removeAllowedNotificationApp,
                            onAddSafFolder = viewModel::addSafFolder,
                            onRemoveSafFolder = viewModel::removeSafFolder,
                            onCopiedNotice = showNotice,
                            contentPadding = innerPadding,
                        )

                        AppTab.KEYS -> KeysScreen(
                            workerUrl = workerUrl,
                            keysState = keysState,
                            newlyCreatedKey = newlyCreatedKey,
                            isBusy = isBusy,
                            onCreateKey = { name, tools, days ->
                                viewModel.createKey(workerUrl, name, tools, days)
                            },
                            onRevokeKey = { key -> viewModel.revokeKey(workerUrl, key) },
                            onDismissNewKey = viewModel::dismissNewlyCreatedKey,
                            onNotice = showNotice,
                            contentPadding = innerPadding,
                        )

                        AppTab.ACTIVITY -> ActivityLogScreen(
                            logsState = logsState,
                            onClearLogs = viewModel::clearActivityLogs,
                            contentPadding = innerPadding,
                        )
                    }
                }
            }
        }
    }
}
