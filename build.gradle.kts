// OpenGarden: one Gradle build for the shared core, the phone app and the Mac app.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.aboutLibraries) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room3) apply false
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    // One version for the whole project, from version.properties.
    id("versioning")
}
