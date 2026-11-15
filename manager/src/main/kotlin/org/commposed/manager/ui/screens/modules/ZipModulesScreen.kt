package org.commposed.manager.ui.screens.modules

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.IManagerService
import org.commposed.ipc.ZipModuleInfo
import org.commposed.manager.R
import org.commposed.manager.di.ServiceLocator
import org.commposed.ui.PanelHeader
import org.commposed.ui.SearchField
import org.commposed.ui.SharedAlertDialog

@Composable
fun ZipModulesScreen(
    onModuleClick: (String, Int) -> Unit,
    onFormatChange: (Boolean) -> Unit,
    viewModel: ZipModulesViewModel = viewModel(),
) {
    val modules by viewModel.modules.collectAsStateWithLifecycle()
    val facts by viewModel.facts.collectAsStateWithLifecycle()
    val service by ServiceLocator.service.collectAsStateWithLifecycle()
    val task by viewModel.task.collectAsStateWithLifecycle()
    val copying by viewModel.copying.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var selection by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var confirmUninstall by remember { mutableStateOf(false) }
    var scopeUser by rememberSaveable { mutableStateOf(0) }
    val users by
        produceState<List<DeviceUser>>(emptyList()) {
            runCatching { viewModel.users() }.onSuccess { value = it }
        }
    val haptics = LocalHapticFeedback.current
    fun select(id: String) {
        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        selection = if (id in selection) selection - id else selection + id
    }
    BackHandler(selection.isNotEmpty()) { selection = emptyList() }
    var expectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.import(uri, expectedId)
        }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ModuleFilter.All) }
    var sort by rememberSaveable { mutableStateOf(ModuleSort.EnabledFirst) }
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val scanFailed by viewModel.scanFailed.collectAsStateWithLifecycle()
    val actions = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val canImport = !copying && task?.state?.let { it >= IManagerService.ZIP_COMMITTED } != false
    val importModule = {
        expectedId = null
        launcher.launch(arrayOf("application/zip", "application/octet-stream"))
    }
    val refresh = {
        if (!refreshing) {
            refreshing = true
            actions.launch {
                try {
                    viewModel.refresh(refreshFacts = true)
                } finally {
                    refreshing = false
                }
            }
        }
        Unit
    }
    val visible =
        remember(modules, query, filter, sort, facts, scopeUser) {
            modules
                .filter {
                    val matchesQuery =
                        query.isBlank() ||
                            it.name.contains(query, true) ||
                            it.moduleId.contains(query, true) ||
                            it.description.contains(query, true)
                    val matchesFilter =
                        when (filter) {
                            ModuleFilter.All -> true
                            ModuleFilter.Active -> it.enabled
                            ModuleFilter.Inactive -> !it.enabled
                        }
                    matchesQuery && matchesFilter
                }
                .sortedWith(
                    when (sort) {
                        ModuleSort.EnabledFirst ->
                            compareByDescending<ZipModuleInfo> { it.enabled }
                                .thenBy { it.name.lowercase() }
                        ModuleSort.Name -> compareBy { it.name.lowercase() }
                        ModuleSort.RecentlyUpdated ->
                            compareByDescending<ZipModuleInfo> { it.installedAt }
                                .thenBy { it.name.lowercase() }
                        ModuleSort.WidestScope ->
                            compareByDescending<ZipModuleInfo> {
                                    facts[ModuleKey(it.moduleId, scopeUser)]?.scopeCount ?: -1
                                }
                                .thenBy { it.name.lowercase() }
                    }
                )
        }
    LaunchedEffect(modules, loading) {
        if (!loading) selection = selection.filter { id -> modules.any { it.moduleId == id } }
    }
    Column(Modifier.fillMaxSize()) {
        PanelHeader(
            title = stringResource(R.string.nav_modules),
            titleOverlay =
                if (selection.isEmpty()) null
                else {
                    {
                        SelectionBar(
                            count = selection.size,
                            onClose = { selection = emptyList() },
                            onEnable = {
                                modules
                                    .filter { it.moduleId in selection }
                                    .forEach { viewModel.enabled(it, true) }
                                selection = emptyList()
                            },
                            onDisable = {
                                modules
                                    .filter { it.moduleId in selection }
                                    .forEach { viewModel.enabled(it, false) }
                                selection = emptyList()
                            },
                            onBackup = null,
                            onUninstall = { confirmUninstall = true },
                        )
                    }
                },
            description = {
                if (modules.isNotEmpty())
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
                    onClick = refresh,
                    enabled = !refreshing,
                ) {
                    if (refreshing)
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else
                        Icon(
                            Icons.Rounded.Refresh,
                            stringResource(R.string.zip_refresh),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                }
                IconButton(onClick = importModule, enabled = canImport) {
                    Icon(
                        Icons.Rounded.Add,
                        stringResource(R.string.zip_import),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            search = {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.modules_search_hint),
                    clearContentDescription = stringResource(R.string.modules_clear_search),
                ) {
                    ModuleFilterButton(filter, { filter = it }, sort, { sort = it })
                }
            },
        )
        ModuleFormatSwitch(zip = true, onSelect = onFormatChange) {
            if (users.size > 1) UserPicker(users, scopeUser) { scopeUser = it }
        }
        if (copying) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                stringResource(R.string.zip_copying),
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = refresh,
            modifier = Modifier.weight(1f),
        ) {
            when {
                loading && modules.isEmpty() ->
                    Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                visible.isEmpty() ->
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            ModulesEmptyState(
                                daemonAvailable = service != null,
                                scanFailed = scanFailed,
                                filtered = query.isNotBlank() || filter != ModuleFilter.All,
                                modifier = Modifier.fillParentMaxSize(),
                                emptyText = stringResource(R.string.zip_empty),
                            )
                        }
                    }
                else ->
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
                    ) {
                        val onOpen: (String) -> Unit = { onModuleClick(it, scopeUser) }
                        val onMenu: (String) -> Unit = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            selected = it
                        }
                        if (sort == ModuleSort.EnabledFirst && query.isBlank()) {
                            val active = visible.filter { it.enabled }
                            val inactive = visible.filterNot { it.enabled }
                            if (active.isNotEmpty()) {
                                stickyHeader(key = "h:active") {
                                    SectionHeader(
                                        stringResource(R.string.modules_section_active),
                                        active.size,
                                    )
                                }
                                zipModuleRows(
                                    active,
                                    facts,
                                    scopeUser,
                                    selection,
                                    onOpen,
                                    ::select,
                                    onMenu,
                                )
                            }
                            if (inactive.isNotEmpty()) {
                                stickyHeader(key = "h:inactive") {
                                    SectionHeader(
                                        stringResource(R.string.modules_section_inactive),
                                        inactive.size,
                                    )
                                }
                                zipModuleRows(
                                    inactive,
                                    facts,
                                    scopeUser,
                                    selection,
                                    onOpen,
                                    ::select,
                                    onMenu,
                                )
                            }
                        } else
                            zipModuleRows(
                                visible,
                                facts,
                                scopeUser,
                                selection,
                                onOpen,
                                ::select,
                                onMenu,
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
                onScope = {
                    selected = null
                    onModuleClick(module.moduleId, scopeUser)
                },
                onUpdate = {
                    expectedId = module.moduleId
                    selected = null
                    launcher.launch(arrayOf("application/zip", "application/octet-stream"))
                },
            )
        }
    if (confirmUninstall)
        SharedAlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text(stringResource(R.string.modules_uninstall_title)) },
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.modules_uninstall_body,
                        selection.size,
                        selection.size,
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        modules.filter { it.moduleId in selection }.forEach(viewModel::uninstall)
                        selection = emptyList()
                        confirmUninstall = false
                    }
                ) {
                    Text(
                        stringResource(R.string.zip_uninstall),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) {
                    Text(stringResource(R.string.zip_cancel))
                }
            },
        )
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

/** Same row spacing and inset divider as the APK list. */
private fun LazyListScope.zipModuleRows(
    modules: List<ZipModuleInfo>,
    facts: Map<ModuleKey, ModuleFacts>,
    user: Int,
    selection: List<String>,
    onOpen: (String) -> Unit,
    onSelect: (String) -> Unit,
    onMenu: (String) -> Unit,
) {
    items(modules, key = { it.moduleId }) { module ->
        ZipModuleRow(
            module,
            facts = facts[ModuleKey(module.moduleId, user)],
            selected = module.moduleId in selection,
            onClick = {
                if (selection.isNotEmpty()) onSelect(module.moduleId) else onOpen(module.moduleId)
            },
            onIconClick = { onSelect(module.moduleId) },
            onLongClick = { onMenu(module.moduleId) },
        )
        HorizontalDivider(
            Modifier.padding(start = 108.dp, end = 32.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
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
