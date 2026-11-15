package org.commposed.manager.ui.screens.modules

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.IManagerService
import org.commposed.ipc.ZipModuleInfo
import org.commposed.ipc.ZipModuleTarget
import org.commposed.manager.R
import org.commposed.manager.data.model.AppInfo
import org.commposed.manager.di.ServiceLocator
import org.commposed.ui.SharedAlertDialog

@Composable
fun ZipModulesScreen(viewModel: ZipModulesViewModel = viewModel()) {
    val modules by viewModel.modules.collectAsStateWithLifecycle()
    val task by viewModel.task.collectAsStateWithLifecycle()
    val copying by viewModel.copying.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var expectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.import(uri, expectedId)
        }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(
                onClick = {
                    expectedId = null
                    launcher.launch(arrayOf("application/zip", "application/octet-stream"))
                },
                enabled =
                    !copying && task?.state?.let { it >= IManagerService.ZIP_COMMITTED } != false,
            ) {
                Text(stringResource(R.string.zip_import))
            }
            val scope = rememberCoroutineScope()
            TextButton(onClick = { scope.launch { viewModel.refresh() } }) {
                Text(stringResource(R.string.zip_refresh))
            }
        }
        Text(
            stringResource(R.string.zip_device_note),
            Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        if (copying) CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp))
        if (modules.isEmpty()) Text(stringResource(R.string.zip_empty), Modifier.padding(24.dp))
        LazyColumn {
            items(modules, key = { it.moduleId }) { module ->
                ListItem(
                    modifier = Modifier.clickable { selected = module.moduleId },
                    headlineContent = { Text(module.name) },
                    supportingContent = {
                        Text("${module.moduleId}\n${module.version} (${module.versionCode})")
                    },
                    leadingContent = { ZipIcon(module) },
                    trailingContent = {
                        Switch(
                            checked = module.enabled,
                            onCheckedChange = { viewModel.enabled(module, it) },
                        )
                    },
                )
            }
        }
    }
    modules
        .firstOrNull { it.moduleId == selected }
        ?.let { module ->
            ZipModuleDialog(
                module,
                viewModel,
                onDismiss = { selected = null },
                onUpdate = {
                    expectedId = module.moduleId
                    selected = null
                    launcher.launch(arrayOf("application/zip", "application/octet-stream"))
                },
            )
        }
    task?.let { current ->
        val preview = current.module
        val previous = modules.firstOrNull { it.moduleId == preview?.moduleId }
        val prepared = current.state == IManagerService.ZIP_PREPARED
        SharedAlertDialog(
            onDismissRequest = {
                if (current.state != IManagerService.ZIP_COMMITTING) viewModel.dismissTask()
            },
            title = { Text(stringResource(R.string.zip_import)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            when (current.state) {
                                IManagerService.ZIP_PREPARED -> R.string.zip_preview
                                IManagerService.ZIP_COMMITTED -> R.string.zip_installed
                                IManagerService.ZIP_FAILED -> R.string.zip_failed
                                IManagerService.ZIP_CANCELLED -> R.string.zip_cancelled
                                else -> R.string.zip_working
                            }
                        )
                    )
                    preview?.let { next ->
                        Text(
                            "${next.name}\n${next.moduleId}\n${next.version} (${next.versionCode})"
                        )
                        Text(next.description)
                        Text(
                            stringResource(
                                R.string.zip_api,
                                next.minApiVersion,
                                next.targetApiVersion,
                            )
                        )
                        if (next.nativeLibraries) Text(stringResource(R.string.zip_native_note))
                        if (next.declaredScope.isNotEmpty())
                            Text(
                                stringResource(
                                    R.string.zip_declared_scope,
                                    next.declaredScope.joinToString().take(512),
                                )
                            )
                        if (previous != null) {
                            Text(
                                stringResource(
                                    R.string.zip_version_change,
                                    previous.versionCode,
                                    next.versionCode,
                                )
                            )
                            if (next.revision != previous.revision)
                                Text(
                                    stringResource(
                                        if (next.versionCode < previous.versionCode)
                                            R.string.zip_downgrade
                                        else if (next.versionCode == previous.versionCode)
                                            R.string.zip_replace
                                        else R.string.zip_update_note
                                    )
                                )
                        }
                    }
                    current.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                if (prepared)
                    TextButton(onClick = viewModel::commit) {
                        Text(stringResource(R.string.zip_confirm_install))
                    }
                else if (current.state >= IManagerService.ZIP_COMMITTED)
                    TextButton(onClick = viewModel::dismissTask) {
                        Text(stringResource(R.string.zip_close))
                    }
            },
            dismissButton = {
                if (current.state < IManagerService.ZIP_COMMITTING)
                    TextButton(onClick = viewModel::dismissTask) {
                        Text(stringResource(R.string.zip_cancel))
                    }
            },
        )
    }
    error?.let { message ->
        SharedAlertDialog(
            onDismissRequest = viewModel::dismissError,
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissError) {
                    Text(stringResource(R.string.zip_close))
                }
            },
        )
    }
}

@Composable
private fun ZipIcon(module: ZipModuleInfo) {
    val bitmap by
        produceState<Bitmap?>(null, module.moduleId, module.revision) {
            value = ServiceLocator.daemon.zipIcon(module).getOrNull()
        }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), null, Modifier.size(40.dp))
    else Icon(Icons.Rounded.Extension, null, Modifier.size(40.dp))
}

@Composable
private fun ZipModuleDialog(
    module: ZipModuleInfo,
    model: ZipModulesViewModel,
    onDismiss: () -> Unit,
    onUpdate: () -> Unit,
) {
    var editScope by remember { mutableStateOf(false) }
    var uninstall by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var users by remember { mutableStateOf<List<DeviceUser>>(emptyList()) }
    var user by rememberSaveable { mutableStateOf(0) }
    var host by rememberSaveable { mutableStateOf("") }
    var usage by remember { mutableStateOf<Long?>(null) }
    var targets by remember { mutableStateOf<List<ZipModuleTarget>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var dataSerial by remember { mutableStateOf(0) }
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
    if (editScope) {
        ZipScopeDialog(module, model, onDismiss = { editScope = false })
        return
    }
    SharedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(module.name) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.zip_close)) }
        },
        text = {
            LazyColumn(
                Modifier.heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(module.moduleId)
                    Text("${module.version} (${module.versionCode})")
                    if (module.author.isNotBlank()) Text(module.author)
                    if (module.description.isNotBlank()) Text(module.description)
                    Text(stringResource(R.string.zip_revision, module.revision.take(12)))
                    Text(
                        stringResource(
                            when {
                                !module.enabled -> R.string.zip_disabled
                                module.loadFailure != 0 -> R.string.zip_load_failed
                                module.publishedRevision == module.revision ->
                                    R.string.zip_published
                                else -> R.string.zip_pending
                            }
                        )
                    )
                    Row {
                        TextButton(onClick = { editScope = true }) {
                            Text(stringResource(R.string.zip_scope))
                        }
                        TextButton(onClick = onUpdate) { Text(stringResource(R.string.zip_update)) }
                        TextButton(onClick = { uninstall = true }) {
                            Text(stringResource(R.string.zip_uninstall))
                        }
                    }
                    Text(
                        stringResource(R.string.zip_running),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        stringResource(R.string.zip_restart_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (targets.isEmpty()) Text(stringResource(R.string.zip_no_targets))
                }
                items(targets, key = { it.targetId }) { target ->
                    Column {
                        Text(
                            "${target.processName} · ${target.pid} · ${target.loadedRevision?.take(12).orEmpty()}"
                        )
                        Text(
                            stringResource(
                                when (target.state) {
                                    1 -> R.string.zip_stale
                                    2 -> R.string.zip_reloading
                                    3 -> R.string.zip_reload_failed
                                    else -> R.string.zip_current
                                }
                            )
                        )
                        if (target.hotReloadable && target.state != 2)
                            TextButton(
                                onClick = {
                                    actions.launch {
                                        if (
                                            !ServiceLocator.daemon
                                                .reloadZipTarget(module.moduleId, target.targetId)
                                                .getOrDefault(false)
                                        )
                                            message = context.getString(R.string.zip_action_failed)
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.zip_reload))
                            }
                    }
                }
                item {
                    Text(
                        stringResource(R.string.zip_data),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    UserPicker(users, user) { user = it }
                    usage?.let {
                        Text(
                            stringResource(
                                R.string.zip_usage,
                                Formatter.formatFileSize(context, it),
                            )
                        )
                    }
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.zip_data_host)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = { clear = true }) {
                        Text(
                            stringResource(
                                if (host.isBlank()) R.string.zip_clear_all
                                else R.string.zip_clear_host
                            )
                        )
                    }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
    )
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
                Text(
                    stringResource(
                        if (uninstall) R.string.zip_uninstall_note else R.string.zip_clear_note
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (uninstall) {
                            model.uninstall(module)
                            onDismiss()
                        } else
                            actions.launch {
                                val ok =
                                    ServiceLocator.daemon
                                        .clearZipData(
                                            module.moduleId,
                                            user,
                                            host.trim().takeIf { it.isNotEmpty() },
                                        )
                                        .getOrDefault(false)
                                if (ok) dataSerial++
                                else message = context.getString(R.string.zip_action_failed)
                            }
                        uninstall = false
                        clear = false
                    }
                ) {
                    Text(stringResource(R.string.zip_confirm))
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

@Composable
private fun UserPicker(users: List<DeviceUser>, selected: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row {
        TextButton(onClick = { open = true }) {
            Text(users.firstOrNull { it.id == selected }?.name ?: selected.toString())
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            users.forEach { user ->
                DropdownMenuItem(
                    text = { Text("${user.name} (${user.id})") },
                    onClick = {
                        onSelect(user.id)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ZipScopeDialog(
    module: ZipModuleInfo,
    model: ZipModulesViewModel,
    onDismiss: () -> Unit,
) {
    var apps by remember { mutableStateOf<List<AppInfo>>(emptyList()) }
    var users by remember { mutableStateOf<List<DeviceUser>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<Pair<String, Int>>>(emptySet()) }
    var user by rememberSaveable { mutableStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var include by remember { mutableStateOf(false) }
    var includeReady by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val actions = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(module.moduleId) {
        try {
            users = model.users()
            apps = model.scopeApps()
            selected = model.scope(module.moduleId)
            ready = true
        } catch (failure: Exception) {
            error = failure.message
        }
    }
    LaunchedEffect(module.moduleId, user) {
        includeReady = false
        ServiceLocator.daemon
            .getIncludeNewApps(module.moduleId, user)
            .onSuccess {
                include = it
                includeReady = true
            }
            .onFailure { error = it.message }
    }
    fun toggle(key: Pair<String, Int>) {
        selected = if (key in selected) selected - key else selected + key
    }
    SharedAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.zip_scope)) },
        confirmButton = {
            TextButton(
                enabled = ready && !saving,
                onClick = {
                    saving = true
                    actions.launch {
                        try {
                            if (model.saveScope(module.moduleId, selected)) onDismiss()
                            else error = context.getString(R.string.zip_action_failed)
                        } catch (failure: Exception) {
                            error = failure.message
                        } finally {
                            saving = false
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.zip_save_scope))
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) {
                Text(stringResource(R.string.zip_cancel))
            }
        },
        text = {
            Column {
                UserPicker(users, user) { user = it }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        stringResource(R.string.zip_include_new),
                        Modifier.weight(1f).padding(top = 12.dp),
                    )
                    Switch(
                        checked = include,
                        enabled = ready && includeReady && !saving && !module.staticScope,
                        onCheckedChange = { value ->
                            includeReady = false
                            val targetUser = user
                            actions.launch {
                                val ok =
                                    ServiceLocator.daemon
                                        .setIncludeNewApps(module.moduleId, targetUser, value)
                                        .getOrDefault(false)
                                if (!ok) error = context.getString(R.string.zip_action_failed)
                                if (user == targetUser) {
                                    if (ok) include = value
                                    includeReady = true
                                }
                            }
                        },
                    )
                }
                OutlinedTextField(
                    query,
                    { query = it },
                    label = { Text(stringResource(R.string.zip_search)) },
                    singleLine = true,
                )
                if (module.staticScope)
                    Text(
                        stringResource(R.string.zip_static_scope),
                        style = MaterialTheme.typography.bodySmall,
                    )
                if (!ready && error == null) CircularProgressIndicator(Modifier.size(24.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (!module.staticScope || "system" in module.declaredScope)
                        item {
                            val key = "system" to 0
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = ready && !saving) {
                                    toggle(key)
                                }
                            ) {
                                Checkbox(
                                    key in selected,
                                    onCheckedChange = { toggle(key) },
                                    enabled = ready && !saving,
                                )
                                Text(
                                    stringResource(R.string.zip_system),
                                    Modifier.padding(top = 12.dp),
                                )
                            }
                        }
                    val visible = apps.filter {
                        it.userId == user &&
                            it.packageName != "system" &&
                            (!module.staticScope || it.packageName in module.declaredScope) &&
                            (query.isBlank() ||
                                it.appName.contains(query, true) ||
                                it.packageName.contains(query, true))
                    }
                    items(
                        visible.sortedWith(
                            compareByDescending<AppInfo> { it.packageName in module.declaredScope }
                                .thenBy { it.appName.lowercase() }
                        ),
                        key = { it.packageName },
                    ) { app ->
                        val key = app.packageName to app.userId
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = ready && !saving) {
                                toggle(key)
                            }
                        ) {
                            Checkbox(
                                key in selected,
                                onCheckedChange = { toggle(key) },
                                enabled = ready && !saving,
                            )
                            Column(Modifier.padding(top = 8.dp)) {
                                Text(app.appName)
                                Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
    )
}
