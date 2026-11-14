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
        maven("https://jitpack.io")
    }
}

rootProject.name = "OpenGarden"

// The shared core: everything both apps must agree on, written once.
include(":core")

// The screens both apps share.
include(":ui")

// The phone app, and the earbuds code it is built on (from LibrePods).
include(":android:app")
include(":android:earbuds")

// The Mac app. It compiles the shared screens in ui/ for the desktop itself.
include(":mac")

// A garden member in a terminal, for testing the apps against.
include(":tools:peer")
