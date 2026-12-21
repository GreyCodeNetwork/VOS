plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.greycode.vos.stub"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.greycode.vos.stub.template"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
