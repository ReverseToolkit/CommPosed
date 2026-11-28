package org.commposed.daemon.data

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.commposed.daemon.utils.getRealUsers
import org.commposed.ipc.IModuleDataListener
import org.commposed.ipc.ModuleDataFile
import org.commposed.ipc.ModuleDataResult

/** Daemon-owned persistent blobs. Logical leases never contain open files. */
object ModuleDataStore {
  private const val USER_QUOTA = 128L * 1024 * 1024
  private const val GLOBAL_QUOTA = 1024L * 1024 * 1024
  private const val IDLE = 5L * 60 * 1000
  private val permits = Semaphore(4)
  private val lock = Any()

  private data class Lease(
    val owner: String,
    val moduleId: String,
    val namespace: ModuleDatabase.DataNamespace,
    val file: ModuleDatabase.DataFile?,
    val path: String,
    val expected: String?,
    val blob: Path,
    val created: Long = System.nanoTime(),
    var touched: Long = System.nanoTime(),
    var size: Long = 0,
  )

  private data class Export(
    val owner: String,
    val moduleId: String,
    val namespace: ModuleDatabase.DataNamespace,
    val directory: Path,
    val size: Long,
    val deadline: Long,
    val granted: () -> Boolean,
  )

  private data class Watch(
    val token: String,
    val owner: String,
    val moduleId: String,
    val namespace: ModuleDatabase.DataNamespace,
    val prefix: String,
    val listener: IModuleDataListener,
    val deathRecipient: IBinder.DeathRecipient,
  ) {
    fun matches(ns: ModuleDatabase.DataNamespace, path: String): Boolean {
      if (namespace != ns) return false
      if (prefix.isEmpty()) return true
      val normalized = prefix.removeSuffix("/")
      return path == normalized || path.startsWith("$normalized/")
    }
  }

  private val exports = mutableMapOf<String, Export>()
  private var exportsInitialized = false
  private val reads = mutableMapOf<String, Lease>()
  private val writes = mutableMapOf<String, Lease>()
  private val watches = mutableMapOf<String, Watch>()
  private var cachedGlobalBytes: Long? = null
  private val cachedUserBytes = mutableMapOf<Path, Long>()
  private val maintenance = Executors.newSingleThreadScheduledExecutor()

  init {
    ZipModuleInstaller.privateDirectory(FileSystem.moduleDataPath)
    synchronized(lock) {
      runCatching { exportRoot() }
      collectUnreferenced()
    }
    maintenance.scheduleWithFixedDelay(
      {
        runCatching {
          synchronized(lock) {
            expire()
            collectUnreferenced()
          }
        }
      },
      1,
      1,
      TimeUnit.MINUTES,
    )
    maintenance.scheduleWithFixedDelay(
      { runCatching { synchronized(lock) { expire() } } }, 10, 10, TimeUnit.SECONDS,
    )
  }

  internal fun result(
    status: Int = 0,
    file: ModuleDatabase.DataFile? = null,
    token: String? = null,
    data: ByteArray = byteArrayOf(),
  ) =
    ModuleDataResult().apply {
      this.status = status
      this.file = file?.parcel()
      this.token = token
      this.data = data
      files = emptyList()
    }

  private fun ModuleDatabase.DataFile.parcel() =
    ModuleDataFile().apply {
      path = this@parcel.path
      size = this@parcel.size
      sha256 = this@parcel.sha256
      version = this@parcel.version
    }

  private fun acquirePermit(): Boolean =
    try {
      permits.tryAcquire(500, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }

  internal fun <T> execute(action: () -> T): T {
    if (!acquirePermit()) throw ModuleFileFailure(ModuleFileStatus.BUSY)
    try {
      return synchronized(lock) {
        expire()
        action()
      }
    } finally {
      permits.release()
    }
  }

  private fun fail(status: Int): Nothing = throw ModuleFileFailure(status)

  private fun checkPath(path: String) {
    if (!ZipModuleArchive.validPath(path)) fail(ModuleFileStatus.INVALID_PATH)
  }

  private fun root(moduleId: String, ns: ModuleDatabase.DataNamespace): Path =
    FileSystem.moduleDataPath.resolve(moduleId).resolve(ns.user).resolve(ns.mid.toString())

  private fun exportRoot(): Path {
    val root = (ConfigCache.state.miscPath ?: ConfigCache.zipNativeBase().parent).resolve("module-exports")
    if (!exportsInitialized) {
      check(!Files.exists(root) || root.toFile().deleteRecursively()) { "Cannot clean old exports" }
      Files.createDirectories(root)
      Os.chmod(root.toString(), 457) // 0711: traversal only, no application enumeration.
      FileSystem.setSelinuxContextRecursive(root, "u:object_r:comm_data:s0")
      exportsInitialized = true
    }
    return root
  }

  private fun exportBytes(moduleId: String? = null, user: String? = null): Long =
    exports.values.filter {
      (moduleId == null || it.moduleId == moduleId) && (user == null || it.namespace.user == user)
    }.sumOf { maxOf(4096L, ((it.size + 4095) / 4096) * 4096) }

  internal fun leaseFile(
    owner: String,
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    path: String,
    uid: Int,
    durationMillis: Long,
    granted: () -> Boolean,
  ): ModuleDataResult {
    checkPath(path)
    if (durationMillis !in 1000L..1_800_000L) fail(ModuleFileStatus.INVALID_RANGE)
    if (exports.size >= 128 || exports.values.count { it.owner == owner } >= 16)
      fail(ModuleFileStatus.BUSY)
    val file = ModuleDatabase.dataFile(ns, path) ?: fail(ModuleFileStatus.NOT_FOUND)
    val cost = maxOf(4096L, ((file.size + 4095) / 4096) * 4096)
    val userRoot = FileSystem.moduleDataPath.resolve(moduleId).resolve(ns.user)
    if (storageBytes(userRoot) + exportBytes(moduleId, ns.user) > USER_QUOTA - cost ||
      storageBytes(FileSystem.moduleDataPath) + exportBytes() > GLOBAL_QUOTA - cost)
      fail(ModuleFileStatus.QUOTA_EXCEEDED)
    val token = UUID.randomUUID().toString()
    val directory = Files.createDirectory(exportRoot().resolve(token))
    val destination = directory.resolve(path.substringAfterLast('/'))
    try {
      Os.chmod(directory.toString(), 448) // 0700 while constructing.
      Files.copy(blob(moduleId, file), destination)
      Os.chown(destination.toString(), 0, uid)
      Os.chmod(destination.toString(), 288) // 0440: root and the authenticated host UID.
      FileSystem.setSelinuxContextRecursive(directory, "u:object_r:comm_data:s0")
      Os.chown(directory.toString(), 0, uid)
      Os.chmod(directory.toString(), 456) // 0710: host can traverse a known lease only.
      exports[token] = Export(owner, moduleId, ns, directory, file.size,
        System.nanoTime() + durationMillis * 1_000_000, granted)
      return result(file = file, token = token).apply {
        exportedPath = destination.toString()
        expiresAtMillis = System.currentTimeMillis() + durationMillis
      }
    } catch (failure: Throwable) {
      directory.toFile().deleteRecursively()
      throw failure
    }
  }

  private fun namespaceRoot(moduleId: String, ns: ModuleDatabase.DataNamespace): Path =
    root(moduleId, ns)
      .resolve(
        if (ns.area == 0) "shared" else "hosts/${ZipModuleArchive.digest(ns.host.toByteArray())}"
      )

  private fun blob(moduleId: String, file: ModuleDatabase.DataFile): Path =
    namespaceRoot(moduleId, file.namespace).resolve("blobs/${file.blob}")

  internal fun stat(ns: ModuleDatabase.DataNamespace, path: String): ModuleDataResult {
    checkPath(path)
    return result(file = ModuleDatabase.dataFile(ns, path) ?: fail(ModuleFileStatus.NOT_FOUND))
  }

  internal fun list(
    ns: ModuleDatabase.DataNamespace,
    prefix: String,
    after: String?,
    limit: Int,
  ): ModuleDataResult {
    if (prefix.isNotEmpty()) checkPath(prefix.removeSuffix("/"))
    if (
      limit !in 1..128 || after != null && after.isNotEmpty() && !ZipModuleArchive.validPath(after)
    )
      fail(ModuleFileStatus.INVALID_RANGE)
    val files = ModuleDatabase.listDataFiles(ns, prefix, after ?: "", limit + 1)
    return result().apply {
      this.files = files.take(limit).map { it.parcel() }
      nextPageToken = if (files.size > limit) files[limit - 1].path else null
    }
  }

  internal fun openRead(
    owner: String,
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    path: String,
  ): ModuleDataResult {
    checkPath(path)
    if (
      reads.size >= 256 ||
        reads.values.count { it.owner.substringBefore('/') == owner.substringBefore('/') } >= 16
    )
      fail(ModuleFileStatus.BUSY)
    val file = ModuleDatabase.dataFile(ns, path) ?: fail(ModuleFileStatus.NOT_FOUND)
    val token = UUID.randomUUID().toString()
    reads[token] = Lease(owner, moduleId, ns, file, path, null, blob(moduleId, file))
    return result(file = file, token = token)
  }

  internal fun read(owner: String, token: String, offset: Long, length: Int): ModuleDataResult {
    val lease =
      reads[token]?.takeIf { it.owner == owner } ?: fail(ModuleFileStatus.SNAPSHOT_EXPIRED)
    val file = lease.file!!
    if (offset < 0 || offset > file.size || length !in 1..65536)
      fail(ModuleFileStatus.INVALID_RANGE)
    lease.touched = System.nanoTime()
    val size = minOf(length.toLong(), file.size - offset).toInt()
    val data = ByteArray(size)
    RandomAccessFile(lease.blob.toFile(), "r").use {
      if (it.length() != file.size) fail(ModuleFileStatus.IO_ERROR)
      it.seek(offset)
      it.readFully(data)
    }
    return result(data = data)
  }

  private fun invalidateStorageCache() {
    cachedGlobalBytes = null
    cachedUserBytes.clear()
  }

  private fun adjustStorageCache(userRoot: Path, delta: Long) {
    cachedGlobalBytes = cachedGlobalBytes?.let { maxOf(0L, it + delta) }
    cachedUserBytes[userRoot]?.let { cachedUserBytes[userRoot] = maxOf(0L, it + delta) }
  }

  // Charge at least one block per blob so empty files cannot bypass disk/inode budgets.
  private fun walkStorageBytes(root: Path): Long =
    if (!Files.exists(root)) 0L
    else
      Files.walk(root).use { paths ->
        paths
          .filter { Files.isRegularFile(it) }
          .mapToLong {
            maxOf(4096L, ((Files.size(it) + 4095) / 4096) * 4096)
          }
          .sum()
      }

  private fun storageBytes(root: Path): Long =
    if (root == FileSystem.moduleDataPath) {
      cachedGlobalBytes ?: walkStorageBytes(root).also { cachedGlobalBytes = it }
    } else {
      cachedUserBytes.getOrPut(root) { walkStorageBytes(root) }
    }

  internal fun beginWrite(
    owner: String,
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    path: String,
    expected: String,
  ): ModuleDataResult {
    checkPath(path)
    if (expected.length > 128) fail(ModuleFileStatus.INVALID_RANGE)
    if (
      writes.size >= 16 ||
        writes.values.count { it.owner.substringBefore('/') == owner.substringBefore('/') } >= 2 ||
        writes.values.count { it.namespace.mid == ns.mid && it.namespace.user == ns.user } >= 4
    )
      fail(ModuleFileStatus.BUSY)
    if ((ModuleDatabase.dataFile(ns, path)?.version ?: "") != expected)
      fail(ModuleFileStatus.CONFLICT)
    val userRoot = FileSystem.moduleDataPath.resolve(moduleId).resolve(ns.user)
    if (
      storageBytes(userRoot) + exportBytes(moduleId, ns.user) > USER_QUOTA - 4096 ||
        storageBytes(FileSystem.moduleDataPath) + exportBytes() > GLOBAL_QUOTA - 4096
    )
      fail(ModuleFileStatus.QUOTA_EXCEEDED)
    val directory = namespaceRoot(moduleId, ns).resolve("staging")
    ZipModuleInstaller.privateDirectory(directory)
    val file = Files.createTempFile(directory, "write-", ".tmp")
    adjustStorageCache(userRoot, 4096L)
    val token = UUID.randomUUID().toString()
    writes[token] = Lease(owner, moduleId, ns, null, path, expected, file)
    return result(token = token)
  }

  internal fun write(
    owner: String,
    token: String,
    offset: Long,
    data: ByteArray,
  ): ModuleDataResult {
    val lease =
      writes[token]?.takeIf { it.owner == owner } ?: fail(ModuleFileStatus.SNAPSHOT_EXPIRED)
    if (offset != lease.size || data.size !in 1..65536) fail(ModuleFileStatus.INVALID_RANGE)
    if (lease.size > ZipModuleArchive.MAX_FILE - data.size) fail(ModuleFileStatus.QUOTA_EXCEEDED)
    val userRoot = FileSystem.moduleDataPath.resolve(lease.moduleId).resolve(lease.namespace.user)
    val oldCost = maxOf(4096L, ((lease.size + 4095) / 4096) * 4096)
    val newCost = maxOf(4096L, ((lease.size + data.size + 4095) / 4096) * 4096)
    val extra = newCost - oldCost
    if (
      storageBytes(userRoot) + exportBytes(lease.moduleId, lease.namespace.user) > USER_QUOTA - extra ||
        storageBytes(FileSystem.moduleDataPath) + exportBytes() > GLOBAL_QUOTA - extra
    )
      fail(ModuleFileStatus.QUOTA_EXCEEDED)
    RandomAccessFile(lease.blob.toFile(), "rw").use {
      if (it.length() != offset) fail(ModuleFileStatus.IO_ERROR)
      try {
        it.seek(offset)
        it.write(data)
      } catch (failure: Exception) {
        it.setLength(offset)
        throw failure
      }
    }
    adjustStorageCache(userRoot, extra)
    lease.size += data.size
    lease.touched = System.nanoTime()
    return result()
  }

  internal fun commit(owner: String, token: String): ModuleDataResult {
    val lease =
      writes[token]?.takeIf { it.owner == owner } ?: fail(ModuleFileStatus.SNAPSHOT_EXPIRED)
    val old = ModuleDatabase.dataFile(lease.namespace, lease.path)
    if ((old?.version ?: "") != lease.expected) fail(ModuleFileStatus.CONFLICT)
    val directory = namespaceRoot(lease.moduleId, lease.namespace).resolve("blobs")
    ZipModuleInstaller.privateDirectory(directory)
    val name = UUID.randomUUID().toString()
    val destination = directory.resolve(name)
    FileOutputStream(lease.blob.toFile(), true).use { it.fd.sync() }
    val file =
      ModuleDatabase.DataFile(
        lease.namespace,
        lease.path,
        name,
        UUID.randomUUID().toString(),
        lease.size,
        ZipModuleArchive.digest(lease.blob.toFile()),
      )
    Files.move(lease.blob, destination, StandardCopyOption.ATOMIC_MOVE)
    try {
      ZipModuleInstaller.syncDirectory(directory)
      if (!ModuleDatabase.putDataFile(file, lease.expected!!)) fail(ModuleFileStatus.CONFLICT)
    } catch (failure: Throwable) {
      Files.deleteIfExists(destination)
      writes.remove(token)
      invalidateStorageCache()
      throw failure
    }
    writes.remove(token)
    if (old != null) deleteUnusedBlob(lease.moduleId, old)
    invalidateStorageCache()
    notifyWatches(lease.namespace, lease.path, file)
    return result(file = file)
  }

  internal fun delete(
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    path: String,
    expected: String,
  ): ModuleDataResult {
    checkPath(path)
    val old = ModuleDatabase.dataFile(ns, path) ?: fail(ModuleFileStatus.NOT_FOUND)
    if (!ModuleDatabase.deleteDataFile(old, expected)) fail(ModuleFileStatus.CONFLICT)
    deleteUnusedBlob(moduleId, old)
    invalidateStorageCache()
    notifyWatches(ns, path, null)
    return result()
  }

  internal fun watch(
    owner: String,
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    prefix: String,
    listener: IModuleDataListener,
  ): ModuleDataResult {
    if (prefix.isNotEmpty()) checkPath(prefix.removeSuffix("/"))
    if (
      watches.size >= 256 ||
        watches.values.count { it.owner.substringBefore('/') == owner.substringBefore('/') } >= 16
    )
      fail(ModuleFileStatus.BUSY)
    val token = UUID.randomUUID().toString()
    val binder = listener.asBinder()
    val death =
      IBinder.DeathRecipient {
        synchronized(lock) { release(owner, token) }
      }
    runCatching { binder.linkToDeath(death, 0) }
      .onFailure { fail(ModuleFileStatus.IO_ERROR) }
    watches[token] = Watch(token, owner, moduleId, ns, prefix, listener, death)
    return result(token = token)
  }

  private fun notifyWatches(
    ns: ModuleDatabase.DataNamespace,
    path: String,
    file: ModuleDatabase.DataFile?,
  ) {
    val matching = watches.values.filter { it.matches(ns, path) }.toList()
    if (matching.isEmpty()) return
    val parcel = file?.parcel()
    for (watch in matching) {
      runCatching { watch.listener.onFileChanged(ns.area, path, parcel) }
        .onFailure { release(watch.owner, watch.token) }
    }
  }

  internal fun release(owner: String, token: String) {
    watches[token]
      ?.takeIf { it.owner == owner }
      ?.let {
        watches.remove(token)
        runCatching { it.listener.asBinder().unlinkToDeath(it.deathRecipient, 0) }
      }
    exports[token]?.takeIf { it.owner == owner }?.let {
      check(!Files.exists(it.directory) || it.directory.toFile().deleteRecursively()) { "Cannot remove export" }
      exports.remove(token)
    }
    writes[token]
      ?.takeIf { it.owner == owner }
      ?.let {
        writes.remove(token)
        Files.deleteIfExists(it.blob)
        invalidateStorageCache()
      }
    reads[token]
      ?.takeIf { it.owner == owner }
      ?.let {
        reads.remove(token)
        if (ModuleDatabase.dataFile(it.namespace, it.path)?.blob != it.file!!.blob) {
          deleteUnusedBlob(it.moduleId, it.file)
          invalidateStorageCache()
        }
      }
  }

  fun releaseOwner(owner: String) =
    synchronized(lock) {
      (watches.filterValues { it.owner == owner }.keys +
          exports.filterValues { it.owner == owner }.keys +
          reads.filterValues { it.owner == owner }.keys +
          writes.filterValues { it.owner == owner }.keys)
        .toList()
        .forEach { release(owner, it) }
    }

  private fun deleteUnusedBlob(moduleId: String, file: ModuleDatabase.DataFile) {
    val path = blob(moduleId, file)
    if (reads.values.none { it.blob == path }) Files.deleteIfExists(path)
  }

  private fun expire() {
    val now = System.nanoTime()
    exports.filterValues { now >= it.deadline || !runCatching { it.granted() }.getOrDefault(false) }.keys.toList().forEach { token ->
      exports[token]?.let { release(it.owner, token) }
    }
    val expired =
      reads
        .filterValues {
          (now - it.touched) / 1_000_000 > IDLE || (now - it.created) / 1_000_000 > 60L * 60 * 1000
        }
        .keys
        .toList() +
        writes
          .filterValues {
            (now - it.touched) / 1_000_000 > IDLE ||
              (now - it.created) / 1_000_000 > 30L * 60 * 1000
          }
          .keys
          .toList()
    expired.forEach { token -> (reads[token] ?: writes[token])?.let { release(it.owner, token) } }
  }

  private fun collectUnreferenced() {
    val referenced = ModuleDatabase.referencedDataBlobs()
    val active = reads.values.mapTo(hashSetOf()) { it.blob } + writes.values.map { it.blob }
    Files.walk(FileSystem.moduleDataPath).use { paths ->
      paths
        .filter { Files.isRegularFile(it) }
        .forEach {
          if (it !in active && it.fileName.toString() !in referenced) Files.deleteIfExists(it)
        }
    }
    invalidateStorageCache()
  }

  fun removeUser(userId: Int) =
    synchronized(lock) {
      if (userId < 0) return@synchronized
      watches.filterValues { it.namespace.user.startsWith("$userId-") }.toMap()
        .forEach { (token, watch) -> release(watch.owner, token) }
      exports.filterValues { it.namespace.user.startsWith("$userId-") }.toMap()
        .forEach { (token, lease) -> release(lease.owner, token) }
      (reads + writes)
        .filterValues { it.namespace.user.startsWith("$userId-") }
        .forEach { (token, lease) -> release(lease.owner, token) }
      ModuleDatabase.removeUserData(userId)
      Files.list(FileSystem.moduleDataPath).use { modules ->
        modules.forEach { module ->
          Files.list(module).use { users ->
            users
              .filter { it.fileName.toString().startsWith("$userId-") }
              .forEach { it.toFile().deleteRecursively() }
          }
        }
      }
      invalidateStorageCache()
      org.commposed.daemon.data.ConfigCache.requestCacheUpdate()
    }

  fun usage(moduleId: String, userId: Int): Long =
    synchronized(lock) {
      if (!ZipModuleArchive.moduleIdPattern.matches(moduleId) || userId < 0) return@synchronized 0L
      val root = FileSystem.moduleDataPath.resolve(moduleId)
      if (!Files.exists(root)) 0L
      else
        Files.list(root).use { users ->
          users
            .filter { it.fileName.toString().startsWith("$userId-") }
            .mapToLong { storageBytes(it) }
            .sum() + exports.values.filter { it.moduleId == moduleId && it.namespace.user.startsWith("$userId-") }.sumOf { maxOf(4096L, ((it.size + 4095) / 4096) * 4096) }
        }
    }

  fun clear(moduleId: String, userId: Int, host: String?): Boolean =
    synchronized(lock) {
      val record =
        ModuleDatabase.moduleRecord(moduleId)?.takeIf { it.source == 1 }
          ?: return@synchronized false
      if (userId < 0) return@synchronized false
      fun matchesHost(ns: ModuleDatabase.DataNamespace) =
        host == null || (ns.area == 1 && ns.host == host)
      watches.filterValues {
        it.namespace.mid == record.mid &&
          it.namespace.user.startsWith("$userId-") &&
          matchesHost(it.namespace)
      }.toMap().forEach { (token, watch) -> release(watch.owner, token) }
      exports.filterValues {
        it.namespace.mid == record.mid &&
          it.namespace.user.startsWith("$userId-") &&
          matchesHost(it.namespace)
      }.toMap().forEach { (token, lease) -> release(lease.owner, token) }
      val affected =
        (reads + writes).filterValues {
          it.namespace.mid == record.mid &&
            it.namespace.user.startsWith("$userId-") &&
            matchesHost(it.namespace)
        }
      affected.forEach { (token, lease) -> release(lease.owner, token) }
      ModuleDatabase.clearData(record.mid, userId, host)
      collectUnreferenced()
      true
    }

  fun removeModule(moduleId: String) =
    synchronized(lock) {
      watches.filterValues { it.moduleId == moduleId }.toMap()
        .forEach { (token, watch) -> release(watch.owner, token) }
      exports.filterValues { it.moduleId == moduleId }.toMap()
        .forEach { (token, lease) -> release(lease.owner, token) }
      (reads + writes)
        .filterValues { it.moduleId == moduleId }
        .forEach { (token, lease) -> release(lease.owner, token) }
      FileSystem.moduleDataPath.resolve(moduleId).toFile().deleteRecursively()
      invalidateStorageCache()
      Unit
    }

  private fun resolveUserIdentity(userId: Int): String? {
    if (userId < 0) return null
    if (userId == 0) return "0-0"
    val serial =
      org.commposed.daemon.system.userManager
        ?.getRealUsers()
        ?.firstOrNull { it.id == userId }
        ?.serialNumber ?: return null
    return "$userId-$serial"
  }

  fun exportArchive(
    moduleId: String,
    userId: Int,
    host: String?,
    outputFd: ParcelFileDescriptor,
  ): Boolean =
    outputFd.use { pfd ->
      runCatching {
          execute {
            val record =
              ModuleDatabase.moduleRecord(moduleId)?.takeIf { it.source == 1 } ?: return@execute false
            if (userId < 0) return@execute false
            val targetHost = host?.trim()?.takeIf { it.isNotEmpty() }
            ZipOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(pfd.fileDescriptor))).use { zip ->
              val manifest =
                JsonObject().apply {
                  addProperty("formatVersion", 1)
                  addProperty("moduleId", moduleId)
                  addProperty("userId", userId)
                  if (targetHost != null) addProperty("host", targetHost)
                }
              zip.putNextEntry(ZipEntry("manifest.json"))
              zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
              zip.closeEntry()

              if (targetHost == null) {
                for (group in PreferenceStore.getModulePrefGroups(moduleId, userId)) {
                  val prefs = PreferenceStore.getEffectiveModulePrefs(moduleId, userId, group)
                  if (prefs.isEmpty()) continue
                  val groupObj = JsonObject()
                  for ((k, v) in prefs) {
                    val entryObj = JsonObject()
                    when (v) {
                      is Boolean -> {
                        entryObj.addProperty("type", "boolean")
                        entryObj.addProperty("value", v)
                      }
                      is Int -> {
                        entryObj.addProperty("type", "int")
                        entryObj.addProperty("value", v)
                      }
                      is Long -> {
                        entryObj.addProperty("type", "long")
                        entryObj.addProperty("value", v)
                      }
                      is Float -> {
                        entryObj.addProperty("type", "float")
                        entryObj.addProperty("value", v)
                      }
                      is String -> {
                        entryObj.addProperty("type", "string")
                        entryObj.addProperty("value", v)
                      }
                      is Set<*> -> {
                        entryObj.addProperty("type", "string_set")
                        val arr = JsonArray()
                        v.forEach { elem -> if (elem != null) arr.add(elem.toString()) }
                        entryObj.add("value", arr)
                      }
                      else -> continue
                    }
                    groupObj.add(k, entryObj)
                  }
                  zip.putNextEntry(ZipEntry("preferences/$group.json"))
                  zip.write(groupObj.toString().toByteArray(Charsets.UTF_8))
                  zip.closeEntry()
                }
              }

              val files = ModuleDatabase.userDataFiles(record.mid, userId, targetHost)
              val buffer = ByteArray(65536)
              for (file in files) {
                val blobFile = blob(moduleId, file).toFile()
                if (!blobFile.isFile) continue
                val entryName =
                  if (file.namespace.area == 0) "shared/${file.path}"
                  else "hosts/${file.namespace.host}/${file.path}"
                zip.putNextEntry(ZipEntry(entryName))
                blobFile.inputStream().use { input ->
                  while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    zip.write(buffer, 0, count)
                  }
                }
                zip.closeEntry()
              }
              zip.finish()
            }
            true
          }
        }
        .getOrDefault(false)
    }

  fun importArchive(
    moduleId: String,
    userId: Int,
    host: String?,
    inputFd: ParcelFileDescriptor,
  ): Boolean =
    inputFd.use { pfd ->
      runCatching {
          execute {
            val record =
              ModuleDatabase.moduleRecord(moduleId)?.takeIf { it.source == 1 } ?: return@execute false
            val userIdentity = resolveUserIdentity(userId) ?: return@execute false
            val targetHost = host?.trim()?.takeIf { it.isNotEmpty() }
            val tempZip = Files.createTempFile(FileSystem.stagingPath, "data-import-", ".zip").toFile()
            try {
              ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(pfd.fileDescriptor)).use { input ->
                tempZip.outputStream().use { output ->
                  val buffer = ByteArray(65536)
                  var total = 0L
                  while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= USER_QUOTA) { "Data archive exceeds quota" }
                    output.write(buffer, 0, count)
                  }
                }
              }
              ZipFile(tempZip).use { zip ->
                val entries = zip.entries().toList()
                check(entries.size <= 4096) { "Too many entries in data archive" }
                zip.getEntry("manifest.json")?.let { manifestEntry ->
                  val root =
                    JsonParser.parseString(
                        zip.getInputStream(manifestEntry).use { it.readBytes().toString(Charsets.UTF_8) }
                      )
                      .asJsonObject
                  val archivedId = root.get("moduleId")?.takeIf { it.isJsonPrimitive }?.asString
                  check(archivedId == null || archivedId == moduleId) {
                    "Archive belongs to $archivedId, expected $moduleId"
                  }
                }
                var expandedTotal = 0L
                val buffer = ByteArray(65536)
                for (entry in entries) {
                  if (entry.isDirectory || entry.name == "manifest.json") continue
                  check(ZipModuleArchive.validPath(entry.name)) { "Invalid archive entry path" }
                  when {
                    entry.name.startsWith("preferences/") && entry.name.endsWith(".json") -> {
                      if (targetHost != null) continue
                      val group = entry.name.removePrefix("preferences/").removeSuffix(".json")
                      check(group.isNotEmpty() && '/' !in group) { "Invalid preference group" }
                      val jsonBytes =
                        zip.getInputStream(entry).use { input ->
                          val out = java.io.ByteArrayOutputStream()
                          while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            check(out.size() <= 65536) { "Preferences entry too large" }
                          }
                          out.toByteArray()
                        }
                      val root = JsonParser.parseString(jsonBytes.toString(Charsets.UTF_8)).asJsonObject
                      val putMap = HashMap<String, Any>()
                      for ((key, elem) in root.entrySet()) {
                        val parsed: Any =
                          if (elem.isJsonObject && elem.asJsonObject.has("type")) {
                            val obj = elem.asJsonObject
                            val v = obj.get("value") ?: continue
                            when (obj.get("type").asString) {
                              "boolean" -> v.asBoolean
                              "int" -> v.asInt
                              "long" -> v.asLong
                              "float" -> v.asFloat
                              "string" -> v.asString
                              "string_set" ->
                                java.util.HashSet(v.asJsonArray.map { it.asString })
                              else -> continue
                            }
                          } else if (elem.isJsonPrimitive) {
                            val p = elem.asJsonPrimitive
                            when {
                              p.isBoolean -> p.asBoolean
                              p.isNumber -> p.asLong
                              else -> p.asString
                            }
                          } else if (elem.isJsonArray) {
                            java.util.HashSet(elem.asJsonArray.map { it.asString })
                          } else continue
                        putMap[key] = parsed
                      }
                      val diff = Bundle().apply { putSerializable("put", putMap) }
                      check(PreferenceStore.applyModulePreferenceDiff(moduleId, userId, group, diff)) {
                        "Rejected preferences for group $group"
                      }
                    }
                    entry.name.startsWith("shared/") -> {
                      if (targetHost != null) continue
                      val logicalPath = entry.name.removePrefix("shared/")
                      checkPath(logicalPath)
                      val ns = ModuleDatabase.DataNamespace(record.mid, userIdentity, 0, "")
                      expandedTotal += importFileEntry(zip, entry, moduleId, ns, logicalPath, expandedTotal)
                    }
                    entry.name.startsWith("hosts/") -> {
                      val rest = entry.name.removePrefix("hosts/")
                      val slash = rest.indexOf('/')
                      check(slash > 0) { "Invalid host data entry" }
                      val entryHost = rest.substring(0, slash)
                      val logicalPath = rest.substring(slash + 1)
                      if (targetHost != null && entryHost != targetHost) continue
                      check(entryHost == "system" || ZipModuleArchive.moduleIdPattern.matches(entryHost)) {
                        "Invalid host package $entryHost"
                      }
                      checkPath(logicalPath)
                      val ns = ModuleDatabase.DataNamespace(record.mid, userIdentity, 1, entryHost)
                      expandedTotal += importFileEntry(zip, entry, moduleId, ns, logicalPath, expandedTotal)
                    }
                  }
                }
              }
              invalidateStorageCache()
              true
            } finally {
              tempZip.delete()
            }
          }
        }
        .getOrDefault(false)
    }

  private fun importFileEntry(
    zip: ZipFile,
    entry: ZipEntry,
    moduleId: String,
    ns: ModuleDatabase.DataNamespace,
    logicalPath: String,
    expandedSoFar: Long,
  ): Long {
    val userRoot = FileSystem.moduleDataPath.resolve(moduleId).resolve(ns.user)
    val stagingDir = namespaceRoot(moduleId, ns).resolve("staging")
    ZipModuleInstaller.privateDirectory(stagingDir)
    val tempFile = Files.createTempFile(stagingDir, "import-", ".tmp")
    try {
      var size = 0L
      val buffer = ByteArray(65536)
      zip.getInputStream(entry).use { input ->
        FileOutputStream(tempFile.toFile()).use { output ->
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            check(size <= ZipModuleArchive.MAX_FILE && expandedSoFar + size <= USER_QUOTA) {
              "Imported file exceeds quota"
            }
            output.write(buffer, 0, count)
          }
          output.fd.sync()
        }
      }
      val cost = maxOf(4096L, ((size + 4095) / 4096) * 4096)
      invalidateStorageCache()
      if (
        storageBytes(userRoot) + exportBytes(moduleId, ns.user) > USER_QUOTA ||
          storageBytes(FileSystem.moduleDataPath) + exportBytes() > GLOBAL_QUOTA
      ) {
        fail(ModuleFileStatus.QUOTA_EXCEEDED)
      }
      val blobsDir = namespaceRoot(moduleId, ns).resolve("blobs")
      ZipModuleInstaller.privateDirectory(blobsDir)
      val blobName = UUID.randomUUID().toString()
      val destination = blobsDir.resolve(blobName)
      val dataFile =
        ModuleDatabase.DataFile(
          ns,
          logicalPath,
          blobName,
          UUID.randomUUID().toString(),
          size,
          ZipModuleArchive.digest(tempFile.toFile()),
        )
      Files.move(tempFile, destination, StandardCopyOption.ATOMIC_MOVE)
      ZipModuleInstaller.syncDirectory(blobsDir)
      val previous = ModuleDatabase.forcePutDataFile(dataFile)
      if (previous != null && previous.blob != blobName) {
        deleteUnusedBlob(moduleId, previous)
      }
      invalidateStorageCache()
      notifyWatches(ns, logicalPath, dataFile)
      return cost
    } finally {
      Files.deleteIfExists(tempFile)
    }
  }
}
