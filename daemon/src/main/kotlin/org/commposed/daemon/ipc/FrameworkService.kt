package org.commposed.daemon.ipc

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import io.github.libxposed.service.HookedProcess
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.commposed.daemon.data.ConfigCache
import org.commposed.daemon.data.FileSystem
import org.commposed.daemon.data.ModuleDataStore
import org.commposed.daemon.data.ModuleDatabase
import org.commposed.daemon.system.FIRST_APPLICATION_UID
import org.commposed.daemon.system.MATCH_ALL_FLAGS
import org.commposed.daemon.system.PER_USER_RANGE
import org.commposed.daemon.system.fetchProcesses
import org.commposed.daemon.system.getPackageInfoWithComponents
import org.commposed.daemon.system.packageManager
import org.commposed.daemon.system.userManager
import org.commposed.daemon.utils.InstallerVerifier
import org.commposed.daemon.utils.ObfuscationManager
import org.commposed.daemon.utils.getRealUsers
import org.commposed.ipc.IFrameworkService
import org.commposed.ipc.IProcessChannel
import org.commposed.ipc.LoadedModule
import org.commposed.util.Log

private const val TAG = "CommPosedFrameworkService"

// Hardcoded transaction code from BridgeService
const val BRIDGE_TRANSACTION_CODE =
  ('_'.code shl 24) or ('C'.code shl 16) or ('P'.code shl 8) or '2'.code
const val DEX_TRANSACTION_CODE =
  ('_'.code shl 24) or ('D'.code shl 16) or ('E'.code shl 8) or 'X'.code
const val OBFUSCATION_MAP_TRANSACTION_CODE =
  ('_'.code shl 24) or ('O'.code shl 16) or ('B'.code shl 8) or 'F'.code

/**
 * What an injected process asks the framework for — this project's `IFrameworkService`.
 *
 * Also the daemon's register of which process is running which module, because answering
 * `getModules` is what makes a process a hot reload target for each module returned. See
 * `IFrameworkService.aidl` for who may call what and how a caller is authenticated.
 *
 * Was called `ApplicationService`, which named neither the interface it implements nor anything it
 * does: nothing here is about an `Application`.
 */
object FrameworkService : IFrameworkService.Stub() {

  data class ProcessKey(val uid: Int, val pid: Int)

  private val processes = ConcurrentHashMap<ProcessKey, ProcessInfo>()

  /** One module generation loaded into one process: what a hot reload request addresses. */
  class HotReloadTarget(
    val id: Long,
    val modulePackageName: String,
    val processName: String,
    val uid: Int,
    val pid: Int,
    @Volatile var loadedVersionCode: Long,
    @Volatile var loadedRevision: String?,
    val installId: Long?,
    val hotReloadable: Boolean,
  ) {
    val state = AtomicInteger(HookedProcess.TARGET_STATE_UP_TO_DATE)
    var attempt: Long = 0
  }

  private val hotReloadTargets = ConcurrentHashMap<Long, HotReloadTarget>()

  // Ids are framework-assigned and never reused, as HookedProcess.targetId requires.
  private val nextHotReloadTargetId = AtomicLong(1)

  private class ProcessInfo(val key: ProcessKey, val processName: String, val heartBeat: IBinder) :
    IBinder.DeathRecipient {
    val targetIds = ConcurrentHashMap<String, Long>()
    val dataOwner = java.util.UUID.randomUUID().toString()
    val dataOwners = ConcurrentHashMap.newKeySet<String>()

    @Volatile var hotReloadBinder: IProcessChannel? = null

    init {
      heartBeat.linkToDeath(this, 0)
      processes.put(key, this)?.binderDied()
      if (!heartBeat.isBinderAlive) binderDied()
    }

    override fun binderDied() {
      runCatching { heartBeat.unlinkToDeath(this, 0) }
      processes.remove(key, this)
      dataOwners.forEach { ModuleDataStore.releaseOwner(it) }
      targetIds.values.forEach { hotReloadTargets.remove(it) }
    }
  }

  private fun recordHotReloadTargets(info: ProcessInfo, modules: List<LoadedModule>) {
    for (module in modules) {
      info.targetIds.computeIfAbsent(module.packageName) {
        val id = nextHotReloadTargetId.getAndIncrement()
        hotReloadTargets[id] =
          HotReloadTarget(
            id = id,
            modulePackageName = module.packageName,
            processName = info.processName,
            uid = info.key.uid,
            pid = info.key.pid,
            loadedVersionCode = module.versionCode,
            loadedRevision = module.revision,
            installId =
              if (module.sourceType == 1) ModuleDatabase.moduleRecord(module.packageName)?.mid
              else null,
            // Hot reload is specified only for modules with exactly one Java entry class.
            hotReloadable =
              module.code.moduleClassNames.size == 1 &&
                (module.sourceType != 1 || module.code.nativeLibraryRoot == null),
          )
        id
      }
    }
  }

  /**
   * Whether [userId]'s copy of the module may address [target].
   *
   * One module is one package and one APK, but the copies installed for two users are two apps with
   * two uids and two sets of preferences, and neither has any business reloading the other's
   * processes. `ConfigCache` draws the same line when it decides where a module may be injected at
   * all; this is that boundary applied to reloading what is already there.
   *
   * The carve-out is for the AID_* uids below [FIRST_APPLICATION_UID], and it has to be: a module
   * in any user may take the framework into its scope, and `ModuleDatabase.setModuleScope` stores
   * that row against user 0 whoever asked for it, because system_server is one process for the
   * whole device. Nothing downstream can therefore tell which user requested it - so every user
   * holding the module is equally entitled to the one generation loaded there.
   *
   * Not `uid < PER_USER_RANGE`, which is what this said first: that admits the whole of user 0,
   * every app process on a single-user device, and leaves the check doing nothing at all.
   */
  private fun addressableBy(target: HotReloadTarget, userId: Int): Boolean =
    target.uid < FIRST_APPLICATION_UID || target.uid / PER_USER_RANGE == userId

  // Not filtered to hot-reloadable targets: the AIDL documents this as hooked processes, and one
  // that cannot be reloaded answers UNSUPPORTED rather than disappearing.
  fun getHotReloadTargets(modulePackageName: String, userId: Int): List<HookedProcess> {
    val installedVersion = ConfigCache.state.modules[modulePackageName]
    return hotReloadTargets.values
      .filter { it.modulePackageName == modulePackageName && addressableBy(it, userId) }
      .map { target ->
        HookedProcess().apply {
          targetId = target.id
          uid = target.uid
          pid = target.pid
          processName = target.processName
          state = reportedState(target, installedVersion)
          loadedVersionCode = target.loadedVersionCode
        }
      }
  }

  // RELOADING and FAILED describe the last attempt and outrank a version comparison.
  private fun reportedState(target: HotReloadTarget, installedVersion: LoadedModule?): Int {
    val state = target.state.get()
    if (state != HookedProcess.TARGET_STATE_UP_TO_DATE) return state
    // Zero means unknown, not old; claiming STALE would never be satisfiable by a reload.
    if (target.loadedVersionCode == 0L) return state
    return if (
      installedVersion != null &&
        (if (target.loadedRevision != null) installedVersion.revision != target.loadedRevision
        else installedVersion.versionCode != target.loadedVersionCode)
    ) {
      HookedProcess.TARGET_STATE_STALE
    } else {
      state
    }
  }

  // system_server records its targets before PMS exists, so they start without a version.
  fun backfillLoadedVersions() {
    hotReloadTargets.values
      .filter { it.loadedVersionCode == 0L }
      .forEach { target ->
        ConfigCache.state.modules[target.modulePackageName]
          ?.versionCode
          ?.takeIf { it != 0L }
          ?.let { target.loadedVersionCode = it }
      }
  }

  fun forgetHotReloadTargets(modulePackageName: String) {
    hotReloadTargets.values.removeIf { it.modulePackageName == modulePackageName }
    processes.values.forEach { it.targetIds.remove(modulePackageName) }
  }

  fun staleHotReloadTargets(modulePackageName: String): List<HotReloadTarget> {
    val installedVersion = ConfigCache.state.modules[modulePackageName] ?: return emptyList()
    return hotReloadTargets.values.filter {
      it.modulePackageName == modulePackageName &&
        it.hotReloadable &&
        it.loadedVersionCode != 0L &&
        (if (it.loadedRevision != null) it.loadedRevision != installedVersion.revision
        else it.loadedVersionCode != installedVersion.versionCode)
    }
  }

  fun zipTargets(moduleId: String): List<HotReloadTarget> =
    hotReloadTargets.values.filter {
      it.modulePackageName == moduleId && it.loadedRevision != null
    }

  fun getHotReloadTarget(targetId: Long, modulePackageName: String, userId: Int): HotReloadTarget? =
    hotReloadTargets[targetId]?.takeIf {
      it.modulePackageName == modulePackageName && addressableBy(it, userId)
    }

  /**
   * Whether the process behind [target] is still the registered one.
   *
   * The heartbeat's DeathRecipient is what actually knows a process died. The exception a
   * transaction throws does not: a frozen but perfectly alive target fails a transaction the same
   * way a dead one does, and reporting that as PROCESS_DIED would be a lie the module app has no
   * way to check.
   */
  fun isProcessRegistered(target: HotReloadTarget): Boolean =
    processes.containsKey(ProcessKey(target.uid, target.pid))

  // Reloads are serialized per target, so check and transition must be one atomic step.
  fun beginHotReload(target: HotReloadTarget): Long? =
    synchronized(target) {
      if (target.state.get() == HookedProcess.TARGET_STATE_RELOADING) return@synchronized null
      target.state.set(HookedProcess.TARGET_STATE_RELOADING)
      ++target.attempt
    }

  fun endHotReload(
    target: HotReloadTarget,
    attempt: Long,
    state: Int,
    loadedVersionCode: Long? = null,
    loadedRevision: String? = null,
  ) =
    synchronized(target) {
      if (target.attempt != attempt) return@synchronized
      loadedVersionCode?.let {
        target.loadedVersionCode = it
        target.loadedRevision = loadedRevision
      }
      target.state.set(state)
    }

  fun noteLoadedGeneration(
    target: HotReloadTarget,
    attempt: Long,
    version: Long,
    revision: String?,
  ) =
    synchronized(target) {
      if (target.attempt == attempt) {
        target.loadedVersionCode = version
        target.loadedRevision = revision
      }
    }

  fun getHotReloadBinder(target: HotReloadTarget): IProcessChannel? =
    processes[ProcessKey(target.uid, target.pid)]?.hotReloadBinder

  override fun attachProcessChannel(channel: IProcessChannel) {
    // Synchronous on purpose: a oneway transaction arrives with getCallingPid() == 0, and this
    // registry is keyed on (uid, pid). See the note on the AIDL.
    val info = ensureRegistered()
    info.hotReloadBinder = channel
    Log.d(TAG, "Process channel attached for ${info.processName} (pid=${info.key.pid})")
  }

  override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
    when (code) {
      DEX_TRANSACTION_CODE -> {
        val shm = FileSystem.getPreloadDex(ConfigCache.state.isDexObfuscateEnabled) ?: return false
        reply?.writeNoException()
        reply?.let { shm.writeToParcel(it, 0) }
        reply?.writeLong(shm.size.toLong())
        return true
      }
      OBFUSCATION_MAP_TRANSACTION_CODE -> {
        val obfuscation = ConfigCache.state.isDexObfuscateEnabled
        val signatures = ObfuscationManager.getSignatures()
        reply?.writeNoException()
        reply?.writeInt(signatures.size * 2)
        for ((key, value) in signatures) {
          reply?.writeString(key)
          reply?.writeString(if (obfuscation) value else key)
        }
        return true
      }
    }
    ownedDelivery.set(mutableListOf())
    return try {
      super.onTransact(code, data, reply, flags)
    } finally {
      ownedDelivery.get()?.forEach { code ->
        code.preLoadedDexes.forEach { runCatching { it.close() } }
      }
      ownedDelivery.remove()
    }
  }

  fun registerHeartBeat(uid: Int, pid: Int, processName: String, heartBeat: IBinder): Boolean {
    return runCatching {
        val key = ProcessKey(uid, pid)
        val info = ProcessInfo(key, processName, heartBeat)
        processes[key] === info
      }
      .getOrDefault(false)
  }

  fun hasRegister(uid: Int, pid: Int): Boolean = processes.containsKey(ProcessKey(uid, pid))

  private fun ensureRegistered(): ProcessInfo {
    val key = ProcessKey(getCallingUid(), getCallingPid())
    val info = processes[key]
    if (info == null) {
      Log.w(TAG, "Unauthorized IPC call from uid=${key.uid} pid=${key.pid}")
      throw RemoteException("Not registered")
    }
    return info
  }

  private fun getAllModules(): List<LoadedModule> {
    val info = ensureRegistered()
    if (info.key.uid == Process.SYSTEM_UID && info.processName == "system") {
      return ConfigCache.getModulesForSystemServer()
    }
    if (ManagerService.isRunningManager(getCallingPid(), info.key.uid)) {
      return emptyList()
    }
    return ConfigCache.getModulesForProcess(info.processName, info.key.uid)
  }

  private fun targetPackages(info: ProcessInfo): Set<String> {
    if (info.key.uid == Process.SYSTEM_UID && info.processName == "system") return setOf("system")
    val user = info.key.uid / PER_USER_RANGE
    return runCatching {
        packageManager
          ?.getPackagesForUid(info.key.uid)
          .orEmpty()
          .filter { name ->
            val pkg = packageManager?.getPackageInfoWithComponents(name, MATCH_ALL_FLAGS, user)
            pkg?.applicationInfo?.uid == info.key.uid && info.processName in pkg.fetchProcesses()
          }
          .toSet()
      }
      .getOrDefault(emptySet())
  }

  private fun isGranted(info: ProcessInfo, moduleId: String, targets: Set<String>): Boolean {
    if (processes[info.key] !== info || ModuleDatabase.moduleRecord(moduleId)?.enabled != true)
      return false
    val user = info.key.uid / PER_USER_RANGE
    return ModuleDatabase.getModuleScope(moduleId).orEmpty().any {
      it.userId == user && it.packageName in targets
    }
  }

  private fun prepareDelivery(
    info: ProcessInfo,
    module: LoadedModule,
    targets: Set<String>,
  ): LoadedModule? {
    if (!isGranted(info, module.packageName, targets)) return null
    val record = ModuleDatabase.moduleRecord(module.packageName) ?: return null
    if (
      record.source != module.sourceType ||
        record.revision != module.revision ||
        !isGranted(info, module.packageName, targets)
    )
      return null
    val userId = info.key.uid / PER_USER_RANGE
    val serial =
      if (userId == 0) 0
      else userManager?.getRealUsers()?.firstOrNull { it.id == userId }?.serialNumber ?: return null
    val user = "$userId-$serial"
    val owner = "${info.dataOwner}/${module.packageName}"
    info.dataOwners.add(owner)
    val authenticate = {
      processes[info.key] === info &&
        getCallingUid() == info.key.uid &&
        getCallingPid() == info.key.pid
    }
    return LoadedModule().apply {
      packageName = module.packageName
      sourceType = module.sourceType
      revision = module.revision
      appId = module.appId
      versionCode = module.versionCode
      apkPath = module.apkPath
      applicationInfo = module.applicationInfo
      service = module.service
      if (sourceType == 1) {
        val host = targets.singleOrNull()
        resourceService = ModuleResourceService(packageName, revision!!, authenticate)
        dataService =
          ModuleDataService(
            packageName,
            record.mid,
            user,
            host,
            ModuleDatabase.dataEpoch(record.mid, user),
            host?.let { ModuleDatabase.dataEpoch(record.mid, "$user/$it") },
            owner,
            authenticate,
          ) {
            isGranted(info, module.packageName, targets) &&
              (userId == 0 ||
                userManager?.getRealUsers()?.any { it.id == userId && it.serialNumber == serial } ==
                  true)
          }
      }
      code = ConfigCache.copyCode(module).also { ownedDelivery.get()?.add(it) }
    }
  }

  fun prepareHotReload(target: HotReloadTarget, module: LoadedModule): LoadedModule? {
    val info = processes[ProcessKey(target.uid, target.pid)] ?: return null
    if (
      target.installId != null &&
        target.installId != ModuleDatabase.moduleRecord(module.packageName)?.mid
    )
      return null
    return prepareDelivery(info, module, targetPackages(info))
  }

  private val ownedDelivery = ThreadLocal<MutableList<org.commposed.ipc.ModuleCode>>()

  override fun getModules(): List<LoadedModule> {
    val info = ensureRegistered()
    val targets = targetPackages(info)
    val candidates = getAllModules()
    return try {
      candidates
        .mapNotNull { module ->
          runCatching { prepareDelivery(info, module, targets) }
            .onFailure { Log.e(TAG, "Cannot deliver ${module.packageName}", it) }
            .getOrNull()
        }
        .also { recordHotReloadTargets(info, it) }
    } finally {
      ConfigCache.releaseUncachedCode(candidates)
    }
  }

  override fun isLogMuted(): Boolean = !ManagerService.isVerboseLogEnabled()

  override fun openManagerApk(): ParcelFileDescriptor? {
    ensureRegistered()
    return runCatching {
      // Verify the APK signature before serving it
      InstallerVerifier.verifyInstallerSignature(FileSystem.managerApkPath.toString())
      ParcelFileDescriptor.open(
        FileSystem.managerApkPath.toFile(),
        ParcelFileDescriptor.MODE_READ_ONLY,
      )
    }
      .onFailure { Log.e(TAG, "Failed to open or verify manager APK", it) }
      .getOrNull()
  }

  override fun requestManagerService(): IBinder? {
    val info = ensureRegistered()
    val pid = info.key.pid
    val uid = info.key.uid
    // postStartManager compares the caller against the pid the daemon launched the manager into,
    // so this reports a decision already taken rather than making one. It is its own call because
    // it
    // answers a different question from the one that opens the APK, not because it costs anything.
    if (!ManagerService.postStartManager(pid) && !ConfigCache.isManager(uid)) return null
    return ManagerService.obtainManagerBinder(info.heartBeat, pid, uid)
  }
}
