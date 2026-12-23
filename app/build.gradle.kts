import org.qin.otg.tools.ApkValidator
import org.qin.otg.tools.SdkLocator

plugins {
    id("com.android.application")
}

val appVersionName = "1.0"
val appVersionCode = 1

val keystoreOverride = providers.gradleProperty("QIN_OTG_KEYSTORE").orNull
    ?: providers.environmentVariable("QIN_OTG_KEYSTORE").orNull
val signingKeystore = if (!keystoreOverride.isNullOrBlank()) {
    file(keystoreOverride)
} else {
    rootProject.file("keystore/debug.keystore")
}

android {
    namespace = "org.qin.f22.otg"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.qin.f22.otg"
        minSdk = 26
        targetSdk = 30
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            storeFile = signingKeystore
            storePassword = "android"
            keyAlias = "qinotg"
            keyPassword = "android"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }

    // targetSdk 30 is intentional for the Qin F22 stock ROM; do not run Play
    // Store lint vital checks against this sideloaded companion app.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            excludes += setOf("META-INF/*.kotlin_module")
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            if (output is com.android.build.api.variant.impl.VariantOutputImpl) {
                output.outputFileName.set("qin-otg-tile-$appVersionName.apk")
            }
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

val releaseApkFile = layout.buildDirectory.file(
    "outputs/apk/release/qin-otg-tile-$appVersionName.apk"
)

val validateReleaseApk by tasks.registering {
    group = "verification"
    description = "Validate release APK badging, permissions and signing certificate"
    dependsOn("assembleRelease")
    inputs.file(releaseApkFile)
    outputs.upToDateWhen { false }
    doLast {
        val apk = releaseApkFile.get().asFile
        if (!apk.isFile) {
            throw GradleException("Release APK not found at expected path: $apk")
        }
        val sdk = SdkLocator.findSdk(rootProject.projectDir.toPath())
        val info = ApkValidator.validate(apk.toPath(), sdk)
        println("validateReleaseApk: $info")
    }
}
