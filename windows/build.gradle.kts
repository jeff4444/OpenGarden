import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Windows app: Kotlin and Compose, sharing almost everything with the Mac app (desktop/).
// This is what only a PC has: how it describes itself, where it keeps the garden, the
// notification area, the window's title bar, opening at login, one copy at a time, and the native
// layer (C++, windows/native) that does what only Windows' own interfaces can.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

val appVersionName = rootProject.extra["appVersionName"] as String

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":desktop"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.serialization.json)
    // The window's title bar and the login item: two small calls into Windows from the app itself.
    implementation(libs.jna)
    implementation(libs.jna.platform)
}

// The native layer (C++), built with Visual Studio's compiler (see native/build.cmd).
val buildNative = tasks.register<Exec>("buildNative") {
    onlyIf { System.getProperty("os.name").startsWith("Windows") }
    inputs.dir("native/src")
    inputs.file("native/build.cmd")
    outputs.file(layout.buildDirectory.file("native/opengarden-native.exe"))
    commandLine("cmd", "/c", file("native/build.cmd").absolutePath)
}

// In the packaged app the native layer sits among the app's resources, where the app looks for it.
val nativeResources = tasks.register<Sync>("nativeResources") {
    from(buildNative)
    into(layout.buildDirectory.dir("native-resources/windows"))
}

// Draws the Windows app's screens (and its icon, icon.ico) without opening a window.
val snapshots = tasks.register<JavaExec>("snapshots") {
    group = "verification"
    description = "Draws the Windows app's screens to windows/build/snapshots, and its icon."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.opengarden.desktop.SnapshotsKt"
    val folder = layout.buildDirectory.dir("snapshots").get().asFile
    args(folder.absolutePath, "windows")
    outputs.dir(folder)
    jvmArgs("-Djava.awt.headless=true")
}

compose.desktop {
    application {
        mainClass = "dev.opengarden.windows.MainKt"
        jvmArgs += "-Dopengarden.version=$appVersionName"
        // For trying things out (never when packaging an app for people):
        // set OPENGARDEN_JVM_ARGS=-Dopengarden.folder=C:/temp/x -Dopengarden.debug=true, then gradlew :windows:run
        jvmArgs += (System.getenv("OPENGARDEN_JVM_ARGS") ?: "").split(" ").filter { it.isNotBlank() }

        nativeDistributions {
            // createDistributable makes the app as a folder (OpenGarden.exe, a Java runtime of its
            // own, the app and its native layer), which windows/package.ps1 puts in a zip.
            targetFormats(TargetFormat.Msi)
            packageName = "OpenGarden"
            // Windows wants three numbers; the stage and build go in the zip's name.
            packageVersion = appVersionName.substringBefore('-')
            description = "One garden for your phones, computers and earbuds"
            vendor = "OpenGarden contributors"
            copyright = "GPL-3.0-or-later"
            licenseFile.set(rootProject.file("LICENSE"))
            appResourcesRootDir.set(layout.buildDirectory.dir("native-resources"))
            // What the app uses of Java beyond the desktop (as :windows:suggestRuntimeModules says).
            modules("java.instrument", "jdk.unsupported")
            windows {
                iconFile.set(layout.buildDirectory.file("snapshots/icon.ico"))
                menuGroup = "OpenGarden"
                perUserInstall = true
                shortcut = true
                menu = true
                dirChooser = false
                upgradeUuid = "6b1f5e9e-3c2a-4f0e-9a51-0b7e2d4c8a13"
            }
        }
    }
}

// From the source, the native layer is built first; the app finds it among its prepared resources.
tasks.matching { it.name == "run" }.configureEach { dependsOn(nativeResources) }

// Packaging needs the icon and the native layer first.
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(nativeResources) }
tasks.matching { it.name.startsWith("createDistributable") || it.name.startsWith("package") }.configureEach { dependsOn(snapshots, nativeResources) }
