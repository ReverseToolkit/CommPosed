package org.commposed.manager.ui.screens.modules

import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.ZipModuleInfo
import org.commposed.ipc.ZipModuleTarget
import org.commposed.manager.R
import org.commposed.manager.di.ServiceLocator
import org.commposed.manager.ui.theme.LocalizedOverlay
import org.commposed.ui.ApiBadge
import org.commposed.ui.AppIcon
import org.commposed.ui.ModuleRow
import org.commposed.ui.REACH_ICON_SIZE
import org.commposed.ui.SharedAlertDialog
import org.commposed.ui.SheetAction
import org.commposed.ui.SheetHeading
import org.commposed.ui.ToggleRow
import org.commposed.ui.sheetRowColors

@Composable
internal fun ZipModuleRow(
    module: ZipModuleInfo,
    facts: ModuleFacts?,
    selected: Boolean,
    onClick: () -> Unit,
    onIconClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val nameColor by
        animateColorAsState(
            if (module.enabled) colors.primary else colors.onSurfaceVariant,
            label = "moduleNameColor",
        )
    ModuleRow(
        icon = { ZipIcon(module) },
        name = module.name,
        versionName = module.version,
        description = module.description,
        apiBadge = {
            ApiBadge(
                stringResource(R.string.modules_api_scale_modern),
                module.targetApiVersion.toString(),
            )
        },
        nameColor = nameColor,
        dimmed = !module.enabled,
        selected = selected,
        onClick = onClick,
        onIconClick = onIconClick,
        onLongClick = onLongClick,
        onIconLongClick = onLongClick,
        note =
            if (module.enabled && module.loadFailure != 0) {
                {
                    Text(
                        stringResource(R.string.zip_load_failed),
                        color = colors.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else null,
        reachLeading =
            if (facts?.scopeFramework == true) {
                {
                    Icon(
                        Icons.Rounded.Android,
                        stringResource(R.string.modules_scope_framework),
                        Modifier.size(REACH_ICON_SIZE),
                        tint = colors.primary,
                    )
                }
            } else null,
        reachIcons =
            facts?.scopePreview.orEmpty().map { info ->
                { AppIcon(info, null, size = REACH_ICON_SIZE) }
            },
        reachCount = (facts?.scopeCount ?: 0).coerceAtLeast(0),
    )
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
    onScope: () -> Unit,
    onUpdate: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    var uninstall by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var configOpen by rememberSaveable { mutableStateOf(false) }
    var users by remember { mutableStateOf<List<DeviceUser>>(emptyList()) }
    var user by rememberSaveable { mutableStateOf(0) }
    var host by rememberSaveable { mutableStateOf("") }
    var hostOnly by rememberSaveable { mutableStateOf(false) }
    var technical by rememberSaveable { mutableStateOf(false) }
    var usage by remember { mutableStateOf<Long?>(null) }
    var targets by remember { mutableStateOf<List<ZipModuleTarget>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var dataSerial by remember { mutableStateOf(0) }
    var clearing by remember { mutableStateOf(false) }
    var transferring by remember { mutableStateOf(false) }
    var reloading by remember { mutableStateOf<Set<Long>>(emptySet()) }
    val actions = rememberCoroutineScope()
    val context = LocalContext.current
    val exportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            if (uri == null || transferring) return@rememberLauncherForActivityResult
            transferring = true
            message = null
            notice = null
            val targetHost = if (hostOnly) host.trim().takeIf { it.isNotEmpty() } else null
            actions.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val temp =
                            File.createTempFile("zip-data-export-", ".zip", context.cacheDir)
                        try {
                            val ok =
                                ParcelFileDescriptor.open(
                                        temp,
                                        ParcelFileDescriptor.MODE_CREATE or
                                            ParcelFileDescriptor.MODE_TRUNCATE or
                                            ParcelFileDescriptor.MODE_WRITE_ONLY,
                                    )
                                    .use { pfd ->
                                        ServiceLocator.daemon
                                            .exportZipData(module.moduleId, user, targetHost, pfd)
                                            .getOrThrow()
                                    }
                            check(ok) { context.getString(R.string.zip_action_failed) }
                            context.contentResolver.openOutputStream(uri).use { out ->
                                checkNotNull(out) { "Cannot open destination file" }
                                temp.inputStream().use { it.copyTo(out) }
                            }
                        } finally {
                            temp.delete()
                        }
                    }
                    notice = context.getString(R.string.zip_export_done)
                } catch (e: Exception) {
                    message = e.message
                } finally {
                    transferring = false
                }
            }
        }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || transferring) return@rememberLauncherForActivityResult
            transferring = true
            message = null
            notice = null
            val targetHost = if (hostOnly) host.trim().takeIf { it.isNotEmpty() } else null
            actions.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val temp =
                            File.createTempFile("zip-data-import-", ".zip", context.cacheDir)
                        try {
                            context.contentResolver.openInputStream(uri).use { input ->
                                checkNotNull(input) { "Cannot open selected archive" }
                                temp.outputStream().use { out -> input.copyTo(out) }
                            }
                            val ok =
                                ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                                    .use { pfd ->
                                        ServiceLocator.daemon
                                            .importZipData(module.moduleId, user, targetHost, pfd)
                                            .getOrThrow()
                                    }
                            check(ok) { context.getString(R.string.zip_action_failed) }
                        } finally {
                            temp.delete()
                        }
                    }
                    dataSerial++
                    notice = context.getString(R.string.zip_import_done)
                } catch (e: Exception) {
                    message = e.message
                } finally {
                    transferring = false
                }
            }
        }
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
                            onScope,
                        )
                        if (module.config != null)
                            SheetAction(
                                stringResource(R.string.zip_config),
                                Icons.Rounded.Settings,
                                { configOpen = true },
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
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextButton(
                                    enabled =
                                        !transferring &&
                                            users.isNotEmpty() &&
                                            (!hostOnly || host.isNotBlank()),
                                    onClick = {
                                        exportLauncher.launch(
                                            "${module.moduleId}-user$user-data.zip"
                                        )
                                    },
                                ) {
                                    Icon(Icons.Rounded.Download, null, Modifier.size(18.dp))
                                    Text(
                                        stringResource(R.string.zip_export_data),
                                        Modifier.padding(start = 6.dp),
                                    )
                                }
                                TextButton(
                                    enabled =
                                        !transferring &&
                                            users.isNotEmpty() &&
                                            (!hostOnly || host.isNotBlank()),
                                    onClick = {
                                        importLauncher.launch(
                                            arrayOf("application/zip", "application/octet-stream")
                                        )
                                    },
                                ) {
                                    Icon(Icons.Rounded.Upload, null, Modifier.size(18.dp))
                                    Text(
                                        stringResource(R.string.zip_import_data),
                                        Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                            TextButton(
                                enabled =
                                    !clearing &&
                                        !transferring &&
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
                        notice?.let {
                            Text(
                                it,
                                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.primary,
                            )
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
    if (configOpen && module.config != null) {
        ZipModuleConfigDialog(
            module = module,
            users = users,
            initialUser = user,
            onDismiss = { configOpen = false },
            onSaved = {
                configOpen = false
                notice = context.getString(R.string.zip_config_saved)
            },
        )
    }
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

private data class UiConfigOption(val value: String, val label: String)

private data class UiConfigField(
    val key: String,
    val type: String,
    val title: String,
    val description: String,
    val min: Long?,
    val max: Long?,
    val options: List<UiConfigOption>,
)

private data class UiConfigGroup(
    val name: String,
    val title: String,
    val fields: List<UiConfigField>,
)

private fun parseUiConfigGroups(json: String): List<UiConfigGroup> {
    val root = JsonParser.parseString(json).asJsonObject
    val groups = root.getAsJsonArray("groups") ?: return emptyList()
    return groups.mapNotNull { elem ->
        val g = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val name = g.get("name")?.asString ?: return@mapNotNull null
        val title = g.get("title")?.asString?.takeIf { it.isNotBlank() } ?: name
        val fields =
            g.getAsJsonArray("fields")
                ?.mapNotNull { fElem ->
                    val f = fElem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val key = f.get("key")?.asString ?: return@mapNotNull null
                    val type = f.get("type")?.asString ?: return@mapNotNull null
                    val fTitle = f.get("title")?.asString?.takeIf { it.isNotBlank() } ?: key
                    val desc = f.get("description")?.asString.orEmpty()
                    val min = f.get("min")?.takeIf { !it.isJsonNull }?.asLong
                    val max = f.get("max")?.takeIf { !it.isJsonNull }?.asLong
                    val options =
                        f.getAsJsonArray("options")
                            ?.mapNotNull { oElem ->
                                val o =
                                    oElem.takeIf { it.isJsonObject }?.asJsonObject
                                        ?: return@mapNotNull null
                                val v = o.get("value")?.asString ?: return@mapNotNull null
                                val l = o.get("label")?.asString?.takeIf { it.isNotBlank() } ?: v
                                UiConfigOption(v, l)
                            }
                            .orEmpty()
                    UiConfigField(key, type, fTitle, desc, min, max, options)
                }
                .orEmpty()
        UiConfigGroup(name, title, fields)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ZipModuleConfigDialog(
    module: ZipModuleInfo,
    users: List<DeviceUser>,
    initialUser: Int,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val configPath = module.config ?: return
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var user by rememberSaveable { mutableStateOf(initialUser) }
    var groups by remember { mutableStateOf<List<UiConfigGroup>>(emptyList()) }
    var selectedGroupIndex by rememberSaveable { mutableStateOf(0) }
    var values by remember { mutableStateOf<Map<String, Any>>(emptyMap()) }
    var textInputs by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadSerial by remember { mutableStateOf(0) }

    LaunchedEffect(module.moduleId, module.revision, configPath) {
        loading = true
        error = null
        ServiceLocator.daemon
            .zipTextResource(module, configPath)
            .onSuccess { json ->
                groups = if (json != null) runCatching { parseUiConfigGroups(json) }.getOrDefault(emptyList()) else emptyList()
                if (selectedGroupIndex >= groups.size) selectedGroupIndex = 0
            }
            .onFailure { error = it.message }
        loading = false
    }

    val currentGroup = groups.getOrNull(selectedGroupIndex)

    LaunchedEffect(module.moduleId, user, currentGroup?.name, reloadSerial) {
        val groupName = currentGroup?.name ?: return@LaunchedEffect
        ServiceLocator.daemon
            .getZipPreferences(module.moduleId, user, groupName)
            .onSuccess { loaded ->
                values = loaded
                textInputs =
                    loaded.entries.associate { (k, v) ->
                        k to (if (v is Set<*>) v.joinToString(",") else v.toString())
                    }
            }
            .onFailure { error = it.message }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        LocalizedOverlay {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.zip_config),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            module.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.zip_close))
                    }
                }
                UserPicker(users, user) { user = it }
                if (groups.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        groups.forEachIndexed { index, g ->
                            FilterChip(
                                selected = index == selectedGroupIndex,
                                onClick = { selectedGroupIndex = index },
                                label = { Text(g.title) },
                            )
                        }
                    }
                }
                if (loading) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                } else if (currentGroup != null) {
                    LazyColumn(
                        Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(currentGroup.fields, key = { it.key }) { field ->
                            when (field.type) {
                                "boolean" -> {
                                    val checked = values[field.key] as? Boolean ?: false
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                            Text(
                                                field.title,
                                                style = MaterialTheme.typography.bodyLarge,
                                            )
                                            if (field.description.isNotBlank()) {
                                                Text(
                                                    field.description,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color =
                                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        Switch(
                                            checked = checked,
                                            onCheckedChange = { values = values + (field.key to it) },
                                        )
                                    }
                                }
                                "select" -> {
                                    val currentVal = values[field.key]?.toString().orEmpty()
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            field.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        if (field.description.isNotBlank()) {
                                            Text(
                                                field.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            field.options.forEach { opt ->
                                                FilterChip(
                                                    selected = currentVal == opt.value,
                                                    onClick = {
                                                        values = values + (field.key to opt.value)
                                                    },
                                                    label = { Text(opt.label) },
                                                )
                                            }
                                        }
                                    }
                                }
                                "multi_select" -> {
                                    val currentSet =
                                        (values[field.key] as? Set<*>)
                                            ?.mapNotNull { it?.toString() }
                                            ?.toSet()
                                            .orEmpty()
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            field.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        if (field.description.isNotBlank()) {
                                            Text(
                                                field.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            field.options.forEach { opt ->
                                                val selected = opt.value in currentSet
                                                FilterChip(
                                                    selected = selected,
                                                    onClick = {
                                                        val next =
                                                            if (selected) currentSet - opt.value
                                                            else currentSet + opt.value
                                                        values =
                                                            values +
                                                                (field.key to
                                                                    java.util.HashSet(next))
                                                    },
                                                    label = { Text(opt.label) },
                                                )
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    val rawText = textInputs[field.key] ?: values[field.key]?.toString().orEmpty()
                                    val boundsHint =
                                        if (field.min != null || field.max != null)
                                            " (${field.min ?: "−∞"}..${field.max ?: "+∞"})"
                                        else ""
                                    OutlinedTextField(
                                        value = rawText,
                                        onValueChange = {
                                            textInputs = textInputs + (field.key to it)
                                        },
                                        singleLine = true,
                                        label = { Text(field.title + boundsHint) },
                                        supportingText =
                                            if (field.description.isNotBlank()) {
                                                { Text(field.description) }
                                            } else null,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                    error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                saving = true
                                error = null
                                scope.launch {
                                    try {
                                        ServiceLocator.daemon
                                            .updateZipPreferences(
                                                module.moduleId,
                                                user,
                                                currentGroup.name,
                                                clear = true,
                                            )
                                            .onSuccess {
                                                if (it) reloadSerial++
                                                else
                                                    error =
                                                        context.getString(
                                                            R.string.zip_action_failed
                                                        )
                                            }
                                            .onFailure { error = it.message }
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                        ) {
                            Icon(Icons.Rounded.Restore, null, Modifier.size(18.dp))
                            Text(
                                stringResource(R.string.zip_config_reset),
                                Modifier.padding(start = 6.dp),
                            )
                        }
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                saving = true
                                error = null
                                val payload = LinkedHashMap<String, Any>()
                                for (field in currentGroup.fields) {
                                    when (field.type) {
                                        "boolean",
                                        "select",
                                        "multi_select" ->
                                            values[field.key]?.let { payload[field.key] = it }
                                        else ->
                                            textInputs[field.key]?.let { payload[field.key] = it }
                                    }
                                }
                                scope.launch {
                                    try {
                                        ServiceLocator.daemon
                                            .updateZipPreferences(
                                                module.moduleId,
                                                user,
                                                currentGroup.name,
                                                put = payload,
                                            )
                                            .onSuccess {
                                                if (it) onSaved()
                                                else
                                                    error =
                                                        context.getString(
                                                            R.string.zip_action_failed
                                                        )
                                            }
                                            .onFailure { error = it.message }
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.zip_config_save))
                        }
                    }
                }
            }
        }
    }
}
