plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Tests that draw the floating windows (src/testScreens) run with -PscreenTests. They download a
// whole Android system, which Maven Central often refuses on GitHub's shared runners, so a normal
// build does not depend on them.
val screenTests = providers.gradleProperty("screenTests").isPresent

android {
    namespace = "io.greycode.vos"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.greycode.vos"
        minSdk = 29
        // 28: legacy storage for the shared folder (/sdcard/VOS) and boot logs, and the engine may
        // run guest programs from app storage, which Android blocks for apps targeting 29+.
        targetSdk = 28
        versionCode = 18
        versionName = "0.9.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    // One fixed key for every published build, so updates install over each other and keep the
    // machines. Without it (local builds, forks) the build uses the computer's own debug key.
    val keystore = System.getenv("VOS_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    if (keystore != null) {
        signingConfigs.create("vos") {
            storeFile = file(keystore)
            storePassword = System.getenv("VOS_KEYSTORE_PASSWORD")
            keyAlias = "vos"
            keyPassword = System.getenv("VOS_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        if (keystore != null) {
            debug { signingConfig = signingConfigs.getByName("vos") }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        // Engine programs (libvine_helper.so, libloader.so…) are executed, so they must be real files on disk.
        jniLibs { useLegacyPackaging = true }
    }
    lint {
        // targetSdk 28 is deliberate (see defaultConfig).
        disable += "ExpiredTargetSdkVersion"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        // Robolectric tests draw the real screens, so they need the app's fonts and strings.
        unitTests.isIncludeAndroidResources = screenTests
        unitTests.all { it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
    sourceSets {
        getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/stubAssets"))
        getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/romCatalogAssets"))
        if (screenTests) getByName("test").java.srcDir("src/testScreens/java")
    }
}

val copyStubTemplateApk by tasks.registering(Copy::class) {
    dependsOn(":stub:packageRelease")
    from(project(":stub").layout.buildDirectory.file("outputs/apk/release/stub-release-unsigned.apk"))
    into(layout.buildDirectory.dir("generated/stubAssets"))
    rename { "stub_template.apk" }
}

val copyRomCatalog by tasks.registering(Copy::class) {
    from(rootProject.file("roms/catalog.json"))
    into(layout.buildDirectory.dir("generated/romCatalogAssets"))
    rename { "catalog.json" }
}

afterEvaluate {
    tasks.named("preBuild") { dependsOn(copyStubTemplateApk, copyRomCatalog) }
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
        dependsOn(copyStubTemplateApk, copyRomCatalog)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.kotlinx.serialization.json)
    // In-app wireless debugging pairing (Xiaomi setup › Background process limit)
    implementation(libs.libadb.android)
    implementation(libs.sun.security.android)
    implementation(libs.conscrypt.android)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.21")
    if (screenTests) testImplementation("org.robolectric:robolectric:4.14.1")
}
