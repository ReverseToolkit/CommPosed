package org.commposed.daemon.data

import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Semaphore

internal object ModuleFileStatus {
  const val OK = 0
  const val NOT_FOUND = 1
  const val INVALID_PATH = 2
  const val IO_ERROR = 3
  const val BUSY = 4
  const val VERSION_UNAVAILABLE = 5
  const val CONFLICT = 6
  const val QUOTA_EXCEEDED = 7
  const val SNAPSHOT_EXPIRED = 8
  const val REVOKED = 9
  const val AMBIGUOUS_HOST = 10
  const val INVALID_RANGE = 11
}

internal class ModuleFileFailure(val status: Int) : IOException()

/** Only immutable bytes are cached. Arrays crossing a public boundary are copied. */
internal object ModuleByteCache {
  private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
  private var bytes = 0

  @Synchronized fun get(key: String): ByteArray? = entries[key]?.clone()

  @Synchronized
  fun put(key: String, value: ByteArray) {
    entries.remove(key)?.let { bytes -= it.size }
    entries[key] = value.clone()
    bytes += value.size
    val iterator = entries.iterator()
    while (bytes > 16 * 1024 * 1024 && iterator.hasNext()) {
      bytes -= iterator.next().value.size
      iterator.remove()
    }
  }
}

object ModuleResourceStore {
  private val permits = Semaphore(4)

  internal fun resource(
    id: String,
    revision: String,
    path: String,
  ): Pair<ModuleDatabase.ZipVersion, ZipModuleArchive.Resource> {
    if (!ZipModuleArchive.validPath(path)) throw ModuleFileFailure(ModuleFileStatus.INVALID_PATH)
    val version =
      ModuleDatabase.zipVersion(id, revision)
        ?: throw ModuleFileFailure(ModuleFileStatus.VERSION_UNAVAILABLE)
    val resource =
      version.manifest.resources.firstOrNull { it.path == path }
        ?: throw ModuleFileFailure(ModuleFileStatus.NOT_FOUND)
    return version to resource
  }

  internal fun read(
    id: String,
    revision: String,
    path: String,
    offset: Long,
    length: Int,
  ): ByteArray {
    val (version, resource) = resource(id, revision, path)
    if (offset < 0 || offset > resource.size || length !in 1..65536)
      throw ModuleFileFailure(ModuleFileStatus.INVALID_RANGE)
    val size = minOf(length.toLong(), resource.size - offset).toInt()
    if (size == 0) return ByteArray(0)
    val key = "$id/$revision/$path/$offset/$size"
    ModuleByteCache.get(key)?.let {
      return it
    }
    if (!permits.tryAcquire()) throw ModuleFileFailure(ModuleFileStatus.BUSY)
    try {
      val data = ByteArray(size)
      RandomAccessFile(
          checkNotNull(java.io.File(version.path).parentFile).resolve("resources/${resource.blob}"),
          "r",
        )
        .use {
          if (it.length() != resource.size) throw ModuleFileFailure(ModuleFileStatus.IO_ERROR)
          it.seek(offset)
          it.readFully(data)
        }
      ModuleByteCache.put(key, data)
      return data
    } finally {
      permits.release()
    }
  }
}
