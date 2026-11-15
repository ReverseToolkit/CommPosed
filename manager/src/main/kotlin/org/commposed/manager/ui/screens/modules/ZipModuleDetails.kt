package org.commposed.manager.ui.screens.modules

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.ZipModuleInfo
import org.commposed.ipc.ZipModuleTarget
import org.commposed.manager.R
import org.commposed.manager.di.ServiceLocator
import org.commposed.manager.ui.theme.LocalizedOverlay
import org.commposed.ui.ApiBadge
import org.commposed.ui.SharedAlertDialog
import org.commposed.ui.SheetAction
import org.commposed.ui.SheetHeading
import org.commposed.ui.ToggleRow
import org.commposed.ui.sheetRowColors

@Composable
internal fun ZipModuleCard(
    module: ZipModuleInfo,
    onClick: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val switchLabel = stringResource(R.string.zip_enabled_module, module.name)
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ZipIcon(module)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        module.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (module.enabled) colors.primary else colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        module.version,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    module.enabled,
                    onEnabled,
                    Modifier.semantics { contentDescription = switchLabel },
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    module.moduleId,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (module.description.isNotBlank())
                    Text(
                        module.description,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    zipStatus(module),
                    style = MaterialTheme.typography.labelMedium,
                    color =
                        if (module.enabled && module.loadFailure != 0) colors.error
                        else colors.onSurfaceVariant,
                )
                ApiBadge("API", module.targetApiVersion.toString())
            }
        }
    }
}

@Composable
private fun zipStatus(module: ZipModuleInfo): String =
    stringResource(
        when {
            !module.enabled -> R.string.zip_disabled
            module.loadFailure != 0 -> R.string.zip_load_error
            module.publishedRevision != module.revision -> R.string.zip_preparing
            else -> R.string.zip_enabled
        }
    )

@Composable
internal fun ZipNotice(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Rounded.Info,
                null,
                Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ZipModuleDetails(
    module: ZipModuleInfo,
    model: ZipModulesViewModel,
    onDismiss: () -> Unit,
    onUpdate: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    var editScope by rememberSaveable { mutableStateOf(false) }
    var uninstall by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var users by remember { mutableStateOf<List<DeviceUser>>(emptyList()) }
    var user by rememberSaveable { mutableStateOf(0) }
    var host by rememberSaveable { mutableStateOf("") }
    var hostOnly by rememberSaveable { mutableStateOf(false) }
    var technical by rememberSaveable { mutableStateOf(false) }
    var usage by remember { mutableStateOf<Long?>(null) }
    var targets by remember { mutableStateOf<List<ZipModuleTarget>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var dataSerial by remember { mutableStateOf(0) }
    var clearing by remember { mutableStateOf(false) }
    var reloading by remember { mutableStateOf<Set<Long>>(emptySet()) }
    val actions = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(module.moduleId) {
        runCatching { users = model.users() }.onFailure { message = it.message }
        while (true) {
            ServiceLocator.daemon
                .zipTargets(module.moduleId)
                .onSuccess { targets = it }
                .onFailure { message = it.message }
            delay(3000)
        }
    }
    LaunchedEffect(module.moduleId, user, dataSerial) {
        usage = null
        ServiceLocator.daemon
            .zipDataUsage(module.moduleId, user)
            .onSuccess { usage = it }
            .onFailure { message = it.message }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalizedOverlay {
            Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                Row(
                    Modifier.padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ZipIcon(module)
                    Column(Modifier.weight(1f)) {
                        Text(
                            module.name,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${module.version} (${module.versionCode})",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.zip_close))
                    }
                }
                LazyColumn(
                    Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item {
                        Column(
                            Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    module.moduleId,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (module.author.isNotBlank())
                                Text(
                                    stringResource(R.string.zip_author, module.author),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            if (module.description.isNotBlank())
                                Text(
                                    module.description,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            if (module.enabled && module.loadFailure != 0)
                                ZipNotice(stringResource(R.string.zip_load_failed))
                        }
                        ToggleRow(
                            stringResource(R.string.zip_enable),
                            Icons.Rounded.PowerSettingsNew,
                            module.enabled,
                            { model.enabled(module, it) },
                            zipStatus(module),
                        )
                        SheetAction(
                            stringResource(R.string.zip_scope),
                            Icons.Rounded.SelectAll,
                            { editScope = true },
                        )
                        SheetAction(
                            stringResource(R.string.zip_update),
                            Icons.Rounded.SystemUpdateAlt,
                            onUpdate,
                        )
                        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                        SheetHeading(stringResource(R.string.zip_running), Icons.Rounded.Code)
                        Text(
                            stringResource(R.string.zip_restart_note),
                            Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        when {
                            targets == null ->
                                CircularProgressIndicator(
                                    Modifier.padding(start = 24.dp, top = 8.dp, bottom = 8.dp)
                                        .size(24.dp)
                                )
                            targets.isNullOrEmpty() ->
                                Text(
                                    stringResource(R.string.zip_no_targets),
                                    Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                        }
                    }
                    items(targets.orEmpty(), key = { it.targetId }) { target ->
                        ListItem(
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        stringResource(
                                            R.string.zip_process_id,
                                            target.pid,
                                            target.uid,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        stringResource(
                                            when (target.state) {
                                                1 -> R.string.zip_stale
                                                2 -> R.string.zip_reloading
                                                3 -> R.string.zip_reload_failed
                                                else -> R.string.zip_current
                                            }
                                        ),
                                        color =
                                            if (target.state == 3) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (target.hotReloadable && target.state != 2)
                                        TextButton(
                                            enabled = target.targetId !in reloading,
                                            onClick = {
                                                reloading = reloading + target.targetId
                                                actions.launch {
                                                    try {
                                                        ServiceLocator.daemon
                                                            .reloadZipTarget(
                                                                module.moduleId,
                                                                target.targetId,
                                                            )
                                                            .onSuccess {
                                                                if (!it)
                                                                    message =
                                                                        context.getString(
                                                                            R.string
                                                                                .zip_action_failed
                                                                        )
                                                            }
                                                            .onFailure { message = it.message }
                                                    } finally {
                                                        reloading = reloading - target.targetId
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(R.string.zip_reload))
                                        }
                                }
                            },
                            colors = sheetRowColors,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    target.processName,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    item {
                        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                        SheetHeading(stringResource(R.string.zip_data), Icons.Rounded.FolderOpen)
                        Column(
                            Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            UserPicker(users, user) { user = it }
                            Text(
                                stringResource(
                                    R.string.zip_usage,
                                    usage?.let { Formatter.formatFileSize(context, it) }
                                        ?: stringResource(R.string.zip_usage_loading),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = { hostOnly = !hostOnly }) {
                                Text(stringResource(R.string.zip_choose_host))
                                Icon(
                                    if (hostOnly) Icons.Rounded.ExpandLess
                                    else Icons.Rounded.ExpandMore,
                                    null,
                                )
                            }
                            if (hostOnly)
                                OutlinedTextField(
                                    host,
                                    { host = it },
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.zip_host_package)) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            TextButton(
                                enabled =
                                    !clearing &&
                                        users.isNotEmpty() &&
                                        (!hostOnly || host.isNotBlank()),
                                onClick = { clear = true },
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp))
                                Text(
                                    stringResource(
                                        if (hostOnly) R.string.zip_clear_host
                                        else R.string.zip_clear_all
                                    ),
                                    Modifier.padding(start = 8.dp),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
                        SheetAction(
                            stringResource(R.string.zip_technical),
                            if (technical) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            { technical = !technical },
                        )
                        if (technical)
                            Column(
                                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    stringResource(
                                        R.string.zip_api,
                                        module.minApiVersion,
                                        module.targetApiVersion,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    stringResource(
                                        when {
                                            !module.enabled -> R.string.zip_disabled
                                            module.loadFailure != 0 -> R.string.zip_load_failed
                                            module.publishedRevision == module.revision ->
                                                R.string.zip_published
                                            else -> R.string.zip_pending
                                        }
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                SelectionContainer {
                                    Text(
                                        stringResource(R.string.zip_revision, module.revision),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                module.publishedRevision
                                    ?.takeIf { it != module.revision }
                                    ?.let {
                                        SelectionContainer {
                                            Text(
                                                stringResource(R.string.zip_published_revision, it),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                if (module.declaredScope.isNotEmpty())
                                    Text(
                                        stringResource(
                                            R.string.zip_declared_scope,
                                            module.declaredScope.joinToString(),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                if (module.nativeLibraries)
                                    ZipNotice(stringResource(R.string.zip_native_note))
                            }
                        message?.let {
                            Text(
                                it,
                                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        SheetAction(
                            stringResource(R.string.zip_uninstall),
                            Icons.Rounded.DeleteOutline,
                            { uninstall = true },
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
    if (editScope) ZipScopeDialog(module, model, onDismiss = { editScope = false })
    if (uninstall || clear)
        SharedAlertDialog(
            onDismissRequest = {
                uninstall = false
                clear = false
            },
            title = {
                Text(stringResource(if (uninstall) R.string.zip_uninstall else R.string.zip_data))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(
                            if (uninstall) R.string.zip_uninstall_note else R.string.zip_clear_note
                        )
                    )
                    if (clear) {
                        Text(
                            stringResource(
                                R.string.zip_user,
                                users.firstOrNull { it.id == user }?.name ?: user.toString(),
                            )
                        )
                        if (hostOnly) Text(host.trim(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (uninstall) {
                            model.uninstall(module)
                            onDismiss()
                        } else {
                            clearing = true
                            actions.launch {
                                try {
                                    ServiceLocator.daemon
                                        .clearZipData(
                                            module.moduleId,
                                            user,
                                            if (hostOnly) host.trim() else null,
                                        )
                                        .onSuccess {
                                            if (it) dataSerial++
                                            else
                                                message =
                                                    context.getString(R.string.zip_action_failed)
                                        }
                                        .onFailure { message = it.message }
                                } finally {
                                    clearing = false
                                }
                            }
                        }
                        uninstall = false
                        clear = false
                    }
                ) {
                    Text(
                        stringResource(R.string.zip_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        uninstall = false
                        clear = false
                    }
                ) {
                    Text(stringResource(R.string.zip_cancel))
                }
            },
        )
}
