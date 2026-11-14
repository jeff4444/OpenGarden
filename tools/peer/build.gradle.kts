import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// A garden member that runs in a terminal, for testing the apps against: it joins a garden from
// a screenshot of a phone's code, or shows a code of its own the way a new Mac would, then links
// and prints the device list as it changes. It uses the same core as the apps and nothing else.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

application {
    mainClass = "dev.opengarden.peer.MainKt"
}

dependencies {
    implementation(project(":core"))
}
