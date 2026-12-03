import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// What the Mac app and the Windows app share: the screens in ui/ (which hold no platform code),
// compiled here for the desktop; the window's own screens and the menu-bar or tray panel; and the
// workings around each app's native layer (clipboard, hand-off, the app itself). Each app adds
// only what its system makes different. The AirPods pictures and the font are the phone app's own files.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The AirPods renders and Inter, gathered from where the phone app keeps them. Pixel Buds and
// phones are drawn in code (ui/), so there are no files of them.
val gatherPictures = tasks.register<Sync>("gatherPictures") {
    into(layout.buildDirectory.dir("generated/pictures"))
    from("../android/earbuds/src/main/res-apple/drawable-nodpi") {
        include("img_airpods_*_buds.png", "img_airpods_max_*.png")
        into("pictures")
    }
    from("../android/app/src/main/res/font") {
        include("inter.ttf")
        into("fonts")
    }
}

// The app's version, for its own page: in a resource, as the Mac's launcher passes no version to Java.
val appVersionName = rootProject.extra["appVersionName"] as String
val writeVersion = tasks.register("writeVersion") {
    val out = layout.buildDirectory.dir("generated/version")
    val name = appVersionName
    inputs.property("name", name)
    outputs.dir(out)
    doLast { out.get().file("opengarden-version.txt").asFile.apply { parentFile.mkdirs(); writeText(name) } }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
    sourceSets.main {
        kotlin.srcDir("../ui/src/main/kotlin")
        resources.srcDir(gatherPictures)
        resources.srcDir(writeVersion)
    }
}

dependencies {
    api(project(":core"))
    api(compose.desktop.currentOs)
    // The lines the apps and their native layers say to each other.
    api(libs.kotlinx.serialization.json)
}
