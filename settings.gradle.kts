pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only the phone's on-device adb libraries come from JitPack, which builds whatever a
        // GitHub repository holds: nothing else is ever looked for there (security #26).
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter { includeGroupByRegex("com\\.github\\.MuntashirAkon(\\..*)?") }
        }
    }
}

rootProject.name = "OpenGarden"

// The shared core: everything the apps must agree on, written once.
include(":core")

// The phone app, the earbuds code it is built on (from LibrePods), and the screens every app
// shares, compiled here for Android. They need the Android SDK; a computer without one (building
// only the Windows app, say) leaves them out.
val androidSdk = run {
    val local = java.util.Properties().apply {
        file("local.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
    }
    listOfNotNull(local.getProperty("sdk.dir"), System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
        .any { file(it).isDirectory }
}
if (androidSdk) {
    include(":ui")
    include(":android:app")
    include(":android:earbuds")
} else {
    println("No Android SDK found: the phone app is left out of this build.")
}

// What the Mac app and the Windows app share: the shared screens compiled for the desktop, the
// window's own screens, and the workings around the native layer.
include(":desktop")

// The Mac app.
include(":mac")

// The Windows app.
include(":windows")

// A garden member in a terminal, for testing the apps against.
include(":tools:peer")
