package org.commposed.daemon.data

import android.content.pm.ApplicationInfo
import android.os.SharedMemory
import org.commposed.daemon.ipc.InjectedModuleService
import org.commposed.daemon.utils.ObfuscationManager
import org.commposed.ipc.LoadedModule
import org.commposed.ipc.ModuleCode
import org.commposed.util.Log

internal object ZipModuleRuntime {
  fun load(id: String, obfuscate: Boolean): LoadedModule? {
    val version = ModuleDatabase.zipModule(id) ?: return null
    val manifest = version.manifest
    val dexes = mutableListOf<SharedMemory>()
    try {
      val root = checkNotNull(java.io.File(version.path).parentFile)
      check(manifest.dexCount in 1..16) { "Invalid module DEX count" }
      for (index in 1..manifest.dexCount) {
        val name = if (index == 1) "classes.dex" else "classes$index.dex"
        val file = root.resolve("dex/$name")
        check(file.isFile) { "Missing module DEX" }
        dexes += file.inputStream().use { FileSystem.readDex(it, obfuscate) }
      }
      val signatures = if (obfuscate) ObfuscationManager.getSignatures() else emptyMap()
      val classes =
        manifest.entries.map { name ->
          signatures.entries
            .firstOrNull { name.startsWith(it.key) }
            ?.let { it.value + name.removePrefix(it.key) } ?: name
        }
      return LoadedModule().apply {
        packageName = id
        sourceType = 1
        revision = manifest.revision
        appId = -1
        versionCode = manifest.versionCode
        apkPath = version.path
        applicationInfo =
          ApplicationInfo().apply {
            packageName = id
            nonLocalizedLabel = manifest.name
            uid = -1
          }
        service = InjectedModuleService.forModule(id)
        code =
          ModuleCode().apply {
            preLoadedDexes = dexes
            moduleClassNames = classes
            moduleLibraryNames = manifest.nativeEntries
            targetApiVersion = manifest.targetApiVersion
            autoHotReload = manifest.autoHotReload
            exceptionPassthrough = manifest.exceptionMode == "passthrough"
            nativeLibraryRoot = version.nativeRoot
          }
      }
    } catch (failure: Throwable) {
      dexes.forEach { runCatching { it.close() } }
      Log.e("ZipModuleRuntime", "Cannot load ZIP module $id", failure)
      return null
    }
  }
}
