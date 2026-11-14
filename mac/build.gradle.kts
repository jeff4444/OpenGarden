import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Mac app: Kotlin and Compose, like the phone app. It uses the core as it is, and compiles
// the shared screens (ui/src/main/kotlin, which hold no platform code) for the desktop itself,
// so both apps draw from the same files. Pictures and the font are the phone app's own files too.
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

// The earbuds renders, phone fronts and Inter, gathered from where the phone app keeps them.
val gatherPictures by tasks.registering(Sync::class) {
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
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    // The lines the app and its native layer say to each other.
    implementation(libs.kotlinx.serialization.json)
}

// The native layer (Swift), built with the compiler from Apple's Command Line Tools.
val buildNative by tasks.registering(Exec::class) {
    inputs.dir("native/Sources")
    outputs.file(layout.buildDirectory.file("native/opengarden-native"))
    commandLine("sh", "native/build.sh")
}
tasks.matching { it.name == "run" }.configureEach { dependsOn(buildNative) }

compose.desktop {
    application {
        mainClass = "dev.opengarden.mac.MainKt"
        jvmArgs += listOf("-Dapple.awt.application.appearance=system", "-Dopengarden.version=$appVersionName")
        jvmArgs += "-Dopengarden.native=${layout.buildDirectory.file("native/opengarden-native").get().asFile.absolutePath}"
        // For trying things out: OPENGARDEN_JVM_ARGS="-Dopengarden.folder=/tmp/x -Dopengarden.debug=true" ./gradlew :mac:run
        jvmArgs += (System.getenv("OPENGARDEN_JVM_ARGS") ?: "").split(" ").filter { it.isNotBlank() }
    }
}

// Draws every screen to a picture without opening a window, to look at and to compare with the design.
tasks.register<JavaExec>("snapshots") {
    group = "verification"
    description = "Draws the Mac app's screens to mac/build/snapshots."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.opengarden.mac.SnapshotsKt"
    args(layout.buildDirectory.dir("snapshots").get().asFile.absolutePath)
    jvmArgs("-Djava.awt.headless=true")
}

// Everything the app runs from, in one folder, for mac/bundle.sh to put inside OpenGarden.app.
tasks.register<Sync>("bundleJars") {
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("bundle/app"))
}
