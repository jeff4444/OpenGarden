// The screens both apps share, written once: the garden, a device's page, adding a device and
// the setup path. Only Compose's own parts are used here (no Android screens, resources or
// system calls), so the same files are compiled twice: here for the phone app, and by mac/ for
// the Mac app. Whatever a platform must supply (pictures of devices, the camera view, the font)
// is passed in.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.opengarden.ui"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 33
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    api(project(":core"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.foundation.layout)
    testImplementation(kotlin("test-junit"))
}
