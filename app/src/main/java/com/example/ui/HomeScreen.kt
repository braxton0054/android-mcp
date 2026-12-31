package com.example.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Dangerous
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.EventAvailable
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.data.DeviceRegistration
import com.example.data.ToolCatalog
import com.example.data.ToolCategory
import com.example.data.ToolDescriptor
import com.example.data.UiState
import com.example.service.McpNotificationListenerService
import com.example.update.AppUpdater
import com.example.update.UpdateInfo
import com.example.update.UpdateUiState
import java.io.File

@Composable
fun HomeScreen(
    currentUserId: String,
    deviceState: UiState<DeviceRegistration?>,
    workerHealth: String?,
    activeKeysCount: Int,
    localDeviceStatus: Map<String, Any>?,
    allowedNotificationPackages: Set<String>,
    safFolderUris: Set<String>,
    updateState: UpdateUiState,
    isBusy: Boolean,
    onToggleAccess: (Boolean) -> Unit,
    onCheckForUpdate: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onUpdateInstallerLaunched: (UpdateInfo) -> Unit,
    onSaveWorkerUrl: (String) -> Unit,
    onPingHealth: (String) -> Unit,
    onToggleTool: (String, Boolean) -> Unit,
    onTestLocalStatus: () -> Unit,
    onDismissLocalStatus: () -> Unit,
    onStopEverything: () -> Unit,
    onAddAllowedApp: (String) -> Unit,
    onRemoveAllowedApp: (String) -> Unit,
    onAddSafFolder: (String) -> Unit,
    onRemoveSafFolder: (String) -> Unit,
    onCopiedNotice: (String) -> Unit,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    val device = (deviceState as? UiState.Success)?.data
    val accessEnabled = device?.accessEnabled == true
    val storedWorkerUrl = device?.workerUrl.orEmpty()
    val fcmReady = !device?.fcmToken.isNullOrBlank()
    val enabledToolsCount = ToolCatalog.allTools.count { device?.toolSwitches?.get(it.name) == true }
    val pendingUpdateInfo = when (updateState) {
        is UpdateUiState.Available -> updateState.info
        is UpdateUiState.Downloading -> updateState.info
        is UpdateUiState.ReadyToInstall -> updateState.info
        else -> null
    }

    var urlDraft by remember(storedWorkerUrl) { mutableStateOf(storedWorkerUrl) }
    var showNotifRationale by remember { mutableStateOf(false) }
    var showStopEverythingDialog by remember { mutableStateOf(false) }
    var pendingPermissionTool by remember { mutableStateOf<ToolDescriptor?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            onToggleAccess(true)
        } else {
            onCopiedNotice("Notification permission is needed to show the running indicator.")
        }
    }

    val toolPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val tool = pendingPermissionTool
        pendingPermissionTool = null
        if (tool != null) {
            val granted = if (tool.name == ToolCatalog.GET_LOCATION) {
                results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                    hasToolPermissions(context, tool)
            } else {
                tool.requiredPermissions.all { perm ->
                    results[perm] == true ||
                        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
                }
            }
            if (granted) {
                onToggleTool(tool.name, true)
            } else {
                onCopiedNotice("Permission denied — ${tool.displayName} stayed off.")
            }
        }
    }

    var pendingUpdateApk by remember { mutableStateOf<File?>(null) }
    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        val apk = pendingUpdateApk
        pendingUpdateApk = null
        if (apk != null && AppUpdater.canInstallPackages(context)) {
            if (!AppUpdater.installApk(context, apk)) {
                onCopiedNotice("Could not open the installer.")
            }
        } else if (apk != null) {
            onCopiedNotice("Allow install unknown apps, then tap Update again.")
        }
    }

    LaunchedEffect(updateState) {
        val ready = updateState as? UpdateUiState.ReadyToInstall ?: return@LaunchedEffect
        if (AppUpdater.canInstallPackages(context)) {
            if (!AppUpdater.installApk(context, ready.apkFile)) {
                onCopiedNotice("Could not open the installer.")
            }
        } else {
            pendingUpdateApk = ready.apkFile
            try {
                unknownSourcesLauncher.launch(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    )
                )
            } catch (_: Exception) {
                onCopiedNotice("Allow install unknown apps in Settings, then tap Update again.")
            }
        }
        onUpdateInstallerLaunched(ready.info)
    }

    LaunchedEffect(storedWorkerUrl) {
        if (urlDraft.isBlank() && storedWorkerUrl.isNotBlank()) {
            urlDraft = storedWorkerUrl
        }
    }

    val heroAccent by animateColorAsState(
        targetValue = if (accessEnabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
        label = "hero_accent",
    )

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Connection status hero card with integrated metrics
            item {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.2.dp, heroAccent.copy(alpha = if (accessEnabled) 0.65f else 0.4f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.linearGradient(
                                    colors = if (accessEnabled) {
                                        listOf(
                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                                            MaterialTheme.colorScheme.surface,
                                        )
                                    } else {
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f),
                                            MaterialTheme.colorScheme.surface,
                                        )
                                    }
                                )
                            )
                            .padding(18.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (accessEnabled) MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f)
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.PowerSettingsNew,
                                        contentDescription = null,
                                        tint = if (accessEnabled) MaterialTheme.colorScheme.secondary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Column {
                                    Text(
                                        text = stringResource(
                                            if (accessEnabled) R.string.access_on else R.string.access_off
                                        ),
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = stringResource(
                                            if (accessEnabled) R.string.access_on_desc else R.string.access_off_desc
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = accessEnabled,
                                enabled = !isBusy && device != null,
                                onCheckedChange = { turnOn ->
                                    if (!turnOn) {
                                        onToggleAccess(false)
                                    } else if (
                                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        showNotifRationale = true
                                    } else {
                                        onToggleAccess(true)
                                    }
                                },
                                modifier = Modifier.testTag("agent_access_switch"),
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            InlineMetric("Active keys", activeKeysCount.toString(), MaterialTheme.colorScheme.primary)
                            InlineMetric("Tools on", "$enabledToolsCount / ${ToolCatalog.allTools.size}", MaterialTheme.colorScheme.secondary)
                            InlineMetric("Push", if (fcmReady) "Ready" else "Pending", if (fcmReady) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary)
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector = if (batteryUnrestricted) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryAlert,
                                    contentDescription = null,
                                    tint = if (batteryUnrestricted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = if (batteryUnrestricted) {
                                        "Always running • Battery unrestricted"
                                    } else {
                                        "Battery optimization may pause service"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (batteryUnrestricted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary,
                                )
                            }
                            if (!batteryUnrestricted) {
                                TextButton(
                                    onClick = { openBatterySettings(context) },
                                    modifier = Modifier.testTag("battery_settings_button"),
                                ) {
                                    Text("Fix")
                                }
                            }
                        }
                    }
                }
            }

            // App update card (shown only when a newer build is available)
            if (pendingUpdateInfo != null) {
                item {
                    val downloading = updateState as? UpdateUiState.Downloading
                    val versionLabel = pendingUpdateInfo.versionName.ifBlank {
                        pendingUpdateInfo.versionCode.toString()
                    }
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Download,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Update available",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = if (downloading != null) {
                                            "Downloading v$versionLabel…"
                                        } else {
                                            "Version $versionLabel is ready to install."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            when (updateState) {
                                is UpdateUiState.Downloading -> {
                                    val progress = updateState.progress
                                    if (progress != null) {
                                        LinearProgressIndicator(
                                            progress = { progress / 100f },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = "$progress%",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                }

                                is UpdateUiState.ReadyToInstall -> {
                                    Text(
                                        text = "Opening installer…",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                else -> {
                                    Button(
                                        onClick = onDownloadUpdate,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("update_download_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Download,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Update now")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Compact Server card
            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.section_server),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedTextField(
                            value = urlDraft,
                            onValueChange = { urlDraft = it },
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.server_url_hint),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            textStyle = MaterialTheme.typography.labelMedium,
                            singleLine = true,
                            trailingIcon = {
                                IconButton(
                                    onClick = {
                                        val fullUrl = urlDraft.trim().trimEnd('/').let {
                                            if (it.isBlank()) "" else "$it/mcp"
                                        }
                                        if (fullUrl.isNotBlank()) {
                                            copyToClipboard(context, "MCP URL", fullUrl)
                                            onCopiedNotice(context.getString(R.string.server_url_copied))
                                        }
                                    },
                                    enabled = urlDraft.isNotBlank(),
                                    modifier = Modifier.testTag("copy_server_url_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.ContentCopy,
                                        contentDescription = stringResource(R.string.server_url_copy),
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("server_url_input"),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Button(
                                onClick = { onSaveWorkerUrl(urlDraft) },
                                enabled = !isBusy && device != null,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("save_server_url_button"),
                            ) {
                                Text(stringResource(R.string.server_url_save))
                            }
                            OutlinedButton(
                                onClick = { onPingHealth(urlDraft) },
                                enabled = !isBusy && urlDraft.isNotBlank(),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("ping_health_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.NetworkCheck,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.server_url_test))
                            }
                        }

                        if (!workerHealth.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = workerHealth,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (workerHealth.startsWith("Online")) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Grouped Tool Categories
            ToolCategory.entries.forEach { category ->
                val toolsInCategory = ToolCatalog.byCategory(category)
                val onCount = toolsInCategory.count { device?.toolSwitches?.get(it.name) == true }

                item(key = "cat_${category.name}") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeading(
                            title = category.title,
                            subtitle = category.subtitle,
                            trailing = {
                                StatusBadge(
                                    label = "$onCount / ${toolsInCategory.size}",
                                    containerColor = if (onCount > 0) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = if (onCount > 0) MaterialTheme.colorScheme.secondary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    showDot = onCount > 0,
                                )
                            },
                        )

                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column {
                                toolsInCategory.forEachIndexed { index, tool ->
                                    val enabled = device?.toolSwitches?.get(tool.name) == true
                                    val permGranted = hasToolPermissions(context, tool)
                                    val listenerMissing = tool.requiresNotificationListener &&
                                        !McpNotificationListenerService.isEnabled(context)

                                    ToolRowItem(
                                        tool = tool,
                                        enabled = enabled,
                                        switchAvailable = device != null,
                                        missingAccess = listenerMissing || (tool.requiredPermissions.isNotEmpty() && !permGranted),
                                        onToggle = { turnOn ->
                                            if (!turnOn) {
                                                onToggleTool(tool.name, false)
                                            } else if (listenerMissing || (tool.requiredPermissions.isNotEmpty() && !permGranted)) {
                                                pendingPermissionTool = tool
                                            } else {
                                                onToggleTool(tool.name, true)
                                            }
                                        },
                                        onTestLocal = if (tool.name == ToolCatalog.DEVICE_STATUS) onTestLocalStatus else null,
                                    )
                                    if (index < toolsInCategory.lastIndex) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                        )
                                    }
                                }
                            }
                        }

                        if (category == ToolCategory.DEVICE) {
                            NotificationAllowListCard(
                                allowedPackages = allowedNotificationPackages,
                                onAddPackage = onAddAllowedApp,
                                onRemovePackage = onRemoveAllowedApp,
                            )
                        }

                        if (category == ToolCategory.FILES) {
                            SafFoldersCard(
                                folderUris = safFolderUris,
                                onAddFolder = onAddSafFolder,
                                onRemoveFolder = onRemoveSafFolder,
                                onNotice = onCopiedNotice,
                            )
                        }
                    }
                }
            }

            // Emergency stop button (clean, unobtrusive)
            item {
                OutlinedButton(
                    onClick = { showStopEverythingDialog = true },
                    enabled = !isBusy && device != null,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("stop_everything_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Dangerous,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.stop_everything_button))
                }
            }

            // App version + update check
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "App version",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        when (updateState) {
                            is UpdateUiState.Checking,
                            is UpdateUiState.Downloading -> {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            }

                            is UpdateUiState.Failed -> {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = updateState.message,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    TextButton(onClick = onCheckForUpdate) {
                                        Text("Retry")
                                    }
                                }
                            }

                            else -> {
                                val label = when (updateState) {
                                    is UpdateUiState.UpToDate -> "Up to date"
                                    is UpdateUiState.Available -> "Update available"
                                    else -> "Check for updates"
                                }
                                OutlinedButton(
                                    onClick = {
                                        if (updateState is UpdateUiState.Available) {
                                            onDownloadUpdate()
                                        } else {
                                            onCheckForUpdate()
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .height(40.dp)
                                        .testTag("check_update_button"),
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Subtle account ID footer
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Account ID (internal only, not used in MCP headers)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = currentUserId,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = {
                                copyToClipboard(context, "Account ID", currentUserId)
                                onCopiedNotice("Account ID copied")
                            },
                            modifier = Modifier.testTag("copy_owner_uid_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = "Copy account ID",
                            )
                        }
                    }
                }
            }
        }
    }

    if (showNotifRationale) {
        AlertDialog(
            onDismissRequest = { showNotifRationale = false },
            title = { Text(stringResource(R.string.permission_notif_title)) },
            text = { Text(stringResource(R.string.permission_notif_rationale)) },
            confirmButton = {
                Button(
                    onClick = {
                        showNotifRationale = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    modifier = Modifier.testTag("grant_notif_permission_button"),
                ) {
                    Text(stringResource(R.string.permission_grant))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNotifRationale = false }) {
                    Text(stringResource(R.string.permission_cancel))
                }
            },
        )
    }

    if (localDeviceStatus != null) {
        AlertDialog(
            onDismissRequest = onDismissLocalStatus,
            icon = {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                )
            },
            title = { Text("Device status") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    localDeviceStatus.forEach { (k, v) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = k,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = v.toString(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismissLocalStatus) {
                    Text("Close")
                }
            },
        )
    }

    if (showStopEverythingDialog) {
        AlertDialog(
            onDismissRequest = { showStopEverythingDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.Dangerous,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(stringResource(R.string.stop_everything_confirm_title)) },
            text = { Text(stringResource(R.string.stop_everything_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showStopEverythingDialog = false
                        onStopEverything()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.testTag("confirm_stop_everything_button"),
                ) {
                    Text("Stop all")
                }
            },
            dismissButton = {
                TextButton(onClick = { showStopEverythingDialog = false }) {
                    Text(stringResource(R.string.permission_cancel))
                }
            },
        )
    }

    val toolPendingPerm = pendingPermissionTool
    if (toolPendingPerm != null) {
        val titleRes = toolPendingPerm.permissionTitleRes ?: R.string.permission_notif_title
        val rationaleRes = toolPendingPerm.permissionRationaleRes ?: R.string.permission_notif_rationale
        AlertDialog(
            onDismissRequest = { pendingPermissionTool = null },
            title = { Text(stringResource(titleRes)) },
            text = { Text(stringResource(rationaleRes)) },
            confirmButton = {
                Button(
                    onClick = {
                        if (toolPendingPerm.requiresNotificationListener) {
                            pendingPermissionTool = null
                            McpNotificationListenerService.openSettings(context)
                        } else {
                            toolPermissionLauncher.launch(toolPendingPerm.requiredPermissions.toTypedArray())
                        }
                    },
                    modifier = Modifier.testTag("grant_tool_permission_button"),
                ) {
                    Text(
                        stringResource(
                            if (toolPendingPerm.requiresNotificationListener) R.string.notif_allowlist_open_settings
                            else R.string.permission_grant
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPermissionTool = null }) {
                    Text(stringResource(R.string.permission_cancel))
                }
            },
        )
    }
}

@Composable
private fun InlineMetric(
    label: String,
    value: String,
    accent: androidx.compose.ui.graphics.Color,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = accent,
        )
    }
}

@Composable
private fun ToolRowItem(
    tool: ToolDescriptor,
    enabled: Boolean,
    switchAvailable: Boolean,
    missingAccess: Boolean,
    onToggle: (Boolean) -> Unit,
    onTestLocal: (() -> Unit)? = null,
) {
    val icon = when (tool.name) {
        ToolCatalog.SEARCH_CONTACTS, ToolCatalog.GET_CONTACT -> Icons.Outlined.Contacts
        ToolCatalog.LIST_CALENDAR_EVENTS -> Icons.Outlined.CalendarMonth
        ToolCatalog.CREATE_CALENDAR_EVENT -> Icons.Outlined.EventAvailable
        ToolCatalog.GET_LOCATION -> Icons.Outlined.LocationOn
        ToolCatalog.COMPOSE_SMS,
        ToolCatalog.LIST_SMS_THREADS,
        ToolCatalog.READ_SMS,
        ToolCatalog.SEARCH_SMS,
        ToolCatalog.SEND_SMS -> Icons.Outlined.Sms
        ToolCatalog.LIST_APP_NOTIFICATIONS,
        ToolCatalog.LIST_NOTIFICATIONS,
        ToolCatalog.SEARCH_NOTIFICATIONS -> Icons.Outlined.NotificationsActive
        ToolCatalog.LIST_CALL_LOG -> Icons.Outlined.History
        ToolCatalog.MAKE_CALL -> Icons.Outlined.Call
        ToolCatalog.LIST_FILES -> Icons.Outlined.Folder
        ToolCatalog.SEARCH_FILES -> Icons.Outlined.FolderOpen
        ToolCatalog.READ_FILE_CHUNK -> Icons.Outlined.Download
        ToolCatalog.WRITE_FILE_CHUNK -> Icons.Outlined.UploadFile
        ToolCatalog.DELETE_FILE -> Icons.Outlined.DeleteOutline
        ToolCatalog.LIST_CAMERAS -> Icons.Outlined.Cameraswitch
        ToolCatalog.TAKE_PHOTO -> Icons.Outlined.CameraAlt
        else -> Icons.Outlined.Memory
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (enabled) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(19.dp),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = tool.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (missingAccess) {
                    StatusBadge(
                        label = "Permission",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.tertiary,
                        showDot = false,
                    )
                }
            }
            Text(
                text = tool.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onTestLocal != null) {
                TextButton(
                    onClick = onTestLocal,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("test_device_status_button"),
                ) {
                    Text(
                        text = stringResource(R.string.tool_test_local),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = enabled,
            enabled = switchAvailable,
            onCheckedChange = onToggle,
            modifier = Modifier.testTag("tool_switch_${tool.name}"),
        )
    }
}

private fun hasToolPermissions(context: Context, tool: ToolDescriptor): Boolean {
    if (tool.requiredPermissions.isEmpty()) return true
    if (tool.name == ToolCatalog.GET_LOCATION) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
    return tool.requiredPermissions.all { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }
}

fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(PowerManager::class.java) ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openBatterySettings(context: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", context.packageName, null)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
    }
}
