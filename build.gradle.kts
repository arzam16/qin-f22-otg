plugins {
    id("com.android.application") version "8.7.3" apply false
}

fun readModuleVersion(): String {
    val prop = rootProject.layout.projectDirectory.file("magisk-module/payload/module.prop").asFile
    if (!prop.isFile) {
        throw GradleException("Missing ${prop}; cannot determine module version")
    }
    for (line in prop.readLines()) {
        val clean = line.removeSuffix("\r")
        if (clean.startsWith("version=")) {
            return clean.substringAfter("version=")
        }
    }
    throw GradleException("No version= entry in ${prop}")
}

val appApkPath = rootProject.layout.projectDirectory
    .file("app/build/outputs/apk/release/qin-otg-tile-1.0.apk")

tasks.register("buildApp") {
    group = "build"
    description = "Assemble the signed release companion app APK"
    dependsOn(":app:assembleRelease")
    doLast {
        println("buildApp output: ${appApkPath.asFile}")
    }
}

tasks.register("buildModule") {
    group = "build"
    description = "Build the Magisk module-only zip (no companion app APK)"
    dependsOn(":magisk-module:packageModule")
    doLast {
        val version = readModuleVersion()
        val zip = rootProject.layout.projectDirectory
            .file("magisk-module/build/dist/qin-otg-magisk-$version.zip").asFile
        println("buildModule output: $zip")
    }
}

tasks.register("buildBundle") {
    group = "build"
    description = "Build the bundled Magisk module zip with companion app APK"
    dependsOn(":magisk-module:packageBundledModule")
    doLast {
        val version = readModuleVersion()
        val zip = rootProject.layout.projectDirectory
            .file("magisk-module/build/dist/qin-otg-magisk-$version-bundled.zip").asFile
        println("buildBundle output: $zip")
    }
}

tasks.register("testAll") {
    group = "verification"
    description = "Run app host unit tests and Rust analyzer tests"
    dependsOn(":app:testDebugUnitTest", ":magisk-module:testAnalyzer")
}
