package org.commposed.impl

import java.io.IOException
import org.commposed.ipc.IModuleResourceService
import org.commposed.ipc.ResourceChunk
import org.commposed.ipc.ResourceStat
import org.junit.Assert.*
import org.junit.Test

class ModuleFilesTest {
    @Test
    fun exportedCopiesReleaseOnceAndRetryFailedRelease() {
        var releases = 0
        var deny = false
        val service = java.lang.reflect.Proxy.newProxyInstance(
            org.commposed.ipc.IModuleDataService::class.java.classLoader,
            arrayOf(org.commposed.ipc.IModuleDataService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "leaseFile" -> {
                    assertEquals(1, args!![0])
                    assertEquals("media/image.png", args[1])
                    assertEquals(60000L, args[2])
                    org.commposed.ipc.ModuleDataResult().apply {
                        status = if (deny) 7 else 0
                        token = "lease"
                        exportedPath = "/framework/temporary/image.png"
                        expiresAtMillis = 1234
                    }
                }
                "release" -> {
                    assertEquals("lease", args!![0])
                    releases++
                    if (releases == 1) throw IllegalStateException("disconnected")
                    null
                }
                else -> throw AssertionError("Unexpected call: ${method.name}")
            }
        } as org.commposed.ipc.IModuleDataService
        val data = ModuleStorageClient(service).hostData()
        val lease = data.leaseFile("media/image.png", 60000)
        assertEquals("/framework/temporary/image.png", lease.path)
        assertEquals(1234L, lease.expiresAtMillis)
        assertEquals(0, releases)
        assertThrows(IllegalStateException::class.java) { lease.close() }
        lease.close()
        lease.close()
        assertEquals(2, releases)
        deny = true
        assertThrows(org.commposed.api.ModuleIOException::class.java) {
            data.leaseFile("media/image.png", 60000)
        }
    }

    @Test
    fun resourceUrlReportsLengthWithoutReadingContent() {
        var reads = 0
        var size = 17L
        val service = object : IModuleResourceService {
            override fun asBinder(): android.os.IBinder? = null

            override fun stat(path: String) = ResourceStat().apply {
                status = if (path == "assets/file") 0 else 1
                this.size = size
                contentSha256 = "digest"
            }

            override fun readChunk(path: String, offset: Long, length: Int): ResourceChunk {
                reads++
                throw AssertionError("Metadata access must not read content")
            }
        }
        val client = ModuleResourceClient("test.module", "revision", service)
        val connection = client.url("assets/file")!!.openConnection()
        assertEquals(17L, connection.contentLengthLong)
        assertEquals(17, connection.contentLength)
        assertFalse(connection.useCaches)
        size = Int.MAX_VALUE.toLong() + 1
        val large = client.url("assets/file")!!.openConnection()
        assertEquals(size, large.contentLengthLong)
        assertEquals(-1, large.contentLength)
        assertNull(client.url("assets/missing"))
        assertEquals(0, reads)
    }

    @Test
    fun streamsHaveIndependentPositionsAndDoNotReadUntilNeeded() {
        var calls = 0
        val bytes = ByteArray(180000) { (it % 251).toByte() }
        fun open() =
            ChunkInput(
                bytes.size.toLong(),
                { offset, length ->
                    calls++
                    assertTrue(length <= 65536)
                    bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
                },
            )
        val first = open()
        val second = open()
        assertEquals(0, first.available())
        assertEquals(0, calls)
        assertEquals(70000L, first.skip(70000))
        assertEquals(0, calls)
        assertEquals(bytes[70000].toInt() and 255, first.read())
        assertEquals(65535, first.available())
        assertEquals(bytes[0].toInt() and 255, second.read())
        val tail = first.readBytes()
        assertArrayEquals(bytes.copyOfRange(70001, bytes.size), tail)
        first.close()
        second.close()
        assertThrows(IOException::class.java) { first.read() }
    }

    @Test
    fun eofAndCloseReleaseLeaseOnlyOnce() {
        var released = 0
        val input = ChunkInput(1, { _, _ -> byteArrayOf(7) }, { released++ })
        assertEquals(7, input.read())
        assertEquals(-1, input.read())
        assertEquals(-1, input.read())
        input.close()
        input.close()
        assertEquals(1, released)
    }

    @Test
    fun readFailureIsNotReportedAsEofAndCloseStillReleases() {
        var released = 0
        val failed = ChunkInput(5, { _, _ -> throw IOException("disconnected") }, { released++ })
        assertThrows(IOException::class.java) { failed.read() }
        failed.close()
        assertEquals(1, released)
        val truncated = ChunkInput(5, { _, _ -> byteArrayOf() })
        assertThrows(IOException::class.java) { truncated.read() }
        truncated.close()
    }

    @Test
    fun cacheEnforcesBudgetWithoutSharingMutableArrays() {
        val cache = BoundedByteCache(4, 2)
        val original = byteArrayOf(1, 2)
        cache.put("a", original)
        original[0] = 9
        val returned = cache.get("a")!!
        assertArrayEquals(byteArrayOf(1, 2), returned)
        returned[0] = 8
        assertArrayEquals(byteArrayOf(1, 2), cache.get("a"))
        cache.put("b", byteArrayOf(3, 4))
        cache.get("a")
        cache.put("c", byteArrayOf(5, 6))
        assertNull(cache.get("b"))
        cache.put("huge", ByteArray(5))
        assertNull(cache.get("huge"))
        cache.put("empty1", byteArrayOf())
        cache.put("empty2", byteArrayOf())
        cache.put("empty3", byteArrayOf())
        assertNull(cache.get("a"))
        assertNull(cache.get("empty1"))
    }

    @Test
    fun preferencesAndWatchSupportCasRetryAndLiveReload() {
        var storedBytes = ByteArray(0)
        var storedVersion = ""
        var conflictOnce = true
        var activeListener: org.commposed.ipc.IModuleDataListener? = null
        var releasedWatch = false

        val service =
            java.lang.reflect.Proxy.newProxyInstance(
                org.commposed.ipc.IModuleDataService::class.java.classLoader,
                arrayOf(org.commposed.ipc.IModuleDataService::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "stat" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            if (storedVersion.isEmpty()) {
                                status = 1
                            } else {
                                status = 0
                                file =
                                    org.commposed.ipc.ModuleDataFile().apply {
                                        path = args!![1] as String
                                        size = storedBytes.size.toLong()
                                        sha256 = "sha"
                                        version = storedVersion
                                    }
                            }
                        }
                    "openRead" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            if (storedVersion.isEmpty()) {
                                status = 1
                            } else {
                                status = 0
                                token = "read-token"
                                file =
                                    org.commposed.ipc.ModuleDataFile().apply {
                                        path = args!![1] as String
                                        size = storedBytes.size.toLong()
                                        sha256 = "sha"
                                        version = storedVersion
                                    }
                            }
                        }
                    "read" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            status = 0
                            data = storedBytes
                        }
                    "beginWrite" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            val expected = args!![2] as String
                            if (conflictOnce) {
                                conflictOnce = false
                                storedVersion = "v1"
                                storedBytes = """{"count":5,"flag":false}""".toByteArray()
                            }
                            if (expected != storedVersion) {
                                status = 6 // CONFLICT
                            } else {
                                status = 0
                                token = "write-token"
                            }
                        }
                    "write" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            status = 0
                            storedBytes = args!![2] as ByteArray
                        }
                    "commit" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            status = 0
                            storedVersion = if (storedVersion == "v1") "v2" else "v1"
                            file =
                                org.commposed.ipc.ModuleDataFile().apply {
                                    path = "settings/prefs.json"
                                    size = storedBytes.size.toLong()
                                    sha256 = "sha"
                                    version = storedVersion
                                }
                        }
                    "watch" ->
                        org.commposed.ipc.ModuleDataResult().apply {
                            status = 0
                            token = "watch-token"
                            activeListener = args!![2] as org.commposed.ipc.IModuleDataListener
                        }
                    "release" -> {
                        if (args!![0] == "watch-token") releasedWatch = true
                        null
                    }
                    else -> throw AssertionError("Unexpected method: ${method.name}")
                }
            } as org.commposed.ipc.IModuleDataService

        val data = ModuleStorageClient(service).sharedData()
        val prefs = data.openPreferences("settings/prefs.json")
        assertFalse(prefs.contains("count"))

        // First write encounters a simulated concurrent creation (v1 with count=5) and retries CAS.
        val info =
            prefs.update { editor ->
                editor
                    .putInt("count", prefs.getInt("count", 0) + 10)
                    .putBoolean("flag", true)
                    .putString("name", "CommPosed \"ZIP\"")
                    .putStringSet("tags", setOf("alpha", "beta"))
                    .putDouble("ratio", 1.5)
            }
        assertEquals("v2", info.version)
        assertEquals(15, prefs.getInt("count", 0))
        assertTrue(prefs.getBoolean("flag", false))
        assertEquals("CommPosed \"ZIP\"", prefs.getString("name", null))
        assertEquals(setOf("alpha", "beta"), prefs.getStringSet("tags", null))
        assertEquals(1.5, prefs.getDouble("ratio", 0.0), 1e-6)

        var notified = 0
        val handle = prefs.watch { notified++ }
        storedBytes = """{"count":99,"flag":false}""".toByteArray()
        storedVersion = "v3"
        activeListener!!.onFileChanged(
            0,
            "settings/prefs.json",
            org.commposed.ipc.ModuleDataFile().apply {
                path = "settings/prefs.json"
                size = storedBytes.size.toLong()
                sha256 = "sha"
                version = "v3"
            },
        )
        assertEquals(1, notified)
        assertEquals(99, prefs.getInt("count", 0))
        assertFalse(prefs.getBoolean("flag", true))
        handle.close()
        assertTrue(releasedWatch)
    }
}
