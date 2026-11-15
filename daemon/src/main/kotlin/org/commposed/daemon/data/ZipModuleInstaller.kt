package org.commposed.daemon.data

import android.os.ParcelFileDescriptor
import android.os.ServiceSpecificException
import android.system.Os
import android.system.OsConstants
import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.commposed.ipc.ZipModuleInstallTask
import org.commposed.util.Log

/** Owns import tasks; validation never executes module code. */
object ZipModuleInstaller {
  private val gson = Gson()
  private val workers = Executors.newFixedThreadPool(2)
  private val maintenance = Executors.newSingleThreadScheduledExecutor()
  private val moduleLocks = Array(32) { Any() }
  private val tasks = linkedMapOf<String, Task>()
  private val diskLock = Any()
  private const val PREPARED_TTL = 30L * 60 * 1000
  private const val RETENTION = 7L * 24 * 60 * 60 * 1000

  private data class Task(
    val id: String,
    val requestId: String,
    val createdAt: Long,
    @Volatile var state: Int = 0,
    var preparedAt: Long = 0,
    @Volatile var bytesCopied: Long = 0,
    var manifest: ZipModuleArchive.Manifest? = null,
    var expected: ModuleDatabase.ModuleRecord? = null,
    var errorCode: String? = null,
    var message: String? = null,
  ) {
    fun row() =
      ModuleDatabase.InstallTaskRow(
        id,
        requestId,
        state,
        createdAt,
        gson.toJson(copy(manifest = manifest?.copy(resources = emptyList()))),
      )
  }

  init {
    privateDirectory(FileSystem.stagingPath)
    privateDirectory(FileSystem.archivesPath)
    for (row in ModuleDatabase.installTasks()) {
      val task = gson.fromJson(row.payload, Task::class.java)
      if (task.state < 4) {
        task.state = 6
        task.errorCode = "INTERRUPTED"
        task.message = "Import interrupted by daemon restart"
        FileSystem.stagingPath.resolve(task.id).toFile().deleteRecursively()
        ModuleDatabase.saveInstallTask(task.row())
      }
      task.manifest = task.manifest?.copy(resources = emptyList())
      tasks[task.id] = task
    }
    // Only versions retired in a previous complete device boot are eligible.
    ModuleDatabase.reclaimableZipVersions().forEach { version ->
      if (
        checkNotNull(File(version.path).parentFile).deleteRecursively() &&
          (version.nativeRoot == null || File(version.nativeRoot).deleteRecursively())
      ) {
        ModuleDatabase.forgetZipVersion(version.manifest.id, version.manifest.revision)
      }
    }
    FileSystem.stagingPath.toFile().listFiles()?.forEach { it.deleteRecursively() }
    cleanOrphans(FileSystem.archivesPath)
    cleanOrphans(ConfigCache.zipNativeBase())
    maintenance.scheduleWithFixedDelay(
      {
        runCatching { expire() }.onFailure { Log.e("ZipInstaller", "Task maintenance failed", it) }
      },
      1,
      1,
      TimeUnit.MINUTES,
    )
  }

  fun initialize() = Unit

  fun moduleLock(id: String): Any =
    moduleLocks[(id.hashCode() and Int.MAX_VALUE) % moduleLocks.size]

  fun privateDirectory(path: Path) {
    val missing = generateSequence(path) { it.parent }.takeWhile { !Files.exists(it) }.toList()
    Files.createDirectories(
      path,
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
    )
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
    missing.asReversed().forEach { created ->
      created.parent?.let(::syncDirectory)
      syncDirectory(created)
    }
  }

  fun syncDirectory(path: Path) {
    check(Files.isDirectory(path))
    val fd = Os.open(path.toString(), OsConstants.O_RDONLY, 0)
    try {
      Os.fsync(fd)
    } finally {
      Os.close(fd)
    }
  }

  private fun syncTreeDirectories(root: Path) {
    Files.walk(root).use { paths ->
      paths
        .filter { Files.isDirectory(it) }
        .sorted(Comparator.reverseOrder())
        .forEach(::syncDirectory)
    }
  }

  private fun cleanOrphans(root: Path) {
    if (!Files.isDirectory(root)) return
    Files.list(root).use { modules ->
      modules
        .filter { Files.isDirectory(it) }
        .forEach { module ->
          Files.list(module).use { revisions ->
            revisions.forEach { revision ->
              if (
                revision.fileName.toString().startsWith(".pending-") ||
                  ModuleDatabase.zipVersion(
                    module.fileName.toString(),
                    revision.fileName.toString(),
                  ) == null
              ) {
                revision.toFile().deleteRecursively()
              }
            }
          }
        }
    }
  }

  fun treeBytes(root: Path): Long =
    if (!Files.exists(root)) 0
    else
      Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
      }

  /** Takes ownership of input, including duplicate, rejection, and enqueue-failure paths. */
  fun stage(requestId: String, input: ParcelFileDescriptor, expectedId: String?): String {
    try {
      require(requestId.length in 1..128 && requestId.none { it.isISOControl() }) {
        "Invalid request id"
      }
      val stat = Os.fstat(input.fileDescriptor)
      require(
        OsConstants.S_ISREG(stat.st_mode) && stat.st_size in 1..ZipModuleArchive.MAX_ARCHIVE
      ) {
        "Expected a bounded regular file"
      }
      require(
        Os.fcntlInt(input.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE ==
          OsConstants.O_RDONLY
      ) {
        "Expected a read-only descriptor"
      }
      Os.lseek(input.fileDescriptor, 0, OsConstants.SEEK_SET)
      val task: Task
      synchronized(this) {
        tasks.values
          .firstOrNull { it.requestId == requestId }
          ?.let {
            input.close()
            return it.id
          }
        if (tasks.values.count { it.state < 4 } >= 2)
          throw ServiceSpecificException(4, "Two imports are already pending")
        task = Task(UUID.randomUUID().toString(), requestId, System.currentTimeMillis())
        ModuleDatabase.saveInstallTask(task.row())
        tasks[task.id] = task
      }
      try {
        workers.execute { validate(task, input, expectedId) }
      } catch (failure: Throwable) {
        fail(task, "ENQUEUE_FAILED", "Cannot schedule import")
        throw failure
      }
      return task.id
    } catch (failure: Throwable) {
      input.close()
      throw failure
    }
  }

  private fun validate(task: Task, input: ParcelFileDescriptor, expectedId: String?) =
    synchronized(diskLock) {
      val directory = FileSystem.stagingPath.resolve(task.id)
      try {
        if (
          storageBytes() >
            ZipModuleArchive.MAX_STORAGE -
              ZipModuleArchive.MAX_ARCHIVE -
              ZipModuleArchive.MAX_EXPANDED
        )
          throw IOException("Module archive storage quota exceeded")
        privateDirectory(directory)
        val archive = directory.resolve("module.zip").toFile()
        ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
          java.io.FileOutputStream(archive).use { output ->
            val buffer = ByteArray(65536)
            while (true) {
              checkActive(task)
              val count = source.read(buffer)
              if (count < 0) break
              task.bytesCopied += count
              if (task.bytesCopied > ZipModuleArchive.MAX_ARCHIVE)
                throw IOException("Archive exceeds size limit")
              output.write(buffer, 0, count)
            }
            output.fd.sync()
          }
        }
        synchronized(this) {
          checkActive(task)
          task.state = 1
          ModuleDatabase.saveInstallTask(task.row())
        }
        val manifest = ZipModuleArchive.validate(archive, directory)
        if (expectedId != null && manifest.id != expectedId)
          throw IOException("Module identity does not match update target")
        val expected = ModuleDatabase.moduleRecord(manifest.id)
        if (expected != null && expected.source != 1)
          throw IOException("Module id is already registered as APK")
        val index = gson.toJson(manifest.resources)
        java.io.FileOutputStream(directory.resolve("resources.index").toFile()).use {
          it.write(index.toByteArray())
          it.fd.sync()
        }
        if (storageBytes() > ZipModuleArchive.MAX_STORAGE)
          throw IOException("Module archive storage quota exceeded")
        synchronized(this) {
          checkActive(task)
          task.manifest = manifest
          task.expected = expected
          task.state = 2
          task.preparedAt = System.currentTimeMillis()
          ModuleDatabase.saveInstallTask(task.row())
        }
      } catch (failure: Throwable) {
        fail(
          task,
          "VALIDATION_FAILED",
          if (failure is IOException)
            failure.message?.replace(FileSystem.basePath.toString(), "<private>")
              ?: "Archive validation failed"
          else "Archive validation failed",
        )
        directory.toFile().deleteRecursively()
      } finally {
        input.close()
      }
    }

  private fun checkActive(task: Task) {
    check(task.state < 4) { "Import cancelled" }
  }

  @Synchronized
  fun get(id: String): ZipModuleInstallTask? =
    tasks[id]?.let { task ->
      ZipModuleInstallTask().apply {
        taskId = task.id
        state = task.state
        bytesCopied = task.bytesCopied
        module =
          task.manifest?.let {
            ModuleDatabase.zipInfo(ModuleDatabase.ZipVersion(it, "", null, task.createdAt))
          }
        errorCode = task.errorCode
        message = task.message
      }
    }

  @Synchronized
  fun commit(id: String, action: Int): Boolean {
    val task = tasks[id] ?: return false
    if (task.state == 4) return true
    if (task.state != 2 || action !in 0..2) return false
    val manifest = task.manifest ?: return false
    val previous = task.expected?.revision?.let { ModuleDatabase.zipVersion(manifest.id, it) }
    if (previous != null && previous.manifest.revision != manifest.revision) {
      val code = previous.manifest.versionCode
      if (
        manifest.versionCode == code && action != 1 ||
          manifest.versionCode < code && action != 2 ||
          manifest.versionCode > code && action != 0
      )
        return false
    }
    task.state = 3
    ModuleDatabase.saveInstallTask(task.row())
    try {
      workers.execute { publish(task) }
    } catch (_: Throwable) {
      fail(task, "ENQUEUE_FAILED", "Cannot schedule commit")
      return false
    }
    return true
  }

  private fun publish(task: Task) =
    synchronized(diskLock) {
      val manifest = task.manifest!!
      val staging = FileSystem.stagingPath.resolve(task.id)
      try {
        val extra = treeBytes(staging) + treeBytes(staging.resolve("lib"))
        if (storageBytes() > ZipModuleArchive.MAX_STORAGE - extra)
          throw IOException("Module archive storage quota exceeded")
        val parent = FileSystem.archivesPath.resolve(manifest.id)
        privateDirectory(parent)
        val target = parent.resolve(manifest.revision)
        // The tmp directory is created on the final filesystem; rename does not cross mounts.
        if (!Files.exists(target)) {
          val temporary = parent.resolve(".pending-${task.id}")
          privateDirectory(temporary)
          try {
            staging.toFile().copyRecursively(temporary.toFile(), overwrite = true)
            Files.walk(temporary).use { paths ->
              paths.forEach { path ->
                if (Files.isDirectory(path)) Os.chmod(path.toString(), 448)
                else {
                  Os.chmod(path.toString(), 384)
                  java.io.FileOutputStream(path.toFile(), true).use { it.fd.sync() }
                }
              }
            }
            syncTreeDirectories(temporary)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(parent)
          } finally {
            temporary.toFile().deleteRecursively()
          }
        }
        check(ZipModuleArchive.digest(target.resolve("module.zip").toFile()) == manifest.revision) {
          "Corrupt module revision"
        }
        val nativeRoot =
          if (manifest.hasNativeLibraries) publishNative(target, manifest, task.id) else null
        synchronized(moduleLock(manifest.id)) {
          val version =
            ModuleDatabase.ZipVersion(
              manifest,
              target.resolve("module.zip").toString(),
              nativeRoot,
              task.createdAt,
            )
          synchronized(this) {
            task.state = 4
            try {
              ModuleDatabase.commitZipVersion(version, task.expected, task.row())
            } catch (failure: Throwable) {
              task.state = 3
              throw failure
            }
          }
        }
        synchronized(this) { task.manifest = manifest.copy(resources = emptyList()) }
      } catch (failure: Throwable) {
        val code = if (failure.message == "STALE_STATE") "STALE_STATE" else "COMMIT_FAILED"
        fail(
          task,
          code,
          if (code == "STALE_STATE") "Module changed after preview; import again"
          else "Cannot publish module files or configuration",
        )
      } finally {
        if (ModuleDatabase.zipVersion(manifest.id, manifest.revision) == null) {
          FileSystem.archivesPath
            .resolve(manifest.id)
            .resolve(manifest.revision)
            .toFile()
            .deleteRecursively()
          ConfigCache.zipNativeBase()
            .resolve(manifest.id)
            .resolve(manifest.revision)
            .toFile()
            .deleteRecursively()
        }
        staging.toFile().deleteRecursively()
      }
    }

  private fun publishNative(
    source: Path,
    manifest: ZipModuleArchive.Manifest,
    taskId: String,
  ): String {
    val parent = ConfigCache.zipNativeBase().resolve(manifest.id)
    Files.createDirectories(parent)
    val target = parent.resolve(manifest.revision)
    if (!Files.exists(target)) {
      val temporary = parent.resolve(".pending-$taskId")
      try {
        check(source.resolve("lib").toFile().copyRecursively(temporary.toFile()))
        FileSystem.setSelinuxContextRecursive(temporary, "u:object_r:comm_data:s0")
        Files.walk(temporary).use { paths ->
          paths.forEach { path ->
            Os.chmod(path.toString(), if (Files.isDirectory(path)) 493 else 420)
            if (Files.isRegularFile(path))
              java.io.FileOutputStream(path.toFile(), true).use { it.fd.sync() }
          }
        }
        syncTreeDirectories(temporary)
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
        syncDirectory(parent)
      } finally {
        temporary.toFile().deleteRecursively()
      }
    }
    Os.chmod(parent.toString(), 493)
    FileSystem.setSelinuxContextRecursive(parent, "u:object_r:comm_data:s0")
    return target.toString()
  }

  private fun storageBytes(): Long =
    treeBytes(FileSystem.archivesPath) +
      treeBytes(FileSystem.stagingPath) +
      (ConfigCache.state.miscPath?.resolve("module-libs")?.let(::treeBytes) ?: 0)

  @Synchronized
  fun cancel(id: String): Boolean {
    val task = tasks[id] ?: return false
    if (task.state == 5) return true
    if (task.state !in 0..2) return false
    val prepared = task.state == 2
    task.state = 5
    ModuleDatabase.saveInstallTask(task.row())
    if (prepared) FileSystem.stagingPath.resolve(id).toFile().deleteRecursively()
    return true
  }

  @Synchronized
  private fun fail(task: Task, code: String, message: String) {
    if (task.state >= 4) return
    task.state = 6
    task.errorCode = code
    task.message = message
    task.manifest = task.manifest?.copy(resources = emptyList())
    ModuleDatabase.saveInstallTask(task.row())
  }

  @Synchronized
  private fun expire() {
    val now = System.currentTimeMillis()
    tasks.values
      .filter { it.state == 2 && now - it.preparedAt > PREPARED_TTL }
      .forEach { cancel(it.id) }
    ModuleDatabase.pruneInstallTasks(now - RETENTION)
    val retained = ModuleDatabase.installTasks().mapTo(hashSetOf()) { it.id }
    tasks.keys.retainAll(retained)
  }

  fun uninstall(id: String): Boolean =
    synchronized(moduleLock(id)) {
      if (!ModuleDatabase.retireZipModule(id)) false
      else {
        ModuleDataStore.removeModule(id)
        true
      }
    }
}
