package org.commposed

import android.annotation.SuppressLint
import android.app.ActivityThread
import android.app.LoadedApk
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.*
import android.os.*
import android.util.AndroidRuntimeException
import android.util.ArrayMap
import android.webkit.WebViewDelegate
import android.webkit.WebViewFactory
import hidden.HiddenApiBridge
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import org.commposed.impl.core.CommPosedServiceClient
import org.commposed.impl.hooks.CommPosedHookBuilder
import org.commposed.ipc.IManagerService
import org.commposed.nativebridge.HookBridge
import org.commposed.util.Utils

/** The "Parasite" logic. Injects the manager APK into a host process (shell). */
@SuppressLint("StaticFieldLeak")
object ParasiticManagerHooker {
    private const val CHROMIUM_WEBVIEW_FACTORY_METHOD = "create"

    private var managerPkgInfo: PackageInfo? = null
    private var managerFd: Int = -1

    var isParasitic = false

    // Manually track Activity states since the system is unaware of our spoofed activities
    private val states = ConcurrentHashMap<String, Bundle>()
    private val persistentStates = ConcurrentHashMap<String, PersistableBundle>()

    private fun logD(msg: String) {
        Utils.logD(
            "ParasiticHooker: pkg=${ActivityThread.currentPackageName()}, prc=${ActivityThread.currentProcessName()} - $msg"
        )
    }

    private fun logE(msg: String, t: Throwable) {
        Utils.logE(
            "ParasiticHooker: pkg=${ActivityThread.currentPackageName()}, prc=${ActivityThread.currentProcessName()} - $msg",
            t,
        )
    }

    /** Constructs a hybrid PackageInfo. Combines the Manager's code with the Host's environment. */
    @Synchronized
    private fun getManagerPkgInfo(appInfo: ApplicationInfo?): PackageInfo? {
        if (managerPkgInfo == null && appInfo != null) {
            runCatching {
                val ctx: Context = ActivityThread.currentActivityThread().systemContext
                var sourcePath = "/proc/self/fd/$managerFd"

                // SDK <= 28 (Android 9) cannot reliably parse APKs via FD paths in all
                // contexts.
                // We copy the APK to the host's cache as a workaround.
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    // The pre-rename name, removed so an upgraded host is not left carrying a
                    // stale copy of the manager in its cache forever.
                    runCatching { File("${appInfo.dataDir}/cache/lsposed.apk").delete() }
                    val dstPath = "${appInfo.dataDir}/cache/commposed-manager.apk"
                    runCatching {
                        FileInputStream(sourcePath).use { input ->
                            FileOutputStream(dstPath).use { output ->
                                input.channel.transferTo(
                                    0,
                                    input.channel.size(),
                                    output.channel,
                                )
                            }
                        }
                        sourcePath = dstPath
                    }
                        .onFailure { logE("Failed to copy parasitic APK", it) }
                }

                val pkgInfo =
                    ctx.packageManager.getPackageArchiveInfo(
                        sourcePath,
                        PackageManager.GET_ACTIVITIES,
                    ) ?: throw RuntimeException("PackageManager failed to parse $sourcePath")

                // Transplant identity: Keep host's paths and UID, swap the code source
                pkgInfo.applicationInfo!!.apply {
                    sourceDir = sourcePath
                    publicSourceDir = sourcePath
                    nativeLibraryDir = appInfo.nativeLibraryDir
                    packageName = appInfo.packageName
                    dataDir = HiddenApiBridge.ApplicationInfo_credentialProtectedDataDir(appInfo)
                    deviceProtectedDataDir = appInfo.deviceProtectedDataDir
                    processName = appInfo.processName
                    uid = appInfo.uid
                    // A14 QPR3 Fix: Ensure the flag for code existence is set
                    flags = flags or ApplicationInfo.FLAG_HAS_CODE

                    HiddenApiBridge.ApplicationInfo_credentialProtectedDataDir(
                        this,
                        HiddenApiBridge.ApplicationInfo_credentialProtectedDataDir(appInfo),
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        HiddenApiBridge.ApplicationInfo_overlayPaths(
                            this,
                            HiddenApiBridge.ApplicationInfo_overlayPaths(appInfo),
                        )
                    }
                    HiddenApiBridge.ApplicationInfo_resourceDirs(
                        this,
                        HiddenApiBridge.ApplicationInfo_resourceDirs(appInfo),
                    )
                }
                managerPkgInfo = pkgInfo
            }
                .onFailure { Utils.logE("Failed to construct manager PkgInfo", it) }
        }
        return managerPkgInfo
    }

    /**
     * Passes the IPC binder to the Manager's internal [Constants] class so it can communicate back
     * to the CommPosed system service.
     */
    private fun sendBinderToManager(classLoader: ClassLoader, binder: IBinder) {
        runCatching {
            val clazz =
                Class.forName(BuildConfig.ManagerPackageName + ".Constants", true, classLoader)
            val ok =
                clazz.getDeclaredMethod("setBinder", IBinder::class.java).invoke(null, binder)
                    as Boolean
            if (!ok) throw RuntimeException("setBinder returned false")
        }
            .onFailure { Utils.logW("Could not send binder to the manager", it) }
    }

    /**
     * Drops any [LoadedApk] the process already holds for [packageName].
     *
     * Some OEM ROMs, reported on HarmonyOS, pre-warm the host process, so a `LoadedApk` built from
     * the stock host APK can already be cached when `bindApplication` arrives.
     * `ActivityThread#getPackageInfo` would then return that instance and keep its original
     * `ApplicationInfo`: its only repair path is guarded by `isLoadedApkResourceDirsUpToDate`,
     * which compares nothing but the resource and overlay directories, and those we copy from the
     * host in [getManagerPkgInfo]. The manager's `sourceDir` would never be picked up.
     *
     * A freshly forked process has an empty cache, which makes this a no-op on most devices. The
     * warning below is therefore also the only evidence that such pre-warming is real.
     */
    private fun evictCachedLoadedApk(packageName: String) {
        runCatching {
            val at = ActivityThread.currentActivityThread()
            for (field in arrayOf("mPackages", "mResourcePackages")) {
                val cache = at.readField(field) as? ArrayMap<*, *>
                if (cache == null) {
                    Utils.logW("ActivityThread#$field is not an ArrayMap, not evicting")
                } else if (cache.remove(packageName) != null) {
                    Utils.logW("Evicted a pre-cached LoadedApk of $packageName from $field")
                }
            }
        }
            .onFailure { logE("Failed to evict the cached LoadedApk of $packageName", it) }
    }

    private fun hookForManager(managerService: IManagerService) {
        hookMethods(ActivityThread::class.java, "handleBindApplication") { chain ->
            val bindData = chain.args[0]!!
            val host = bindData.readField("appInfo") as ApplicationInfo
            getManagerPkgInfo(host)?.applicationInfo?.let { info ->
                evictCachedLoadedApk(host.packageName)
                bindData.writeField("appInfo", info)
            }
            chain.proceed()
        }

        var loaderHandle: XposedInterface.HookHandle? = null
        loaderHandle =
            CommPosedHookBuilder(LoadedApk::class.java.getDeclaredMethod("getClassLoader"))
                .intercept { chain ->
                    val result = chain.proceed()
                    val info = getManagerPkgInfo(null)?.applicationInfo
                    if (info != null && chain.thisObject!!.readField("mApplicationInfo") === info) {
                        val loader = result as ClassLoader
                        val paths =
                            loader.readField("pathList")!!.invokeMethod("getDexPaths") as List<*>
                        if (info.sourceDir !in paths)
                            loader.invokeMethod("addDexPath", info.sourceDir)
                        HookBridge.hideClassLoaderDex(loader)
                        sendBinderToManager(loader, managerService.asBinder())
                        loaderHandle?.unhook()
                    }
                    result
                }

        val recordClass = Class.forName("android.app.ActivityThread\$ActivityClientRecord")
        val activityHooker = XposedInterface.Hooker { chain ->
            val args = chain.args.toTypedArray()
            args.forEachIndexed { index, arg ->
                when (arg) {
                    is ActivityInfo ->
                        getManagerPkgInfo(arg.applicationInfo)?.let { pkg ->
                            pkg.activities
                                ?.find {
                                    it.name == BuildConfig.ManagerPackageName + ".ui.MainActivity"
                                }
                                ?.let { activity ->
                                    activity.applicationInfo = pkg.applicationInfo
                                    args[index] = activity
                                }
                        }
                    is Intent ->
                        arg.component?.let {
                            arg.component =
                                ComponentName(
                                    it.packageName,
                                    BuildConfig.ManagerPackageName + ".ui.MainActivity",
                                )
                        }
                }
            }
            if (chain.executable.name == "scheduleLaunchActivity") {
                val info = args.filterIsInstance<ActivityInfo>().firstOrNull()
                (chain.executable as Method).parameterTypes.forEachIndexed { index, type ->
                    if (type == Bundle::class.java)
                        info?.let { states[it.name] }?.let { args[index] = it }
                    if (type == PersistableBundle::class.java)
                        info?.let { persistentStates[it.name] }?.let { args[index] = it }
                }
            }
            val result = chain.proceed(args)
            if (recordClass.isInstance(chain.thisObject)) {
                args.filterIsInstance<ActivityInfo>().forEach { info ->
                    states[info.name]?.let { chain.thisObject!!.writeField("state", it) }
                    persistentStates[info.name]?.let {
                        chain.thisObject!!.writeField("persistentState", it)
                    }
                }
            }
            result
        }
        recordClass.declaredConstructors.forEach {
            CommPosedHookBuilder(it).intercept(activityHooker)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.O_MR1) {
            hookMethods(
                Class.forName("android.app.ActivityThread\$ApplicationThread"),
                "scheduleLaunchActivity",
                activityHooker,
            )
        }

        hookMethods(ActivityThread::class.java, "handleReceiver") { chain ->
            chain.args.filterIsInstance<BroadcastReceiver.PendingResult>().forEach { it.finish() }
            null
        }

        var originalContext: Context? = null
        hookMethods(ActivityThread::class.java, "installProvider") { chain ->
            val args = chain.args.toTypedArray()
            val contextIndex = args.indexOfFirst { it is Context }
            val context = args.getOrNull(contextIndex) as? Context
            val info = args.filterIsInstance<ProviderInfo>().firstOrNull()
            val pkg = getManagerPkgInfo(null)
            if (context != null && info != null && pkg != null) {
                val managerPackage = pkg.applicationInfo!!.packageName
                if (info.applicationInfo.packageName == managerPackage) {
                    if (originalContext == null) {
                        val originalInfo =
                            ApplicationInfo(info.applicationInfo).apply {
                                packageName = "$managerPackage.origin"
                            }
                        val originalPkg =
                            ActivityThread.currentActivityThread()
                                .getPackageInfoNoCheck(
                                    originalInfo,
                                    HiddenApiBridge.Resources_getCompatibilityInfo(
                                        context.resources
                                    ),
                                )
                        originalPkg.writeField("mPackageName", managerPackage)
                        val contextClass = Class.forName("android.app.ContextImpl")
                        originalContext =
                            contextClass
                                .getDeclaredMethod(
                                    "createAppContext",
                                    ActivityThread::class.java,
                                    LoadedApk::class.java,
                                )
                                .apply { isAccessible = true }
                                .invoke(null, ActivityThread.currentActivityThread(), originalPkg)
                                as Context
                    }
                    args[contextIndex] = originalContext
                }
            }
            chain.proceed(args)
        }

        hookMethods(WebViewFactory::class.java, "getProvider") { _ ->
            val field =
                WebViewFactory::class.java.getDeclaredField("sProviderInstance").apply {
                    isAccessible = true
                }
            field.get(null)
                ?: run {
                    val providerClass =
                        WebViewFactory::class
                            .java
                            .getDeclaredMethod("getProviderClass")
                            .apply { isAccessible = true }
                            .invoke(null) as Class<*>
                    val constructor =
                        WebViewDelegate::class.java.getDeclaredConstructor().apply {
                            isAccessible = true
                        }
                    try {
                        providerClass
                            .getMethod(CHROMIUM_WEBVIEW_FACTORY_METHOD, WebViewDelegate::class.java)
                            .invoke(null, constructor.newInstance())
                            .also { field.set(null, it) }
                    } catch (e: Exception) {
                        throw AndroidRuntimeException(e)
                    }
                }
        }

        val capture = XposedInterface.Hooker { chain ->
            runCatching {
                var record = chain.args[0]
                if (record is IBinder) {
                    record = (chain.thisObject!!.readField("mActivities") as ArrayMap<*, *>)[record]
                }
                if (record != null) {
                    val name =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                            "callActivityOnSaveInstanceState"
                        else "callCallActivityOnSaveInstanceState"
                    chain.thisObject!!.invokeMethod(name, record)
                    val info = record.readField("activityInfo") as ActivityInfo
                    (record.readField("state") as? Bundle)?.let { states[info.name] = it }
                    (record.readField("persistentState") as? PersistableBundle)?.let {
                        persistentStates[info.name] = it
                    }
                }
            }
                .onFailure { logE("Failed to save activity state", it) }
            chain.proceed()
        }
        hookMethods(ActivityThread::class.java, "performStopActivityInner", capture)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.O_MR1) {
            hookMethods(ActivityThread::class.java, "performDestroyActivity", capture)
        }
    }

    /** Entry point. Checks if the current process should host the parasitic manager. */
    @JvmStatic
    fun start(): Boolean {
        return try {
            // Asked first: a process the daemon did not launch the manager into gets null here,
            // and there is no point opening the APK for it.
            val managerBinder = CommPosedServiceClient.requestManagerService() ?: return false
            CommPosedServiceClient.openManagerApk()!!.use { pfd ->
                val managerService = IManagerService.Stub.asInterface(managerBinder)

                if (isParasitic) {
                    managerFd = pfd.detachFd()
                    hookForManager(managerService)
                } else {
                    hookMethods(LoadedApk::class.java, "getClassLoader") { chain ->
                        val result = chain.proceed()
                        val info =
                            chain.thisObject!!.readField("mApplicationInfo") as ApplicationInfo
                        if (info.packageName == BuildConfig.ManagerPackageName) {
                            sendBinderToManager(result as ClassLoader, managerService.asBinder())
                        }
                        result
                    }
                }
                Utils.logD("CommPosed manager injected successfully into process.")
                true
            }
        } catch (e: Throwable) {
            Utils.logE("Parasitic injection failed", e)
            false
        }
    }
}
