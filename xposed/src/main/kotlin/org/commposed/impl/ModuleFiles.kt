package org.commposed.impl

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.function.Consumer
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

    override fun updateBytes(
        path: String,
        maxAttempts: Int,
        updater: ModuleDataUpdater,
    ): DataFileInfo? {
        require(maxAttempts in 1..64) { "maxAttempts must be between 1 and 64" }
        repeat(maxAttempts) { attempt ->
            val currentInfo =
                try {
                    stat(path)
                } catch (_: FileNotFoundException) {
                    null
                }
            val currentBytes =
                if (currentInfo == null) null
                else
                    try {
                        readBytes(path)
                    } catch (_: FileNotFoundException) {
                        return@repeat
                    }
            val expectedVersion = currentInfo?.version ?: ModuleData.ABSENT
            val nextBytes = updater.update(currentInfo, currentBytes)
            try {
                return if (nextBytes == null) {
                    if (currentInfo != null) delete(path, expectedVersion)
                    null
                } else {
                    writeBytes(path, nextBytes, expectedVersion)
                }
            } catch (e: ModuleIOException) {
                if (e.status != ModuleIOException.CONFLICT || attempt == maxAttempts - 1) throw e
            } catch (e: FileNotFoundException) {
                if (nextBytes != null || attempt == maxAttempts - 1) throw e
                return null
            }
        }
        throw ModuleIOException(
            ModuleIOException.CONFLICT,
            "CAS update exceeded $maxAttempts attempts",
        )
    }

    private fun createListener(listener: ModuleDataListener): IModuleDataListener =
        try {
            object : IModuleDataListener.Stub() {
                override fun onFileChanged(area: Int, path: String, file: ModuleDataFile?) {
                    listener.onFileChanged(path, file?.info())
                }
            }
        } catch (_: RuntimeException) {
            object : IModuleDataListener {
                override fun asBinder(): android.os.IBinder? = null

                override fun onFileChanged(area: Int, path: String, file: ModuleDataFile?) {
                    listener.onFileChanged(path, file?.info())
                }
            }
        }

    override fun watch(prefix: String, listener: ModuleDataListener): AutoCloseable {
        val callback = createListener(listener)
        val token = request { service.watch(area, prefix, callback) }.token!!
        return object : AutoCloseable {
            private var closed = false

            @Synchronized
            override fun close() {
                if (closed) return
                remoteFileCall { service.release(token) }
                closed = true
            }
        }
    }

    override fun openPreferences(path: String): ModulePreferences =
        ModulePreferencesClient(this, path).also { it.reload() }
}

internal class ModulePreferencesClient(
    private val data: ModuleData,
    private val path: String,
) : ModulePreferences {
    @Volatile private var snapshot: Map<String, Any> = emptyMap()

    override fun getAll(): Map<String, Any> = snapshot

    override fun contains(key: String): Boolean = snapshot.containsKey(key)

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        snapshot[key] as? Boolean ?: defValue

    override fun getInt(key: String, defValue: Int): Int =
        (snapshot[key] as? Number)?.toInt() ?: defValue

    override fun getLong(key: String, defValue: Long): Long =
        (snapshot[key] as? Number)?.toLong() ?: defValue

    override fun getDouble(key: String, defValue: Double): Double =
        (snapshot[key] as? Number)?.toDouble() ?: defValue

    override fun getString(key: String, defValue: String?): String? =
        snapshot[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        (snapshot[key] as? Set<String>)?.let { Collections.unmodifiableSet(LinkedHashSet(it)) }
            ?: defValues

    override fun reload() {
        val bytes =
            try {
                data.readBytes(path)
            } catch (_: FileNotFoundException) {
                snapshot = emptyMap()
                return
            }
        snapshot = Collections.unmodifiableMap(SimpleJsonPrefs.decode(bytes))
    }

    override fun update(mutation: Consumer<ModulePreferences.Editor>): DataFileInfo {
        var committedMap: Map<String, Any> = emptyMap()
        val info =
            data.updateBytes(path, 8) { _, currentBytes ->
                val decoded =
                    if (currentBytes == null) emptyMap() else SimpleJsonPrefs.decode(currentBytes)
                snapshot = Collections.unmodifiableMap(LinkedHashMap(decoded))
                val working = LinkedHashMap<String, Any>(decoded)
                val editor =
                    object : ModulePreferences.Editor {
                        override fun putBoolean(key: String, value: Boolean) = apply {
                            working[key] = value
                        }

                        override fun putInt(key: String, value: Int) = apply {
                            working[key] = value.toLong()
                        }

                        override fun putLong(key: String, value: Long) = apply {
                            working[key] = value
                        }

                        override fun putDouble(key: String, value: Double) = apply {
                            require(value.isFinite()) { "Non-finite double value for $key" }
                            working[key] = value
                        }

                        override fun putString(key: String, value: String?) = apply {
                            if (value == null) working.remove(key) else working[key] = value
                        }

                        override fun putStringSet(key: String, values: Set<String>?) = apply {
                            if (values == null) working.remove(key)
                            else working[key] = Collections.unmodifiableSet(LinkedHashSet(values))
                        }

                        override fun remove(key: String) = apply { working.remove(key) }

                        override fun clear() = apply { working.clear() }
                    }
                mutation.accept(editor)
                committedMap = Collections.unmodifiableMap(LinkedHashMap(working))
                SimpleJsonPrefs.encode(committedMap)
            }!!
        snapshot = committedMap
        return info
    }

    override fun watch(listener: Runnable): AutoCloseable =
        data.watch(path) { changedPath, _ ->
            if (changedPath == path) {
                runCatching { reload() }
                listener.run()
            }
        }
}

internal object SimpleJsonPrefs {
    fun encode(map: Map<String, Any>): ByteArray =
        buildString {
                append('{')
                var first = true
                for ((key, value) in map) {
                    if (!first) append(',')
                    first = false
                    appendString(key)
                    append(':')
                    when (value) {
                        is Boolean -> append(value)
                        is Int,
                        is Long -> append(value)
                        is Number -> {
                            val d = value.toDouble()
                            require(d.isFinite()) { "Non-finite number in preferences" }
                            append(d)
                        }
                        is String -> appendString(value)
                        is Set<*> -> {
                            append('[')
                            var firstElem = true
                            for (elem in value) {
                                if (!firstElem) append(',')
                                firstElem = false
                                appendString(elem.toString())
                            }
                            append(']')
                        }
                        else -> throw IOException("Unsupported preference value type: ${value.javaClass}")
                    }
                }
                append('}')
            }
            .toByteArray(Charsets.UTF_8)

    private fun StringBuilder.appendString(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (ch.code < 0x20) append("\\u%04x".format(ch.code))
                    else append(ch)
            }
        }
        append('"')
    }

    fun decode(bytes: ByteArray): Map<String, Any> {
        val text = bytes.toString(Charsets.UTF_8)
        return Parser(text).parseObject()
    }

    private class Parser(private val s: String) {
        private var i = 0

        private fun skipWs() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        private fun expect(ch: Char) {
            skipWs()
            if (i >= s.length || s[i] != ch) throw IOException("Expected '$ch' at $i")
            i++
        }

        fun parseObject(): Map<String, Any> {
            expect('{')
            val map = LinkedHashMap<String, Any>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                skipWs()
                if (i != s.length) throw IOException("Trailing characters after JSON object")
                return map
            }
            while (true) {
                val key = parseString()
                expect(':')
                val value = parseValue()
                if (value != null) map[key] = value
                skipWs()
                if (i < s.length && s[i] == ',') {
                    i++
                    continue
                }
                expect('}')
                break
            }
            skipWs()
            if (i != s.length) throw IOException("Trailing characters after JSON object")
            return map
        }

        private fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) throw IOException("Unexpected end of JSON")
            return when (s[i]) {
                '"' -> parseString()
                '[' -> parseStringSet()
                't' -> {
                    if (!s.startsWith("true", i)) throw IOException("Invalid token at $i")
                    i += 4
                    true
                }
                'f' -> {
                    if (!s.startsWith("false", i)) throw IOException("Invalid token at $i")
                    i += 5
                    false
                }
                'n' -> {
                    if (!s.startsWith("null", i)) throw IOException("Invalid token at $i")
                    i += 4
                    null
                }
                '-',
                in '0'..'9' -> parseNumber()
                else -> throw IOException("Unexpected character '${s[i]}' at $i")
            }
        }

        private fun parseStringSet(): Set<String> {
            expect('[')
            val set = LinkedHashSet<String>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return Collections.unmodifiableSet(set)
            }
            while (true) {
                set.add(parseString())
                skipWs()
                if (i < s.length && s[i] == ',') {
                    i++
                    continue
                }
                expect(']')
                return Collections.unmodifiableSet(set)
            }
        }

        private fun parseNumber(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            var isFloat = false
            if (i < s.length && s[i] == '.') {
                isFloat = true
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val token = s.substring(start, i)
            return if (isFloat) {
                token.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw IOException("Invalid number '$token'")
            } else {
                token.toLongOrNull() ?: throw IOException("Invalid integer '$token'")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (i < s.length) {
                val ch = s[i++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (i >= s.length) throw IOException("Unterminated escape")
                    when (val esc = s[i++]) {
                        '"',
                        '\\',
                        '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) throw IOException("Invalid unicode escape")
                            val code =
                                s.substring(i, i + 4).toIntOrNull(16)
                                    ?: throw IOException("Invalid unicode escape")
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> throw IOException("Invalid escape '\\$esc'")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IOException("Unterminated string")
        }
    }
}
