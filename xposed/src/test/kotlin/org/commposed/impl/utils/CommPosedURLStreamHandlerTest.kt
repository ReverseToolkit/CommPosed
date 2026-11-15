package org.commposed.impl.utils

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CommPosedURLStreamHandlerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun resourceUrlsAndMetadataDoNotKeepArchiveDescriptors() {
        val jar = temporary.newFile("module.jar")
        JarOutputStream(jar.outputStream()).use {
            it.putNextEntry(JarEntry("assets/中文 %.txt"))
            it.write(byteArrayOf(1, 2, 3))
            it.closeEntry()
        }
        fun descriptors(): Long =
            Files.list(Path.of("/proc/self/fd")).use { files ->
                files
                    .filter {
                        runCatching { Files.readSymbolicLink(it).toString() == jar.absolutePath }
                            .getOrDefault(false)
                    }
                    .count()
            }
        val handler = CommPosedURLStreamHandler(jar.absolutePath)
        val urls =
            (1..500).map {
                assertNull(handler.getEntryUrlOrNull("missing"))
                handler.getEntryUrlOrNull("assets/中文 %.txt")!!
            }
        assertEquals(0L, descriptors())
        urls.forEach {
            val connection = it.openConnection()
            connection.connect()
            assertEquals(3, connection.contentLength)
            assertFalse(connection.useCaches)
        }
        assertEquals(0L, descriptors())
        urls.first().openStream().use { input ->
            assertTrue(descriptors() > 0)
            assertArrayEquals(byteArrayOf(1, 2, 3), input.readBytes())
        }
        assertEquals(0L, descriptors())
    }
}
