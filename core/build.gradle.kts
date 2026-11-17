import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The shared core: pure Kotlin with no Android or macOS code, so the phone app and the Mac app
// both use exactly this, and its rules are tested here once.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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

dependencies {
    api(libs.kotlinx.serialization.json)
    // Makes and reads the pairing codes (QR). Pure Java, so it runs on the phone and the Mac.
    api(libs.zxing.core)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // A test that waits on a socket fails after this rather than holding a build for ever.
    systemProperty("junit.jupiter.execution.timeout.default", "2m")
}
