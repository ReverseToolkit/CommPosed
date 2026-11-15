package org.commposed.manager.ui.screens.modules

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.IManagerService
import org.commposed.ipc.ZipModuleInfo
import org.commposed.manager.R
import org.commposed.manager.data.model.AppInfo
import org.commposed.manager.di.ServiceLocator
import org.commposed.ui.AppIcon
import org.commposed.ui.PanelEmptyState
import org.commposed.ui.PanelHeader
import org.commposed.ui.SearchField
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
    var query by rememberSaveable { mutableStateOf("") }
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val actions = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val canImport = !copying && task?.state?.let { it >= IManagerService.ZIP_COMMITTED } != false
    val importModule = {
        expectedId = null
        launcher.launch(arrayOf("application/zip", "application/octet-stream"))
    }
    val visible =
        remember(modules, query) {
            modules
                .filter {
                    query.isBlank() ||
                        it.name.contains(query, true) ||
                        it.moduleId.contains(query, true) ||
                        it.description.contains(query, true)
                }
                .sortedWith(
                    compareByDescending<ZipModuleInfo> { it.enabled }.thenBy { it.name.lowercase() }
                )
        }
    Column(Modifier.fillMaxSize()) {
        PanelHeader(
            title = stringResource(R.string.zip_tab),
            description = {
                Text(
                    stringResource(
                        R.string.modules_active_of,
                        modules.count { it.enabled },
                        modules.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            actions = {
                IconButton(
                    onClick = {
                        refreshing = true
                        actions.launch {
                            try {
                                viewModel.refresh()
                            } finally {
                                refreshing = false
                            }
                        }
                    },
                    enabled = !refreshing,
                ) {
                    if (refreshing)
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.Refresh, stringResource(R.string.zip_refresh))
                }
                FilledTonalIconButton(onClick = importModule, enabled = canImport) {
                    Icon(Icons.Rounded.Add, stringResource(R.string.zip_import))
                }
            },
            search = {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.modules_search_hint),
                    clearContentDescription = stringResource(R.string.modules_clear_search),
                )
            },
        )
        if (copying) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                stringResource(R.string.zip_copying),
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when {
            loading && modules.isEmpty() ->
                Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                    CircularProgressIndicator()
                }
            modules.isEmpty() ->
                Column(
                    Modifier.weight(1f).fillMaxWidth().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Rounded.Extension,
                        null,
                        Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.outline,
                    )
                    Text(
                        stringResource(R.string.zip_empty),
                        Modifier.padding(top = 16.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        stringResource(R.string.zip_device_note),
                        Modifier.padding(top = 8.dp, bottom = 20.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = importModule, enabled = canImport) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.zip_import))
                    }
                }
            visible.isEmpty() ->
                PanelEmptyState(
                    Icons.Rounded.SearchOff,
                    stringResource(R.string.modules_no_match),
                    Modifier.weight(1f),
                )
            else ->
                LazyColumn(
                    Modifier.weight(1f),
                    contentPadding =
                        PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(visible, key = { it.moduleId }) { module ->
                        ZipModuleCard(
                            module,
                            onClick = { selected = module.moduleId },
                            onEnabled = { viewModel.enabled(module, it) },
                        )
                    }
                }
        }
    }
    modules
        .firstOrNull { it.moduleId == selected }
        ?.let { module ->
            ZipModuleDetails(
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
            icon = { Icon(Icons.Rounded.FolderZip, null) },
            title = {
                Text(stringResource(if (prepared) R.string.zip_preview else R.string.zip_import))
            },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (
                        current.state < IManagerService.ZIP_PREPARED ||
                            current.state == IManagerService.ZIP_COMMITTING
                    )
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (!prepared)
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
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                next.name,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            SelectionContainer {
                                Text(
                                    next.moduleId,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Text(
                                "${next.version} (${next.versionCode})",
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (next.author.isNotBlank())
                                Text(next.author, style = MaterialTheme.typography.bodySmall)
                        }
                        if (next.description.isNotBlank()) Text(next.description)
                        Text(
                            stringResource(
                                R.string.zip_api,
                                next.minApiVersion,
                                next.targetApiVersion,
                            )
                        )
                        if (next.nativeLibraries)
                            ZipNotice(stringResource(R.string.zip_native_note))
                        if (next.declaredScope.isNotEmpty())
                            Text(
                                stringResource(
                                    R.string.zip_declared_scope,
                                    next.declaredScope.joinToString().take(512),
                                )
                            )
                        if (previous != null) {
                            HorizontalDivider()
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
internal fun ZipIcon(module: ZipModuleInfo, size: Dp = 48.dp) {
    val bitmap by
        produceState<Bitmap?>(null, module.moduleId, module.revision) {
            value = ServiceLocator.daemon.zipIcon(module).getOrNull()
        }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), null, Modifier.size(size))
    else Icon(Icons.Rounded.Extension, null, Modifier.size(size))
}

@Composable
internal fun UserPicker(users: List<DeviceUser>, selected: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, enabled = users.size > 1) {
            Icon(Icons.Rounded.Person, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(
                    R.string.zip_user,
                    users.firstOrNull { it.id == selected }?.name ?: selected.toString(),
                )
            )
            if (users.size > 1) Icon(Icons.Rounded.ArrowDropDown, null)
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
internal fun ZipScopeDialog(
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
                SearchField(
                    query,
                    { query = it },
                    stringResource(R.string.zip_search),
                    clearContentDescription = stringResource(R.string.modules_clear_search),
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
                                Modifier.fillMaxWidth()
                                    .toggleable(
                                        value = key in selected,
                                        enabled = ready && !saving,
                                        role = Role.Checkbox,
                                        onValueChange = { toggle(key) },
                                    )
                            ) {
                                Checkbox(
                                    key in selected,
                                    onCheckedChange = null,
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
                            Modifier.fillMaxWidth()
                                .toggleable(
                                    value = key in selected,
                                    enabled = ready && !saving,
                                    role = Role.Checkbox,
                                    onValueChange = { toggle(key) },
                                )
                        ) {
                            Checkbox(
                                key in selected,
                                onCheckedChange = null,
                                enabled = ready && !saving,
                            )
                            AppIcon(
                                app.applicationInfo,
                                null,
                                Modifier.padding(top = 8.dp, end = 12.dp),
                                size = 36.dp,
                            )
                            Column(Modifier.weight(1f).padding(top = 8.dp, bottom = 8.dp)) {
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
