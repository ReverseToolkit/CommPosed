package org.commposed.manager.ui.screens.modules

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commposed.ipc.DeviceUser
import org.commposed.ipc.IManagerService
import org.commposed.ipc.ScopeEntry
import org.commposed.ipc.ZipModuleInfo
import org.commposed.ipc.ZipModuleInstallTask
import org.commposed.manager.data.model.AppInfo
import org.commposed.manager.di.ServiceLocator
import org.commposed.manager.logW
import org.commposed.ui.REACH_PREVIEW_LIMIT

/** ZIP identity is device-wide; Android packages describe only its scope targets. */
class ZipModulesViewModel(private val saved: SavedStateHandle) : ViewModel() {
    private val daemon = ServiceLocator.daemon
    private val _modules = MutableStateFlow<List<ZipModuleInfo>>(emptyList())
    val modules = _modules.asStateFlow()
    private val _loading = MutableStateFlow(true)
    val loading = _loading.asStateFlow()
    private val _scanFailed = MutableStateFlow(false)
    val scanFailed = _scanFailed.asStateFlow()
    private val _task = MutableStateFlow<ZipModuleInstallTask?>(null)
    val task = _task.asStateFlow()
    private val _copying = MutableStateFlow(false)
    val copying = _copying.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private var importRunning = false
    private val _facts = MutableStateFlow<Map<ModuleKey, ModuleFacts>>(emptyMap())
    val facts = _facts.asStateFlow()
    private var factsJob: Job? = null

    init {
        viewModelScope.launch {
            ServiceLocator.service.collectLatest { service ->
                if (service == null) return@collectLatest
                refresh(refreshFacts = true)
                while (true) {
                    pollTask()
                    delay(3000)
                    refresh()
                }
            }
        }
    }

    init {
        viewModelScope.launch {
            combine(ServiceLocator.modules.scopeRevision, ServiceLocator.modules.packageRevision) {
                    scope,
                    packages ->
                    scope to packages
                }
                .drop(1)
                .collect { loadFacts() }
        }
    }

    suspend fun refresh(refreshFacts: Boolean = false) {
        daemon
            .getZipModules()
            .onSuccess { modules ->
                _scanFailed.value = false
                val changed =
                    modules.map { it.moduleId to it.revision } !=
                        _modules.value.map { it.moduleId to it.revision }
                _modules.value = modules
                if (changed || refreshFacts) loadFacts()
            }
            .onFailure {
                _scanFailed.value = true
                _error.value = it.message
            }
        _loading.value = false
    }

    /** Read scope after the list appears, once per module and split by target user. */
    private fun loadFacts() {
        factsJob?.cancel()
        val modules = _modules.value
        if (modules.isEmpty()) {
            _facts.value = emptyMap()
            return
        }
        factsJob = viewModelScope.launch {
            try {
                _facts.value =
                    withContext(Dispatchers.IO) {
                        val byPackage =
                            ServiceLocator.apps.getInstalledApps().associateBy {
                                it.packageName to it.userId
                            }
                        val users =
                            daemon.getUsers().getOrNull()?.map { it.id }
                                ?: (byPackage.keys.map { it.second } + 0).distinct()
                        buildMap {
                            modules.forEach { module ->
                                val scope = daemon.getModuleScope(module.moduleId).getOrNull()
                                users.forEach { user ->
                                    // system_server is shared by every user. A ZIP identity is not
                                    // an installed package, so no target is removed as a self hook.
                                    val targets = scope?.filter {
                                        it.userId == user || it.packageName == "system"
                                    }
                                    val apps =
                                        targets?.filter { it.packageName != "system" }.orEmpty()
                                    put(
                                        ModuleKey(module.moduleId, user),
                                        ModuleFacts(
                                            scopeCount = if (targets == null) -1 else apps.size,
                                            scopeFramework =
                                                targets?.any { it.packageName == "system" } == true,
                                            scopePreview =
                                                apps
                                                    .asSequence()
                                                    .mapNotNull {
                                                        byPackage[it.packageName to it.userId]
                                                            ?.applicationInfo
                                                    }
                                                    .take(REACH_PREVIEW_LIMIT)
                                                    .toList(),
                                        ),
                                    )
                                }
                            }
                        }
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logW("zip modules: reading scope previews failed", failure)
            }
        }
    }

    private suspend fun pollTask() {
        val id = saved.get<String>("zipTaskId") ?: return
        val result = daemon.getZipTask(id)
        result.onFailure { _error.value = it.message }
        if (result.isFailure) return
        val task = result.getOrNull()
        if (task == null) {
            saved.remove<String>("zipTaskId")
            _task.value = null
            _error.value = "Import task is no longer available. Import the file again."
        } else {
            _task.value = task
        }
    }

    fun import(uri: Uri, expectedId: String?) {
        if (importRunning || _task.value?.state?.let { it < IManagerService.ZIP_COMMITTED } == true)
            return
        importRunning = true
        _copying.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                val id =
                    withContext(Dispatchers.IO) {
                        val cache =
                            File.createTempFile(
                                "zip-module-",
                                ".zip",
                                ServiceLocator.context.cacheDir,
                            )
                        try {
                            ServiceLocator.context.contentResolver.openInputStream(uri).use { input
                                ->
                                checkNotNull(input) { "Cannot open selected file" }
                                cache.outputStream().use { output ->
                                    val buffer = ByteArray(65536)
                                    var size = 0L
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        size += count
                                        check(size <= 64L * 1024 * 1024) { "ZIP exceeds 64 MiB" }
                                        output.write(buffer, 0, count)
                                    }
                                    output.fd.sync()
                                }
                            }
                            ParcelFileDescriptor.open(cache, ParcelFileDescriptor.MODE_READ_ONLY)
                                .use {
                                    daemon
                                        .stageZipModule(
                                            UUID.randomUUID().toString(),
                                            it,
                                            expectedId,
                                        )
                                        .getOrThrow() ?: error("Import was refused")
                                }
                        } finally {
                            cache.delete()
                        }
                    }
                saved["zipTaskId"] = id
                pollTask()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _error.value = failure.message ?: "Cannot import ZIP"
            } finally {
                _copying.value = false
                importRunning = false
            }
        }
    }

    fun commit() {
        val task = _task.value ?: return
        val next = task.module ?: return
        val previous = _modules.value.firstOrNull { it.moduleId == next.moduleId }
        val action =
            when {
                previous == null ||
                    previous.revision == next.revision ||
                    next.versionCode > previous.versionCode -> IManagerService.ZIP_NORMAL
                next.versionCode == previous.versionCode -> IManagerService.ZIP_REPLACE_SAME_VERSION
                else -> IManagerService.ZIP_ROLLBACK
            }
        viewModelScope.launch {
            if (daemon.commitZipTask(task.taskId, action).getOrDefault(false)) pollTask()
            else _error.value = "Cannot commit this preview. Refresh and import again."
        }
    }

    fun dismissTask() {
        val task = _task.value ?: return
        viewModelScope.launch {
            if (task.state < IManagerService.ZIP_COMMITTED) {
                if (!daemon.cancelZipTask(task.taskId).getOrDefault(false)) return@launch
            }
            saved.remove<String>("zipTaskId")
            _task.value = null
            refresh()
        }
    }

    fun dismissError() {
        _error.value = null
    }

    fun enabled(module: ZipModuleInfo, value: Boolean) = action {
        daemon.setModuleEnabled(module.moduleId, value).getOrThrow()
    }

    fun uninstall(module: ZipModuleInfo) = action {
        daemon.uninstallZipModule(module.moduleId).getOrThrow()
    }

    private fun action(block: suspend () -> Boolean) {
        viewModelScope.launch {
            try {
                check(block()) { "The framework refused this change" }
                refresh()
            } catch (failure: Exception) {
                _error.value = failure.message
            }
        }
    }

    suspend fun scopeApps(): List<AppInfo> =
        withContext(Dispatchers.IO) { ServiceLocator.apps.getInstalledApps() }

    suspend fun users(): List<DeviceUser> = daemon.getUsers().getOrThrow()

    suspend fun scope(moduleId: String): Set<Pair<String, Int>> =
        daemon
            .getModuleScope(moduleId)
            .getOrThrow()
            .orEmpty()
            .map { it.packageName to it.userId }
            .toSet()

    suspend fun saveScope(moduleId: String, scope: Set<Pair<String, Int>>): Boolean {
        val ok =
            daemon
                .setModuleScope(
                    moduleId,
                    scope.map { (name, user) ->
                        ScopeEntry().apply {
                            packageName = name
                            userId = user
                        }
                    },
                )
                .getOrThrow()
        if (ok) {
            ServiceLocator.modules.refresh()
            refresh()
        }
        return ok
    }
}
