package org.commposed.daemon.ipc

import org.commposed.daemon.data.ModuleFileFailure
import org.commposed.daemon.data.ModuleFileStatus
import org.commposed.daemon.data.ModuleResourceStore
import org.commposed.ipc.IModuleResourceService
import org.commposed.ipc.ResourceChunk
import org.commposed.ipc.ResourceStat

/** Fixed module/revision and process identity, never a mutable "current module" capability. */
class ModuleResourceService(
  private val moduleId: String,
  private val revision: String,
  private val authorize: () -> Boolean,
) : IModuleResourceService.Stub() {
  private fun authenticate() {
    if (!authorize()) throw SecurityException("Resource capability belongs to another process")
  }

  override fun stat(path: String): ResourceStat {
    authenticate()
    return ResourceStat().apply {
      try {
        val resource = ModuleResourceStore.resource(moduleId, revision, path).second
        status = 0
        size = resource.size
        contentSha256 = resource.sha256
      } catch (failure: ModuleFileFailure) {
        status = failure.status
      } catch (_: Exception) {
        status = ModuleFileStatus.IO_ERROR
      }
    }
  }

  override fun readChunk(path: String, offset: Long, length: Int): ResourceChunk {
    authenticate()
    return ResourceChunk().apply {
      data = byteArrayOf()
      try {
        data = ModuleResourceStore.read(moduleId, revision, path, offset, length)
        status = 0
      } catch (failure: ModuleFileFailure) {
        status = failure.status
      } catch (_: Exception) {
        status = ModuleFileStatus.IO_ERROR
      }
    }
  }
}
