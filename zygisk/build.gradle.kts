import java.security.MessageDigest
import org.apache.commons.codec.binary.Hex
import org.apache.tools.ant.filters.ReplaceTokens

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.ktfmt)
}

ktfmt { kotlinLangStyle() }

@Suppress("UNCHECKED_CAST")
val versionCodeProvider = rootProject.extra["versionCodeProvider"] as Provider<String>
@Suppress("UNCHECKED_CAST")
val versionNameProvider = rootProject.extra["versionNameProvider"] as Provider<String>
@Suppress("UNCHECKED_CAST")
val versionHashProvider = rootProject.extra["versionHashProvider"] as Provider<String>
val injectedPackageName = rootProject.extra["injectedPackageName"] as String
val injectedPackageUid = rootProject.extra["injectedPackageUid"] as Int
val defaultManagerPackageName = rootProject.extra["defaultManagerPackageName"] as String

// Read rather than repeated: the install directory below is named by it, and a copy here that
// drifted from module.prop would push the manager into a directory no daemon is running from.
val moduleId =
    file("$projectDir/module/module.prop")
        .readLines()
        .first { it.startsWith("id=") }
        .removePrefix("id=")
        .trim()

android {
    namespace = "org.commposed"

    defaultConfig {
        multiDexEnabled = false
        buildConfigField("int", "HostPackageUid", "${injectedPackageUid}")
        buildConfigField("String", "InjectedPackageName", """"${injectedPackageName}"""")
        buildConfigField("String", "ManagerPackageName", """"${defaultManagerPackageName}"""")

        val flags =
            listOf(
                "-DINJECTED_PACKAGE_NAME='\"${injectedPackageName}\"'",
                "-DINJECTED_PACKAGE_UID=${injectedPackageUid}",
                "-DMANAGER_PACKAGE_NAME='\"${defaultManagerPackageName}\"'",
            )

        externalNativeBuild {
            cmake {
                cFlags.addAll(flags)
                cppFlags.addAll(flags)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles("proguard-rules.pro")
        }
    }

    externalNativeBuild { cmake { path("src/main/cpp/CMakeLists.txt") } }
}

abstract class Injected @Inject constructor(val moduleDir: String) {
    @get:Inject abstract val factory: ObjectFactory
}

dependencies {
    implementation(projects.hiddenapi.bridge)
    implementation(projects.xposed)
    implementation(projects.services.managerService)
    implementation(projects.services.daemonService)
    compileOnly(libs.androidx.annotation)
    compileOnly(projects.hiddenapi.stubs)
}

val zipAll = tasks.register("zipAll") { group = "CommPosed" }

androidComponents {
    onVariants(selector().all()) { variant ->
        val variantCapped = variant.name.replaceFirstChar { it.uppercase() }
        val variantLowered = variant.name.lowercase()

        // --- Define output locations and file names ---
        // Stage all files in a temporary directory inside 'build' before zipping
        val tempModuleDir = project.layout.buildDirectory.dir("module/${variant.name}")
        val zipFileName =
            "CommPosed-v${versionNameProvider.get()}-${versionCodeProvider.get()}-$variantCapped.zip"

        // Using Sync ensures that stale files from previous runs are removed.
        val prepareModuleFilesTask =
            tasks.register<Sync>("prepareModuleFiles$variantCapped") {
                group = "CommPosed Module Packaging"
                dependsOn(
                    "assemble$variantCapped",
                    ":manager:package$variantCapped",
                    ":daemon:package$variantCapped",
                    ":dex2oat:externalNativeBuild$variantCapped",
                )
                into(tempModuleDir)
                from("${rootProject.projectDir}/README.md")
                from("$projectDir/module") { exclude("module.prop", "action.sh", "daemon") }
                from("$projectDir/module") {
                    include("module.prop")
                    expand(
                        "versionName" to "v${versionNameProvider.get()}",
                        "versionCode" to versionCodeProvider.get(),
                        "versionHash" to versionHashProvider.get(),
                    )
                }
                from("$projectDir/module") {
                    include("action.sh")
                    val tokens =
                        mapOf(
                            "MANAGER_PACKAGE_NAME" to defaultManagerPackageName,
                            "INJECTED_PACKAGE_NAME" to injectedPackageName,
                        )
                    filter<ReplaceTokens>("tokens" to tokens)
                }
                from("$projectDir/module") {
                    include("daemon")
                    val tokens =
                        mapOf("DEBUG" to if (variantLowered == "debug") "true" else "false")
                    filter<ReplaceTokens>("tokens" to tokens)
                }
                from(project(":manager").tasks.getByName("package$variantCapped").outputs) {
                    include("*.apk")
                    rename(".*\\.apk", "manager.apk")
                }
                from(project(":daemon").tasks.getByName("package$variantCapped").outputs) {
                    include("*.apk")
                    rename(".*\\.apk", "daemon.apk")
                }
                into("lib") {
                    val libDir = variantLowered + "/strip${variantCapped}DebugSymbols"
                    from(
                        layout.buildDirectory.dir(
                            "intermediates/stripped_native_libs/$libDir/out/lib"
                        )
                    ) {
                        include("**/libzygisk.so")
                    }
                }
                into("bin") {
                    from(
                        project(":dex2oat")
                            .layout
                            .buildDirectory
                            .dir("intermediates/cmake/$variantLowered/obj")
                    ) {
                        include("**/dex2oat")
                        include("**/liboat_hook.so")
                    }
                }
                val dexOutPath =
                    if (variantLowered == "release")
                        layout.buildDirectory.dir(
                            "intermediates/dex/$variantLowered/minify${variantCapped}WithR8"
                        )
                    else
                        layout.buildDirectory.dir(
                            "intermediates/dex/$variantLowered/mergeDex$variantCapped"
                        )
                into("framework") {
                    from(dexOutPath)
                    rename("classes.dex", "commposed.dex")
                }
                val injected = objects.newInstance<Injected>(tempModuleDir.get().asFile.path)
                doLast {
                    injected.factory.fileTree().from(injected.moduleDir).visit {
                        if (isDirectory) return@visit
                        val md = MessageDigest.getInstance("SHA-256")
                        file.forEachBlock(4096) { bytes, size -> md.update(bytes, 0, size) }
                        File(file.path + ".sha256").writeText(Hex.encodeHexString(md.digest()))
                    }
                }
            }

        val zipTask =
            tasks.register<Zip>("zip${variantCapped}") {
                group = "CommPosed Module Packaging"
                dependsOn(prepareModuleFilesTask)
                archiveFileName = zipFileName
                destinationDirectory = file("$projectDir/release")
                from(tempModuleDir)
            }

        zipAll.configure { dependsOn(zipTask) }

        // A helper function to create installation tasks for different root providers.
        fun createInstallTasks(rootProvider: String, installCli: String) {
            val pushTask =
                tasks.register<Exec>("push${rootProvider}Module${variantCapped}") {
                    group = "Zygisk Module Installation"
                    description =
                        "Pushes the ${variant.name} build to the device for $rootProvider."
                    dependsOn(zipTask)
                    commandLine(
                        "adb",
                        "push",
                        zipTask.get().archiveFile.get().asFile,
                        "/data/local/tmp",
                    )
                }

            val installTask =
                tasks.register<Exec>("install${rootProvider}${variantCapped}") {
                    group = "Zygisk Module Installation"
                    description = "Installs the ${variant.name} build via $rootProvider."
                    dependsOn(pushTask)
                    commandLine(
                        "adb",
                        "shell",
                        "su",
                        "-c",
                        "$installCli /data/local/tmp/$zipFileName",
                    )
                }
            tasks.register<Exec>("install${rootProvider}AndReboot${variantCapped}") {
                group = "Zygisk Module Installation"
                description = "Installs the ${variant.name} build via $rootProvider and reboots."
                dependsOn(installTask)
                commandLine("adb", "reboot")
            }
        }

        // The manager alone, for the edit-build-look loop.
        //
        // Every root provider's install stages into /data/adb/modules_update and lets the next
        // boot promote it, while the daemon resolves the manager APK beside its own - in
        // /data/adb/modules, the live one. So a one-line Compose change costs a reboot. These
        // three put the APK where the daemon reads it and restart the process holding it.
        //
        // Not solved by teaching the daemon to prefer modules_update: that pairs a new manager
        // with the daemon still running from the last boot, which PROTOCOL_VERSION would refuse.
        // A daemon, AIDL or native change still needs a full install and a reboot.
        val pushManagerTask =
            tasks.register<Exec>("pushManagerApk$variantCapped") {
                group = "Zygisk Module Installation"
                description = "Pushes the ${variant.name} manager APK to the device."
                dependsOn(prepareModuleFilesTask)
                commandLine(
                    "adb",
                    "push",
                    tempModuleDir.get().asFile.resolve("manager.apk"),
                    "/data/local/tmp/manager.apk",
                )
            }

        val replaceManagerTask =
            tasks.register<Exec>("replaceManager$variantCapped") {
                group = "Zygisk Module Installation"
                description = "Swaps the live ${variant.name} manager APK for the pushed one."
                dependsOn(pushManagerTask)
                // Written *through* the existing file, so its owner and SELinux label survive:
                // the daemon only reasserts that label at startup, the reboot being avoided.
                // Quoted so the redirection reaches the shell `su` starts: `adb shell` joins
                // its arguments and runs them as `shell`, which cannot create that file.
                //
                // The pushed copy is left where it is when a daemon is being run from
                // /data/local/tmp, because that daemon resolves the manager beside its own class
                // path and would otherwise go on serving the APK from before this task ran.
                commandLine(
                    "adb",
                    "shell",
                    "su",
                    "-c",
                    "'cat /data/local/tmp/manager.apk > /data/adb/modules/$moduleId/manager.apk && " +
                        "{ [ -r /data/local/tmp/daemon.apk ] || rm -f /data/local/tmp/manager.apk; }'",
                )
            }

        // Stopping the host unloads the old APK; the category brings the manager back rather
        // than the host's own activity, as module/action.sh does.
        tasks.register<Exec>("restartManager$variantCapped") {
            group = "Zygisk Module Installation"
            description = "Replaces the live ${variant.name} manager APK and restarts it."
            dependsOn(replaceManagerTask)
            commandLine(
                "adb",
                "shell",
                "su",
                "-c",
                "am force-stop $injectedPackageName; " +
                    "am start -c $defaultManagerPackageName.LAUNCH_MANAGER " +
                    "$injectedPackageName/.BugreportWarningActivity",
            )
        }

        createInstallTasks("Magisk", "magisk --install-module")
        createInstallTasks("Ksu", "ksud module install")
        createInstallTasks("Apatch", "/data/adb/apd module install")
    }
}

evaluationDependsOn(":manager")

evaluationDependsOn(
    ":daemon"
)
