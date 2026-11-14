import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// What the Mac app and the Windows app share: the screens in ui/ (which hold no platform code),
// compiled here for the desktop; the window's own screens and the menu-bar or tray panel; and the
// workings around each app's native layer (clipboard, hand-off, the app itself). Each app adds
// only what its system makes different. Pictures and the font are the phone app's own files.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The earbuds renders, phone fronts and Inter, gathered from where the phone app keeps them.
val gatherPictures = tasks.register<Sync>("gatherPictures") {
    into(layout.buildDirectory.dir("generated/pictures"))
    from("../android/earbuds/src/main/res-apple/drawable-nodpi") {
        include("img_airpods_*_buds.png", "img_airpods_max_*.png")
        into("pictures")
    }
    from("../android/app/src/main/res/drawable-nodpi") {
        include("img_pixel_buds_pro_2_*.png", "img_phone_*.webp")
        into("pictures")
    }
    from("../android/app/src/main/res/font") {
        include("inter.ttf")
        into("fonts")
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
    sourceSets.main {
        kotlin.srcDir("../ui/src/main/kotlin")
        resources.srcDir(gatherPictures)
    }
}

dependencies {
    api(project(":core"))
    api(compose.desktop.currentOs)
    // The lines the apps and their native layers say to each other.
    api(libs.kotlinx.serialization.json)
}
