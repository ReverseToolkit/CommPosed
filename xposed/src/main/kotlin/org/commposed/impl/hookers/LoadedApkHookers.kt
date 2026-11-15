package org.commposed.impl.hookers

import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap
import org.commposed.util.Utils
import org.commposed.impl.CommPosedLifecycleManager

/** Safe reflection helper */
private inline fun <reified T> Any.getFieldValue(name: String): T? {
    var clazz: Class<*>? = this.javaClass
    while (clazz != null) {
        try {
            val field = clazz.getDeclaredField(name)
            field.isAccessible = true
            return field.get(this) as? T
        } catch (ignored: NoSuchFieldException) {
            clazz = clazz.superclass
        }
    }
    return null
}

/** Centralized helper for determining context details */
private object PackageContextHelper {
    private val activityThreadClass by lazy { Class.forName("android.app.ActivityThread") }
    private val currentPkgMethod by lazy {
        activityThreadClass.getDeclaredMethod("currentPackageName").apply { isAccessible = true }
    }
    private val currentProcMethod by lazy {
        activityThreadClass.getDeclaredMethod("currentProcessName").apply { isAccessible = true }
    }

    data class ContextInfo(
        val packageName: String,
        val processName: String,
        val isFirstPackage: Boolean,
    )

    fun resolve(loadedApk: Any, apkPackageName: String): ContextInfo {
        val boundPackage = currentPkgMethod.invoke(null) as? String
        val boundProcess = currentProcMethod.invoke(null) as? String

        val isFirstPackage =
            boundPackage != null && boundProcess != null && boundPackage == apkPackageName

        val packageName: String
        val processName: String
        if (isFirstPackage) {
            // Both are smart-cast here: `isFirstPackage` is a local val that already carries the
            // null checks, so K2 tracks them through it and the assertions are redundant.
            packageName = boundPackage
            processName = boundProcess
        } else {
            packageName = apkPackageName
            processName = boundPackage ?: apkPackageName
        }

        return ContextInfo(packageName, processName, isFirstPackage)
    }
}

/** Identity-based tracking for LoadedApk instances. */
internal object LoadedApkTracker {
    // Tracks LoadedApk instances that are currently in their initial bootstrap phase
    val activeApks: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
}

/** Tracks and prepares Application instances when their LoadedApk is instantiated. */
object LoadedApkCtorHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        val loadedApk = chain.thisObject ?: return result

        val packageName = loadedApk.getFieldValue<String>("mPackageName") ?: return result

        // OnePlus workaround to avoid custom opt crashing
        val isPreload =
            Throwable().stackTrace.any {
                it.className == "android.app.ActivityThread\$ApplicationThread" &&
                    it.methodName == "schedulePreload"
            }
        if (!isPreload) {
            LoadedApkTracker.activeApks.add(loadedApk)
        }

        return result
    }
}

/** Modern API Phase: onPackageLoaded */
@RequiresApi(Build.VERSION_CODES.P)
object LoadedApkCreateAppFactoryHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val loadedApk = chain.thisObject ?: return chain.proceed()

        // Ensure we only dispatch for instances we are tracking
        if (!LoadedApkTracker.activeApks.contains(loadedApk)) return chain.proceed()

        val appInfo = chain.args[0] as ApplicationInfo
        val defaultClassLoader =
            chain.args[1] as? ClassLoader
                ?: return chain.proceed() // Skip dispatch if there's no ClassLoader

        // Only dispatch if on API 29+ per libxposed API specification
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val apkPackageName =
                loadedApk.getFieldValue<String>("mPackageName") ?: appInfo.packageName
            val ctx = PackageContextHelper.resolve(loadedApk, apkPackageName)

            CommPosedLifecycleManager.dispatchPackageLoaded(
                ctx.packageName,
                appInfo,
                ctx.isFirstPackage,
                defaultClassLoader,
            )
        }

        return chain.proceed()
    }
}

/** Modern API phase: onPackageReady. */
object LoadedApkCreateCLHooker : XposedInterface.Hooker {
    // intercepting createOrUpdateClassLoaderLocked(List<String> addedPaths)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val loadedApk = chain.thisObject ?: return chain.proceed()

        // Proceed: Modern modules need onPackageReady even for Split APKs (args[0] != null)
        val result = chain.proceed()

        try {
            val apkPackageName = loadedApk.getFieldValue<String>("mPackageName") ?: return result
            val appInfo =
                loadedApk.getFieldValue<ApplicationInfo>("mApplicationInfo") ?: return result
            val classLoader = loadedApk.getFieldValue<ClassLoader>("mClassLoader") ?: return result
            val defaultClassLoader =
                loadedApk.getFieldValue<ClassLoader>("mDefaultClassLoader") ?: classLoader

            val ctx = PackageContextHelper.resolve(loadedApk, apkPackageName)

            // Dispatch Modern Lifecycle: onPackageReady
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val appComponentFactory = loadedApk.getFieldValue<Any>("mAppComponentFactory")
                CommPosedLifecycleManager.dispatchPackageReady(
                    ctx.packageName,
                    appInfo,
                    ctx.isFirstPackage,
                    defaultClassLoader,
                    classLoader,
                    appComponentFactory,
                )
            }

        } catch (t: Throwable) {
            Utils.logE("LoadedApkCreateCLHooker failed in post-proceed phase", t)
        } finally {
            // Cleanup: Once the initial load is done, we remove it from activeApks.
            // Subsequent calls (Split APKs) will now be recognized as non-initial loads.
            LoadedApkTracker.activeApks.remove(loadedApk)
        }

        return result
    }
}
