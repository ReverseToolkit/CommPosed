package org.commposed.impl.utils

import android.os.Build
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import hidden.ByteBufferDexClassLoader
import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Enumeration
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import org.commposed.api.ModuleResources
import org.commposed.impl.ModuleResourceClient
import org.commposed.nativebridge.HookBridge
import org.commposed.util.Log

/**
 * Custom ClassLoader for module execution. Utilizes in-memory DEX loading to prevent the need to
 * extract module code to the disk, enhancing both security and performance during the module
 * lifecycle.
 */
class CommPosedModuleClassLoader : ByteBufferDexClassLoader {

    private val apkPath: String
    private val resources: ModuleResources?
    private val nativeLibraryDirs = mutableListOf<File>()

    @RequiresApi(Build.VERSION_CODES.Q)
    private constructor(
        dexBuffers: Array<ByteBuffer>,
        librarySearchPath: String?,
        parent: ClassLoader?,
        apkPath: String,
        resources: ModuleResources?,
    ) : super(dexBuffers, librarySearchPath, parent) {
        this.apkPath = apkPath
        this.resources = resources
        initNativeDirs(librarySearchPath)
    }

    private constructor(
        dexBuffers: Array<ByteBuffer>,
        parent: ClassLoader?,
        apkPath: String,
        resources: ModuleResources?,
        librarySearchPath: String?,
    ) : super(dexBuffers, parent) {
        this.apkPath = apkPath
        this.resources = resources
        initNativeDirs(librarySearchPath)
    }

    private fun initNativeDirs(librarySearchPath: String?) {
        val searchPath = librarySearchPath ?: ""
        nativeLibraryDirs.addAll(splitPaths(searchPath))
        nativeLibraryDirs.addAll(SYSTEM_NATIVE_LIBRARY_DIRS)
    }

    @Throws(ClassNotFoundException::class)
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        findLoadedClass(name)?.let {
            return it
        }

        try {
            return Any::class.java.classLoader!!.loadClass(name)
        } catch (ignored: ClassNotFoundException) {}

        var fromSuper: ClassNotFoundException? = null
        try {
            return findClass(name)
        } catch (ex: ClassNotFoundException) {
            fromSuper = ex
        }

        try {
            return parent?.loadClass(name) ?: throw fromSuper
        } catch (cnfe: ClassNotFoundException) {
            throw fromSuper
        }
    }

    override fun findLibrary(libraryName: String): String? {
        val fileName = System.mapLibraryName(libraryName)
        for (file in nativeLibraryDirs) {
            val path = file.path
            if (path.contains(ZIP_SEPARATOR)) {
                val split = path.split(ZIP_SEPARATOR, limit = 2)
                try {
                    JarFile(split[0]).use { jarFile ->
                        val entryName = "${split[1]}/$fileName"
                        val entry = jarFile.getEntry(entryName)
                        if (entry != null && entry.method == ZipEntry.STORED) {
                            return "${split[0]}$ZIP_SEPARATOR$entryName"
                        }
                    }
                } catch (e: IOException) {
                    Log.e(TAG, "Cannot open ${split[0]}", e)
                }
            } else if (file.isDirectory) {
                val entryPath = File(file, fileName).path
                try {
                    val fd = Os.open(entryPath, OsConstants.O_RDONLY, 0)
                    Os.close(fd)
                    return entryPath
                } catch (ignored: ErrnoException) {}
            }
        }
        return null
    }

    override fun findResource(name: String): URL? {
        (resources as? ModuleResourceClient)?.let {
            return it.url(name)
        }

        return try {
            val urlHandler = CommPosedURLStreamHandler(apkPath)
            urlHandler.getEntryUrlOrNull(name)
        } catch (e: IOException) {
            null
        }
    }

    override fun findResources(name: String): Enumeration<URL> {
        val url = findResource(name)
        val result = if (url != null) listOf(url) else emptyList()
        return Collections.enumeration(result)
    }

    override fun toString(): String {
        return "CommPosedModuleClassLoader[module=$apkPath, ${super.toString()}]"
    }

    companion object {
        private const val TAG = "CommPosedModuleClassLoader"
        private const val ZIP_SEPARATOR = "!/"
        private val SYSTEM_NATIVE_LIBRARY_DIRS = splitPaths(System.getProperty("java.library.path"))

        private fun splitPaths(searchPath: String?): List<File> =
            searchPath?.split(File.pathSeparator)?.filter { it.isNotEmpty() }?.map(::File)
                ?: emptyList()

        @JvmStatic
        fun loadApk(
            apk: String,
            dexes: List<SharedMemory>,
            librarySearchPath: String,
            parent: ClassLoader?,
            resources: ModuleResources? = null,
        ): ClassLoader {
            val buffers = mutableListOf<ByteBuffer>()
            try {
                // A missing secondary DEX invalidates the generation; never load a partial set.
                dexes.forEach { buffers.add(it.mapReadOnly()) }
                val cl =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        CommPosedModuleClassLoader(
                            buffers.toTypedArray(),
                            librarySearchPath,
                            parent,
                            apk,
                            resources,
                        )
                    } else {
                        CommPosedModuleClassLoader(
                            buffers.toTypedArray(),
                            parent,
                            apk,
                            resources,
                            librarySearchPath,
                        )
                    }
                HookBridge.hideClassLoaderDex(cl)
                return cl
            } finally {
                buffers.forEach { buffer ->
                    runCatching { SharedMemory.unmap(buffer) }
                        .onFailure { Log.w(TAG, "Cannot unmap DEX", it) }
                }
                dexes.forEach { dex ->
                    runCatching { dex.close() }.onFailure { Log.w(TAG, "Cannot close DEX", it) }
                }
            }
        }
    }
}
