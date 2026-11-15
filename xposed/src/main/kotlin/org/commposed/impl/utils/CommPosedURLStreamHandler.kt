package org.commposed.impl.utils

import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.JarURLConnection
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.jar.JarFile
import java.util.zip.ZipEntry

/** APK compatibility URLs retain a path; lookup and connection metadata never retain a file. */
internal class CommPosedURLStreamHandler(private val jarFileName: String) : URLStreamHandler() {
    private val fileUri = File(jarFileName).toURI().toString()

    fun getEntryUrlOrNull(entryName: String): URL? {
        if (!JarFile(jarFileName).use { it.getEntry(entryName) != null }) return null
        val encodedName = URI(null, null, "/$entryName", null).rawPath.removePrefix("/")
        return URL("jar", null, -1, "$fileUri!/$encodedName", this)
    }

    override fun openConnection(url: URL): URLConnection = ClassPathURLConnection(url)

    private inner class ClassPathURLConnection(url: URL) : JarURLConnection(url) {
        private var connectionJarFile: JarFile? = null
        private var jarEntry: ZipEntry? = null
        private var jarInput: InputStream? = null
        private var isClosed = false

        init {
            useCaches = false
        }

        override fun setUseCaches(usecaches: Boolean) {
            super.setUseCaches(false)
        }

        override fun connect() {
            if (isClosed) throw IOException("Connection closed")
            if (!connected) {
                jarEntry =
                    JarFile(jarFileName).use {
                        it.getEntry(entryName) ?: throw FileNotFoundException(entryName)
                    }
                connected = true
            }
        }

        /** APK callers explicitly requesting a JarFile retain the Java API's close obligation. */
        override fun getJarFile(): JarFile {
            connect()
            return connectionJarFile ?: JarFile(jarFileName).also { connectionJarFile = it }
        }

        override fun getInputStream(): InputStream {
            connect()
            jarInput?.let {
                return it
            }
            val jar = JarFile(jarFileName)
            try {
                return object : FilterInputStream(jar.getInputStream(jarEntry)) {
                        override fun close() {
                            if (isClosed) return
                            isClosed = true
                            try {
                                super.close()
                            } finally {
                                try {
                                    jar.close()
                                } finally {
                                    connectionJarFile?.close()
                                }
                            }
                        }
                    }
                    .also { jarInput = it }
            } catch (failure: Throwable) {
                jar.close()
                throw failure
            }
        }

        override fun getContentType(): String =
            guessContentTypeFromName(entryName) ?: "content/unknown"

        override fun getContentLength(): Int =
            try {
                connect()
                jarEntry?.size?.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: -1
            } catch (_: IOException) {
                -1
            }
    }
}
