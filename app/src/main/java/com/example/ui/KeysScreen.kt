package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ApiKeyRecord
import com.example.data.CreatedKeyResult
import com.example.data.IsoTime
import com.example.data.ToolCatalog
import com.example.data.UiState

@Composable
fun KeysScreen(
    workerUrl: String,
    keysState: UiState<List<ApiKeyRecord>>,
    newlyCreatedKey: CreatedKeyResult?,
    isBusy: Boolean,
    onCreateKey: (name: String, tools: List<String>, expiresInDays: Int) -> Unit,
    onRevokeKey: (ApiKeyRecord) -> Unit,
    onDismissNewKey: () -> Unit,
    onNotice: (String) -> Unit,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingRevoke by remember { mutableStateOf<ApiKeyRecord?>(null) }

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
                bottom = contentPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                SectionHeading(
                    title = stringResource(R.string.section_keys),
                    subtitle = stringResource(R.string.keys_subtitle),
                    trailing = {
                        Button(
                            onClick = { showCreateDialog = true },
                            enabled = !isBusy,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("create_key_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.keys_create))
                        }
                    },
                )
            }

            if (workerUrl.isBlank()) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.server_url_missing),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }

            when (keysState) {
                UiState.Loading -> {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                }

                is UiState.Error -> {
                    item {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = keysState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }
                }

                is UiState.Success -> {
                    val keys = keysState.data
                    if (keys.isEmpty()) {
                        item {
                            EmptyStateCard(
                                icon = Icons.Outlined.Key,
                                title = stringResource(R.string.keys_empty_title),
                                description = stringResource(R.string.keys_empty_desc),
                            )
                        }
                    } else {
                        items(keys, key = { it.id }) { key ->
                            KeyCard(
                                keyRecord = key,
                                isBusy = isBusy,
                                onRevokeClick = { pendingRevoke = key },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateKeyDialog(
            isBusy = isBusy,
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, tools, days ->
                showCreateDialog = false
                onCreateKey(name, tools, days)
            },
        )
    }

    if (pendingRevoke != null) {
        val target = pendingRevoke!!
        AlertDialog(
            onDismissRequest = { pendingRevoke = null },
            title = { Text("Revoke '${target.name}'?") },
            text = { Text("Revoking is permanent. Any agent using prefix ${target.keyPrefix}… will be blocked immediately.") },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRevoke = null
                        onRevokeKey(target)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_revoke_key_button"),
                ) {
                    Text(stringResource(R.string.keys_revoke))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRevoke = null }) {
                    Text(stringResource(R.string.permission_cancel))
                }
            },
        )
    }

    if (newlyCreatedKey != null) {
        AlertDialog(
            onDismissRequest = onDismissNewKey,
            title = { Text(stringResource(R.string.keys_one_time_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.keys_one_time_warning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = newlyCreatedKey.rawApiKey,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            copyToClipboard(context, "Phone MCP Key", newlyCreatedKey.rawApiKey)
                            onNotice("API key copied")
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("copy_new_key_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.keys_copy_key))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onDismissNewKey,
                    modifier = Modifier.testTag("dismiss_new_key_button"),
                ) {
                    Text(stringResource(R.string.keys_done))
                }
            },
        )
    }
}

@Composable
private fun KeyCard(
    keyRecord: ApiKeyRecord,
    isBusy: Boolean,
    onRevokeClick: () -> Unit,
) {
    val expired = (keyRecord.expiresAt?.toDate()?.time ?: Long.MAX_VALUE) <= System.currentTimeMillis()
    val statusLabel = when {
        keyRecord.revoked -> stringResource(R.string.keys_revoked)
        expired -> stringResource(R.string.keys_expired)
        else -> stringResource(R.string.keys_active)
    }
    val statusBg = when {
        keyRecord.revoked -> MaterialTheme.colorScheme.errorContainer
        expired -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val statusFg = when {
        keyRecord.revoked -> MaterialTheme.colorScheme.error
        expired -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.secondary
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = keyRecord.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${keyRecord.keyPrefix}••••••••",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                StatusBadge(label = statusLabel, containerColor = statusBg, contentColor = statusFg)
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Tools: ${keyRecord.allowedTools.joinToString(", ").ifBlank { "none" }}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Expires: ${IsoTime.formatTimestampUtc(keyRecord.expiresAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (keyRecord.lastUsedAt != null) {
                Text(
                    text = "Last used: ${IsoTime.formatTimestampUtc(keyRecord.lastUsedAt)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!keyRecord.revoked) {
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onRevokeClick,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("revoke_key_${keyRecord.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Block,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.keys_revoke))
                }
            }
        }
    }
}

@Composable
private fun CreateKeyDialog(
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (name: String, tools: List<String>, expiresInDays: Int) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var selectedTools by remember { mutableStateOf(setOf(ToolCatalog.DEVICE_STATUS)) }
    var expiryDays by remember { mutableIntStateOf(30) }
    val dayChoices = listOf(7, 30, 90)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New API key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 60) name = it },
                    label = { Text("Key name") },
                    placeholder = { Text("e.g. Desktop client") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("new_key_name_input"),
                )

                Text(
                    text = "Allowed tools",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    com.example.data.ToolCategory.entries.forEach { category ->
                        Text(
                            text = category.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                        )
                        ToolCatalog.byCategory(category).forEach { tool ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Checkbox(
                                    checked = tool.name in selectedTools,
                                    onCheckedChange = { checked ->
                                        selectedTools = if (checked) selectedTools + tool.name else selectedTools - tool.name
                                    },
                                )
                                Text(
                                    text = tool.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Expires in",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    dayChoices.forEach { days ->
                        FilterChip(
                            selected = expiryDays == days,
                            onClick = { expiryDays = days },
                            label = { Text("${days}d") },
                            modifier = Modifier.height(48.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name.trim(), selectedTools.toList(), expiryDays) },
                enabled = !isBusy && name.trim().isNotEmpty() && selectedTools.isNotEmpty(),
                modifier = Modifier.testTag("confirm_create_key_button"),
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.permission_cancel))
            }
        },
    )
}
