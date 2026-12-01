import java.util.Properties

val appVersionName = rootProject.extra["appVersionName"] as String
val appVersionCode = rootProject.extra["appVersionCode"] as Int

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.room3)
    alias(libs.plugins.protobuf)
//    alias(libs.plugins.hilt)
    id("kotlin-parcelize")
}

val localPropsFile = rootProject.file("local.properties")
val props = Properties().apply {
    if (localPropsFile.exists()) {
        load(localPropsFile.inputStream())
    }
}

// The release key, which every published phone app is signed with: given in local.properties
// (RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD), or on a
// Mac kept in ~/.opengarden/signing/release.jks with its password in the Keychain, as "OpenGarden
// release key" (read only when a release build is asked for). Debug builds keep the computer's
// own debug key, so they never carry the release key.
class ReleaseKey(val file: File, val storePassword: String, val alias: String, val keyPassword: String)

val releaseKey: ReleaseKey? = run {
    val fromProps = listOf("RELEASE_STORE_FILE", "RELEASE_STORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD")
        .all { props[it]?.toString()?.isNotBlank() == true }
    if (fromProps) {
        return@run ReleaseKey(file(props["RELEASE_STORE_FILE"] as String), props["RELEASE_STORE_PASSWORD"] as String, props["RELEASE_KEY_ALIAS"] as String, props["RELEASE_KEY_PASSWORD"] as String)
    }
    val keystore = File(System.getProperty("user.home"), ".opengarden/signing/release.jks")
    val wanted = gradle.startParameter.taskNames.any { it.contains("Release") }
    if (!wanted || !keystore.isFile || !File("/usr/bin/security").canExecute()) return@run null
    val password = providers.exec {
        commandLine("/usr/bin/security", "find-generic-password", "-a", "opengarden", "-s", "OpenGarden release key", "-w")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
    if (password.isEmpty()) null else ReleaseKey(keystore, password, "opengarden", password)
}
val releaseSigningAvailable = releaseKey != null

// The Play build's upload key: Google Play re-signs what is uploaded with the release key (Play
// App Signing, given our own release key), so the bundle is signed with this one instead, which
// can be reset if it is ever lost. Kept at ~/.opengarden/signing/upload.jks with its password in
// the Mac's Keychain as "OpenGarden upload key", or given in local.properties (UPLOAD_STORE_FILE,
// UPLOAD_STORE_PASSWORD, UPLOAD_KEY_ALIAS, UPLOAD_KEY_PASSWORD).
val uploadKey: ReleaseKey? = run {
    val fromProps = listOf("UPLOAD_STORE_FILE", "UPLOAD_STORE_PASSWORD", "UPLOAD_KEY_ALIAS", "UPLOAD_KEY_PASSWORD")
        .all { props[it]?.toString()?.isNotBlank() == true }
    if (fromProps) {
        return@run ReleaseKey(file(props["UPLOAD_STORE_FILE"] as String), props["UPLOAD_STORE_PASSWORD"] as String, props["UPLOAD_KEY_ALIAS"] as String, props["UPLOAD_KEY_PASSWORD"] as String)
    }
    val keystore = File(System.getProperty("user.home"), ".opengarden/signing/upload.jks")
    val wanted = gradle.startParameter.taskNames.any { it.contains("PlayRelease") || it.contains("playRelease") }
    if (!wanted || !keystore.isFile || !File("/usr/bin/security").canExecute()) return@run null
    val password = providers.exec {
        commandLine("/usr/bin/security", "find-generic-password", "-a", "opengarden", "-s", "OpenGarden upload key", "-w")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
    if (password.isEmpty()) null else ReleaseKey(keystore, password, "upload", password)
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }

    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java")
                create("kotlin")
            }
        }
    }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "kotlin.uuid.ExperimentalUuidApi",
            "kotlinx.coroutines.FlowPreview",
            "kotlinx.serialization.ExperimentalSerializationApi",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "dev.chrisbanes.haze.ExperimentalHazeApi",
            "com.google.accompanist.permissions.ExperimentalPermissionsApi"
        )
    }
}

android {
    signingConfigs {
        releaseKey?.let { key ->
            create("release") {
                storeFile = key.file
                storePassword = key.storePassword
                keyAlias = key.alias
                keyPassword = key.keyPassword
            }
        }
        uploadKey?.let { key ->
            create("upload") {
                storeFile = key.file
                storePassword = key.storePassword
                keyAlias = key.alias
                keyPassword = key.keyPassword
            }
        }
    }
    namespace = "me.kavishdevar.librepods"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.opengarden"
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
    }
    // Two builds from one source, with the same app ID, version and key, so a phone can move
    // from one to the other and keep its garden:
    // - full: published on GitHub, with the helper (run as the shell user through the phone's own
    //   Wireless debugging) and everything only it can do (src/full);
    // - play: for Google Play, which doesn't allow the helper. Every feature takes Android's own
    //   way instead, and what only the helper can do is left out (src/play).
    flavorDimensions += "distribution"
    productFlavors {
        // Signed here rather than by the build type, so each build has its own key; debug builds
        // keep the computer's own debug key all the same.
        create("full") {
            dimension = "distribution"
            buildConfigField("Boolean", "PLAY", "false")
            if (releaseSigningAvailable) signingConfig = signingConfigs.getByName("release")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("Boolean", "PLAY", "true")
            proguardFile("proguard-play.pro")
            if (uploadKey != null) signingConfig = signingConfigs.getByName("upload")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro"
            )
            defaultConfig {
                minSdk = 33
            }
        }
        debug {
            versionNameSuffix = "-debug"
            // Its own app ID, so it installs beside a release build.
            applicationIdSuffix = ".dev"
            defaultConfig {
                minSdk = 33
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        viewBinding = true
        buildConfig = true
        // Roadmap #17: the Binder interface to the Shizuku-run head tracker service.
    }
    androidResources {
        generateLocaleConfig = true
    }
    lint {
        checkDependencies = false
        checkGeneratedSources = false
    }


}

dependencies {
    // The earbuds code from LibrePods, and the garden core shared with the Mac app.
    implementation(project(":android:earbuds"))
    implementation(project(":core"))
    implementation(project(":ui"))
    // The camera, for reading a pairing code off another device's screen.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.accompanist.permissions)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.foundation.layout)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.annotations)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.materials)
    implementation(libs.haze.blur.material3)
    implementation(libs.haze.glass)
    implementation(libs.haze.glass.material3)
    implementation(libs.androidx.dynamicanimation)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.foundation.layout)
    implementation(libs.aboutlibraries.compose)
    implementation(libs.aboutlibraries.compose.m3)
    implementation(libs.backdrop)
//    implementation(libs.hilt)
//    implementation(libs.hilt.compiler)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.navigationevent)
    implementation(libs.androidx.room3.runtime)
    ksp(libs.androidx.room3.compiler)
    implementation(libs.kotlinx.serialization.cbor)
    // Live sessions write core's Request and its wants as the helper reads them. Already in the
    // app through core; named here so the app can use it too.
    implementation(libs.kotlinx.serialization.json)
    // Roadmap #17: runs the virtual head tracker with the shell's access to /dev/uhid.
    implementation(libs.protobuf.kotlin)
//    compileOnly(files("../../../framework-classes.jar"))
    implementation(libs.androidx.healthconnect.client)
    implementation(libs.materialKolor.material3)
    // The helper, in the full build only (the shared clipboard's hands, run as the shell user), is
    // started through the phone's own Wireless debugging, as in ClipBridge.
    // On-device ADB: pairs with this phone's own adbd (SPAKE2/TLS) and opens a shell.
    "fullImplementation"(libs.libadb.android)
    // X.509 self-signed certificate (sun.security.* shims) for the adb key pair.
    "fullImplementation"(libs.sun.security.android)
    // Bundled Conscrypt: TLS 1.3 for adb pairing without reaching into hidden platform classes,
    // so it behaves the same across OEM builds.
    "fullImplementation"(libs.conscrypt.android)
    // Opens the few hidden Bluetooth calls the earbuds need (LibrePodsApplication), and in the
    // full build lets the adb library reach the platform Conscrypt if it still does on some build.
    implementation(libs.hiddenapibypass)
    // Unit tests of the app's own choices that don't need Android (the Camera feature's).
    testImplementation(kotlin("test-junit"))
}

aboutLibraries {
    export {
        prettyPrint = true
        excludeFields = listOf("generated")
        outputFile = file("src/main/res/raw/aboutlibraries.json")
    }
}
