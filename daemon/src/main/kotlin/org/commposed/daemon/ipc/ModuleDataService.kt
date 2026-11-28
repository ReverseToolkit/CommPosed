package org.commposed.daemon.ipc

import org.commposed.daemon.data.ModuleDataStore
import org.commposed.daemon.data.ModuleDatabase
import org.commposed.daemon.data.ModuleFileFailure
import org.commposed.daemon.data.ModuleFileStatus
import org.commposed.ipc.IModuleDataService
import org.commposed.ipc.ModuleDataResult

/** Data identity outlives code revisions, but never an uninstall or data clear. */
class ModuleDataService(
  private val moduleId: String,
  private val mid: Long,
  private val user: String,
  private val host: String?,
  private val epoch: String,
  private val hostEpoch: String?,
  private val owner: String,
  private val authenticate: () -> Boolean,
  private val isGranted: () -> Boolean,
) : IModuleDataService.Stub() {
  private fun isEpochValid(area: Int? = null): Boolean {
    if (ModuleDatabase.dataEpoch(mid, user) != epoch) return false
    if (area == 1 && (host == null || ModuleDatabase.dataEpoch(mid, "$user/$host") != hostEpoch))
      return false
    return true
  }

  private fun ns(area: Int): ModuleDatabase.DataNamespace {
    if (area !in 0..1) throw ModuleFileFailure(ModuleFileStatus.INVALID_RANGE)
    if (area == 1 && host == null) throw ModuleFileFailure(ModuleFileStatus.AMBIGUOUS_HOST)
    if (!isEpochValid(area)) throw ModuleFileFailure(ModuleFileStatus.REVOKED)
    return ModuleDatabase.DataNamespace(mid, user, area, if (area == 0) "" else host!!)
  }

  private fun request(action: () -> ModuleDataResult): ModuleDataResult {
    if (!authenticate()) throw SecurityException("Data capability belongs to another process")
    return try {
      ModuleDataStore.execute {
        if (
          ModuleDatabase.moduleRecord(moduleId)?.mid != mid ||
            !isGranted() ||
            !isEpochValid()
        )
          throw ModuleFileFailure(ModuleFileStatus.REVOKED)
        action()
      }
    } catch (failure: ModuleFileFailure) {
      ModuleDataStore.result(failure.status)
    } catch (_: Exception) {
      ModuleDataStore.result(ModuleFileStatus.IO_ERROR)
    }
  }

  override fun stat(area: Int, path: String) = request { ModuleDataStore.stat(ns(area), path) }

  override fun list(area: Int, prefix: String, pageToken: String?, limit: Int) = request {
    ModuleDataStore.list(ns(area), prefix, pageToken, limit)
  }

  override fun openRead(area: Int, path: String) = request {
    ModuleDataStore.openRead(owner, moduleId, ns(area), path)
  }

  override fun read(token: String, offset: Long, length: Int) = request {
    ModuleDataStore.read(owner, token, offset, length)
  }

  override fun beginWrite(area: Int, path: String, expectedVersion: String) = request {
    ModuleDataStore.beginWrite(owner, moduleId, ns(area), path, expectedVersion)
  }

  override fun write(token: String, offset: Long, data: ByteArray) = request {
    ModuleDataStore.write(owner, token, offset, data)
  }

  override fun commit(token: String) = request { ModuleDataStore.commit(owner, token) }

  override fun delete(area: Int, path: String, expectedVersion: String) = request {
    ModuleDataStore.delete(moduleId, ns(area), path, expectedVersion)
  }

  override fun leaseFile(area: Int, path: String, durationMillis: Long) = request {
    val namespace = ns(area)
    ModuleDataStore.leaseFile(owner, moduleId, namespace, path, getCallingUid(), durationMillis) {
      ModuleDatabase.moduleRecord(moduleId)?.mid == mid && isGranted() && isEpochValid(area)
    }
  }

  override fun watch(
    area: Int,
    prefix: String,
    listener: org.commposed.ipc.IModuleDataListener,
  ) = request {
    ModuleDataStore.watch(owner, moduleId, ns(area), prefix, listener)
  }

  override fun release(token: String) {
    if (!authenticate()) throw SecurityException("Data capability belongs to another process")
    ModuleDataStore.execute { ModuleDataStore.release(owner, token) }
  }
}
