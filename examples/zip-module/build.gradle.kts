plugins { alias(libs.plugins.agp.lib) }

android {
    namespace = "com.example.zipmodule"
    androidResources { enable = false }
}

dependencies {
    compileOnly(projects.xposed)
}

// Package the compiler output directly; no APK/AAR installation is involved.
tasks.register<Exec>("zipModule") {
    dependsOn("bundleLibCompileToJarRelease")
    val archive =
        layout.buildDirectory.file(
            "intermediates/compile_library_classes_jar/release/bundleLibCompileToJarRelease/classes.jar"
        )
    val output = layout.buildDirectory.file("outputs/zip/example-module.zip")
    inputs.file(archive)
    inputs.dir("src/main/module")
    outputs.file(output)
    commandLine(
        "python3",
        rootProject.file("tools/build-zip-module.py"),
        "--classes-jar",
        archive.get().asFile,
        "--module-dir",
        file("src/main/module"),
        "--sdk",
        androidComponents.sdkComponents.sdkDirectory.get().asFile,
        "--build-tools",
        rootProject.extra["androidBuildToolsVersion"] as String,
        "--output",
        output.get().asFile,
    )
}
