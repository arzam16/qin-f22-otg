import org.qin.otg.tools.ElfValidator
import org.qin.otg.tools.ModuleZipValidator
import org.qin.otg.tools.PayloadValidator

val payloadDir = layout.projectDirectory.dir("payload").asFile
val analyzerProjectDir = layout.projectDirectory.dir("analyzer").asFile
val modulePropFile = payloadDir.resolve("module.prop")

fun readModulePropValue(key: String): String {
    if (!modulePropFile.isFile) {
        throw GradleException("Missing module.prop: $modulePropFile")
    }
    for (line in modulePropFile.readLines()) {
        val clean = line.removeSuffix("\r")
        if (clean.startsWith("$key=")) {
            return clean.substringAfter("$key=")
        }
    }
    throw GradleException("No $key= entry in $modulePropFile")
}

val moduleVersion = readModulePropValue("version")
val moduleVersionCode = readModulePropValue("versionCode")

fun resolveCargo(): String {
    val override = providers.gradleProperty("qinOtgCargo").orNull
        ?: providers.environmentVariable("CARGO").orNull
    if (!override.isNullOrBlank()) {
        return override
    }
    val home = System.getProperty("user.home")
    if (!home.isNullOrBlank()) {
        val rustupCargo = File(home, ".cargo/bin/cargo")
        if (rustupCargo.isFile && rustupCargo.canExecute()) {
            return rustupCargo.absolutePath
        }
    }
    val path = System.getenv("PATH") ?: ""
    for (dir in path.split(File.pathSeparator)) {
        val candidate = File(dir, "cargo")
        if (candidate.isFile && candidate.canExecute()) {
            return candidate.absolutePath
        }
    }
    return "cargo"
}

val cargoBin = resolveCargo()
val rustTarget = providers.gradleProperty("qinOtgRustTarget").orNull
    ?: providers.environmentVariable("QIN_OTG_RUST_TARGET").orNull
    ?: "armv7-unknown-linux-musleabihf"

val analyzerTargetDir = layout.buildDirectory.dir("analyzer-target").get().asFile
val analyzerOutputFile = layout.buildDirectory.file("analyzer/qin_otg_analyzer").get().asFile
val moduleStageDir = layout.buildDirectory.dir("module-staging").get().asFile
val bundledStageDir = layout.buildDirectory.dir("bundled-staging").get().asFile
val distDir = layout.buildDirectory.dir("dist").get().asFile
val moduleZipFile = File(distDir, "qin-otg-magisk-$moduleVersion.zip")
val bundledZipFile = File(distDir, "qin-otg-magisk-$moduleVersion-bundled.zip")
val appReleaseApk = rootProject.layout.projectDirectory
    .file("app/build/outputs/apk/release/qin-otg-tile-1.0.apk").asFile

tasks.register<Exec>("buildAnalyzer") {
    group = "build"
    description = "Build the static ARMv7 Rust kernel analyzer (Cargo release, offline, locked)"
    workingDir = analyzerProjectDir
    inputs.files(
        fileTree(analyzerProjectDir.resolve("src")),
        analyzerProjectDir.resolve("Cargo.toml"),
        analyzerProjectDir.resolve("Cargo.lock")
    )
    outputs.file(analyzerOutputFile)
    environment("CARGO_TARGET_DIR", analyzerTargetDir.absolutePath)
    environment(
        "RUSTFLAGS",
        "-C linker=rust-lld -C opt-level=z -C lto=fat -C panic=abort -C strip=symbols -C force-unwind-tables=no -C llvm-args=-enable-machine-outliner=always"
    )
    commandLine(
        cargoBin, "build", "--release", "--locked", "--offline",
        "--target", rustTarget
    )
    doLast {
        val built = File(
            analyzerTargetDir,
            "$rustTarget/release/qin_otg_analyzer"
        )
        if (!built.isFile) {
            throw GradleException("Cargo did not produce expected analyzer binary: $built")
        }
        analyzerOutputFile.parentFile.mkdirs()
        built.copyTo(analyzerOutputFile, overwrite = true)
        analyzerOutputFile.setReadable(true, false)
        analyzerOutputFile.setExecutable(true, false)
        analyzerOutputFile.setWritable(true, true)
        val info = ElfValidator.validateAnalyzer(analyzerOutputFile.toPath())
        println("buildAnalyzer: output=${analyzerOutputFile.absolutePath}")
        println("buildAnalyzer: $info")
    }
}

tasks.register<Exec>("testAnalyzer") {
    group = "verification"
    description = "Run the Rust analyzer host test suite (Cargo test, offline, locked)"
    workingDir = analyzerProjectDir
    inputs.files(
        fileTree(analyzerProjectDir.resolve("src")),
        analyzerProjectDir.resolve("Cargo.toml"),
        analyzerProjectDir.resolve("Cargo.lock")
    )
    outputs.upToDateWhen { false }
    environment(
        "CARGO_TARGET_DIR",
        layout.buildDirectory.dir("cargo-test-target").get().asFile.absolutePath
    )
    commandLine(cargoBin, "test", "--offline", "--locked")
}

val validatePayload by tasks.registering {
    group = "verification"
    description = "Validate payload layout, scripts, module.prop and kernel module template"
    inputs.dir(payloadDir)
    outputs.upToDateWhen { false }
    doLast {
        val detail = StringBuilder()
        PayloadValidator.validateAndDescribe(payloadDir.toPath(), detail)
        println("validatePayload: $detail")
    }
}

val stageModule by tasks.registering(Sync::class) {
    group = "build"
    description = "Stage Magisk module payload plus freshly built analyzer"
    dependsOn("buildAnalyzer", "validatePayload")
    into(moduleStageDir)
    from(payloadDir)
    from(analyzerOutputFile) {
        into("bin")
    }
}

tasks.register<Zip>("packageModule") {
    group = "build"
    description = "Package the deterministic Magisk module-only zip"
    dependsOn(stageModule)
    archiveFileName.set(moduleZipFile.name)
    destinationDirectory.set(distDir)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    includeEmptyDirs = true
    from(moduleStageDir) {
        dirPermissions { unix("0755") }
        eachFile {
            if (file.isDirectory) {
                permissions { unix("0755") }
            } else {
                val path = relativePath.pathString
                val mode = if (path.startsWith("system/bin/")
                    || path.startsWith("bin/")
                    || path.endsWith(".sh")
                    || path.endsWith("/update-binary")
                ) {
                    "0755"
                } else {
                    "0644"
                }
                permissions { unix(mode) }
            }
        }
    }
    doLast {
        val info = ModuleZipValidator.validate(
            moduleZipFile.toPath(),
            false,
            moduleStageDir.toPath(),
            analyzerOutputFile.toPath(),
            null
        )
        println("packageModule: module id=qin_otg version=$moduleVersion versionCode=$moduleVersionCode")
        println("packageModule: output=${moduleZipFile.absolutePath}")
        println("packageModule: $info")
    }
}

val stageBundledModule by tasks.registering(Sync::class) {
    group = "build"
    description = "Stage module payload plus analyzer and companion app system APK"
    dependsOn(stageModule, ":app:assembleRelease")
    into(bundledStageDir)
    from(moduleStageDir)
    from(appReleaseApk) {
        into("system/app/QinOtg")
        rename { "QinOtg.apk" }
    }
}

tasks.register<Zip>("packageBundledModule") {
    group = "build"
    description = "Package the deterministic bundled Magisk module zip (module + system app APK)"
    dependsOn(stageBundledModule, ":app:validateReleaseApk")
    archiveFileName.set(bundledZipFile.name)
    destinationDirectory.set(distDir)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    includeEmptyDirs = true
    from(bundledStageDir) {
        dirPermissions { unix("0755") }
        eachFile {
            if (file.isDirectory) {
                permissions { unix("0755") }
            } else {
                val path = relativePath.pathString
                val mode = if (path.startsWith("system/bin/")
                    || path.startsWith("bin/")
                    || path.endsWith(".sh")
                    || path.endsWith("/update-binary")
                ) {
                    "0755"
                } else {
                    "0644"
                }
                permissions { unix(mode) }
            }
        }
    }
    doLast {
        val info = ModuleZipValidator.validate(
            bundledZipFile.toPath(),
            true,
            moduleStageDir.toPath(),
            analyzerOutputFile.toPath(),
            appReleaseApk.toPath()
        )
        println("packageBundledModule: module id=qin_otg version=$moduleVersion versionCode=$moduleVersionCode")
        println("packageBundledModule: output=${bundledZipFile.absolutePath}")
        println("packageBundledModule: $info")
    }
}

tasks.register<Exec>("testModuleOffline") {
    group = "verification"
    description = "Run the offline Magisk module runtime test harness"
    workingDir = layout.projectDirectory.asFile
    commandLine("sh", layout.projectDirectory.file("tests/test-qin-otg-module.sh").asFile.absolutePath)
    outputs.upToDateWhen { false }
}
