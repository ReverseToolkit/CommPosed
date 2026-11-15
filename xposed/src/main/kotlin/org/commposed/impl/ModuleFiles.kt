package org.commposed.impl

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import org.commposed.api.*
import org.commposed.ipc.*

internal const val MODULE_CHUNK = 65536
private const val MAX_BYTES = 8 * 1024 * 1024
private val resourceBytes = BoundedByteCache(2 * 1024 * 1024, 512)

internal fun checkModuleStatus(status: Int) {
    when (status) {
        0 -> Unit
        1 -> throw FileNotFoundException("Module file does not exist")
        2,
        11 -> throw IllegalArgumentException("Invalid module file path or range")
        else -> throw ModuleIOException(status, "Module file request failed ($status)")
    }
}

private inline fun <T> remoteFileCall(call: () -> T): T =
    try {
        call()
    } catch (e: android.os.RemoteException) {
        throw IOException("Module service disconnected", e)
    }

private fun collectBytes(input: InputStream, size: Long): ByteArray {
    if (size > MAX_BYTES) throw IOException("File exceeds readBytes limit; use a stream")
    return input.use {
        val output = ByteArrayOutputStream(size.toInt())
        val buffer = ByteArray(MODULE_CHUNK)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
}

/** No value here retains a module class loader, entry instance, or open file. */
internal class ModuleResourceClient(
    private val moduleId: String,
    private val revision: String,
    private val service: IModuleResourceService,
) : ModuleResources {
    override fun getModuleId() = moduleId

    override fun getRevision() = revision

    override fun stat(path: String): ResourceInfo = remoteFileCall {
        service.stat(path).let {
            checkModuleStatus(it.status)
            ResourceInfo(path, it.size, it.contentSha256!!)
        }
    }

    override fun readBytes(path: String): ByteArray {
        val info = stat(path)
        if (info.size > MAX_BYTES)
            throw IOException("Resource exceeds readBytes limit; use a stream")
        return collectBytes(openStream(path), info.size)
    }

    override fun openStream(path: String): InputStream {
        val info = stat(path)
        return ChunkInput(
            info.size,
            { offset, length ->
                val key = "$moduleId/$revision/$path/$offset/$length"
                resourceBytes.get(key)
                    ?: remoteFileCall { service.readChunk(path, offset, length) }
                        .let {
                            checkModuleStatus(it.status)
                            resourceBytes.put(key, it.data)
                            it.data
                        }
            },
        )
    }

    fun url(path: String): URL? {
        val info = try {
            stat(path)
        } catch (_: FileNotFoundException) {
            return null
        }
        val encoded = java.net.URI(null, null, "/$path", null).rawPath
        return URL(
            null,
            "commposed-resource://module$encoded",
            object : URLStreamHandler() {
                override fun openConnection(url: URL) =
                    object : URLConnection(url) {
                        override fun connect() {
                            connected = true
                        }

                        override fun getInputStream(): InputStream = openStream(path)

                        override fun getContentLengthLong() = info.size

                        override fun getContentLength() =
                            if (info.size <= Int.MAX_VALUE) info.size.toInt() else -1

                        override fun getUseCaches() = false
                    }
            },
        )
    }
}

internal class ChunkInput(
    private val size: Long,
    private val readChunk: (Long, Int) -> ByteArray,
    private val release: () -> Unit = {},
) : InputStream() {
    private var position = 0L
    private var buffer = ByteArray(0)
    private var cursor = 0
    private var closed = false
    private var released = false

    private fun ensureOpen() {
        if (closed) throw IOException("Stream closed")
    }

    private fun releaseOnce() {
        if (!released) {
            released = true
            release()
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        ensureOpen()
        if (offset < 0 || length < 0 || offset > bytes.size - length)
            throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (position == size) {
            releaseOnce()
            return -1
        }
        if (cursor == buffer.size) {
            buffer = readChunk(position, minOf(MODULE_CHUNK.toLong(), size - position).toInt())
            cursor = 0
            if (
                buffer.isEmpty() ||
                    buffer.size.toLong() > minOf(MODULE_CHUNK.toLong(), size - position)
            )
                throw IOException("Invalid module file chunk")
        }
        val count = minOf(length, buffer.size - cursor)
        buffer.copyInto(bytes, offset, cursor, cursor + count)
        cursor += count
        position += count
        return count
    }

    override fun skip(count: Long): Long {
        ensureOpen()
        val skipped = minOf(maxOf(count, 0), size - position)
        position += skipped
        buffer = ByteArray(0)
        cursor = 0
        return skipped
    }

    override fun available(): Int {
        ensureOpen()
        return buffer.size - cursor
    }

    override fun close() {
        if (closed) return
        closed = true
        buffer = ByteArray(0)
        releaseOnce()
    }
}

internal class ModuleStorageClient(private val service: IModuleDataService) : ModuleStorage {
    override fun sharedData(): ModuleData = ModuleDataClient(service, 0)

    override fun hostData(): ModuleData = ModuleDataClient(service, 1)
}

private class ModuleDataClient(private val service: IModuleDataService, private val area: Int) :
    ModuleData {
    private fun ModuleDataFile.info() = DataFileInfo(path, size, sha256, version)

    private fun request(call: () -> ModuleDataResult): ModuleDataResult =
        remoteFileCall(call).also { checkModuleStatus(it.status) }

    override fun stat(path: String) = request { service.stat(area, path) }.file!!.info()

    override fun list(prefix: String, pageToken: String?, limit: Int): DataFilePage = request {
        service.list(area, prefix, pageToken, limit)
    }
        .let {
            DataFilePage(it.files.map { file -> file.info() }, it.nextPageToken)
        }

    override fun readBytes(path: String): ByteArray {
        val input = openRead(path)
        return try {
            collectBytes(input, input.info.size)
        } finally {
            input.close()
        }
    }

    override fun openRead(path: String): ModuleDataInputStream {
        val result = request { service.openRead(area, path) }
        val info = result.file!!.info()
        val token = result.token!!
        val input =
            ChunkInput(
                info.size,
                { offset, length ->
                    request { service.read(token, offset, length) }.data
                },
                { remoteFileCall { service.release(token) } },
            )
        return object : ModuleDataInputStream() {
            override fun getInfo() = info

            override fun read() = input.read()

            override fun read(bytes: ByteArray, offset: Int, length: Int) =
                input.read(bytes, offset, length)

            override fun skip(count: Long) = input.skip(count)

            override fun available() = input.available()

            override fun close() = input.close()
        }
    }

    override fun writeBytes(path: String, bytes: ByteArray, expectedVersion: String): DataFileInfo {
        if (bytes.size > MAX_BYTES) throw IOException("File exceeds writeBytes limit; use a writer")
        return beginWrite(path, expectedVersion).use {
            it.write(bytes)
            it.commit()
        }
    }

    override fun beginWrite(path: String, expectedVersion: String): ModuleFileWriter {
        val token = request { service.beginWrite(area, path, expectedVersion) }.token!!
        return object : ModuleFileWriter() {
            private var position = 0L
            private var closed = false

            private fun ensureOpen() {
                if (closed) throw IOException("Writer closed")
            }

            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                ensureOpen()
                if (offset < 0 || length < 0 || offset > bytes.size - length)
                    throw IndexOutOfBoundsException()
                var cursor = offset
                while (cursor < offset + length) {
                    val end = minOf(cursor + MODULE_CHUNK, offset + length)
                    request { service.write(token, position, bytes.copyOfRange(cursor, end)) }
                    position += end - cursor
                    cursor = end
                }
            }

            override fun commit(): DataFileInfo {
                ensureOpen()
                val result = request { service.commit(token) }
                closed = true
                return result.file!!.info()
            }

            override fun close() {
                if (closed) return
                closed = true
                remoteFileCall { service.release(token) }
            }
        }
    }

    override fun leaseFile(path: String, durationMillis: Long): ModuleFileLease {
        val result = request { service.leaseFile(area, path, durationMillis) }
        val token = result.token!!
        return object : ModuleFileLease() {
            private var closed = false
            override fun getPath() = result.exportedPath!!
            override fun getExpiresAtMillis() = result.expiresAtMillis
            @Synchronized
            override fun close() {
                if (closed) return
                remoteFileCall { service.release(token) }
                closed = true
            }
        }
    }

    override fun delete(path: String, expectedVersion: String) {
        request { service.delete(area, path, expectedVersion) }
    }
}
