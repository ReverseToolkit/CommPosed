plugins { alias(libs.plugins.agp.lib) }

android {
    buildFeatures { aidl = true }

    buildTypes { release { isMinifyEnabled = false } }

    sourceSets {
        named("main") {
            java.directories.addAll(listOf("src/main/java", "../libxposed/service/src/main"))
            aidl.directories.addAll(listOf("src/main/aidl", "../libxposed/interface/src/main/aidl"))
        }
    }

    aidlPackagedList += "org/commposed/ipc/LoadedModule.aidl"
    aidlPackagedList.addAll(listOf(
        "org/commposed/ipc/IModuleResourceService.aidl",
        "org/commposed/ipc/ResourceStat.aidl",
        "org/commposed/ipc/ResourceChunk.aidl",
    ))
    namespace = "org.commposed.daemonservice"
}

dependencies {
    compileOnly(libs.androidx.annotation)
    compileOnly(libs.libxposed.annotation)
    compileOnly(projects.hiddenapi.stubs)
}
