import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Mac app: Kotlin and Compose, like the phone app. Almost all of it is shared with the Windows
// app (desktop/, which compiles the shared screens in ui/ for the desktop); this is what only a Mac
// has: how it describes itself, where it keeps the garden, its picture, the menu bar, opening at
// login, and the native layer (Swift) that does what only Apple's frameworks can.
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
    testImplementation(kotlin("test"))
}

// The native layer (Swift), built with the compiler from Apple's Command Line Tools.
val buildNative = tasks.register<Exec>("buildNative") {
    inputs.dir("native/Sources")
    outputs.file(layout.buildDirectory.file("native/opengarden-native"))
    commandLine("sh", "native/build.sh")
}
tasks.matching { it.name == "run" }.configureEach { dependsOn(buildNative) }

// OpenGarden Media (Swift), the app inside the app that shows and sends live sessions.
val buildMedia = tasks.register<Exec>("buildMedia") {
    inputs.dir("media/Sources")
    outputs.dir(layout.buildDirectory.dir("media/OpenGarden Media.app"))
    commandLine("sh", "media/build.sh")
}
val mediaBinary = layout.buildDirectory.file("media/OpenGarden Media.app/Contents/MacOS/OpenGarden Media").get().asFile.absolutePath
tasks.matching { it.name == "run" }.configureEach { dependsOn(buildMedia) }

// OpenGarden Notices (Swift), the app inside the app that posts its notifications. Not given to
// :mac:run: macOS takes them only from the signed app (mac/bundle.sh), and a build's copy under
// the same bundle id would only muddle which one macOS shows.
val buildNotices = tasks.register<Exec>("buildNotices") {
    inputs.dir("notices/Sources")
    outputs.dir(layout.buildDirectory.dir("notices/OpenGarden Notices.app"))
    commandLine("sh", "notices/build.sh")
}

// The device pages' sources are tested against the real native layer, on made-up folders and a
// made-up Messages database the tests make; never the person's own.
tasks.test {
    useJUnitPlatform()
    dependsOn(buildNative, buildMedia, buildNotices)
    // Run again when Media or Notices change, not only when the tests do.
    inputs.files(buildMedia, buildNotices)
    systemProperty("opengarden.native", layout.buildDirectory.file("native/opengarden-native").get().asFile.absolutePath)
    // Media's self-test, and core's test vectors for the session's connection.
    systemProperty("opengarden.media", mediaBinary)
    // Notices' program, which the tests run only outside its app: never as the real one.
    systemProperty("opengarden.notices", layout.buildDirectory.file("notices/OpenGarden Notices.app/Contents/MacOS/OpenGarden Notices").get().asFile.absolutePath)
    systemProperty("opengarden.live.vectors", rootProject.file("docs/live-vectors.json").absolutePath)
}

compose.desktop {
    application {
        mainClass = "dev.opengarden.mac.MainKt"
        jvmArgs += listOf("-Dapple.awt.application.appearance=system", "-Dopengarden.version=$appVersionName")
        jvmArgs += "-Dopengarden.native=${layout.buildDirectory.file("native/opengarden-native").get().asFile.absolutePath}"
        jvmArgs += "-Dopengarden.media=$mediaBinary"
        // For trying things out: OPENGARDEN_JVM_ARGS="-Dopengarden.folder=/tmp/x -Dopengarden.debug=true" ./gradlew :mac:run
        jvmArgs += (System.getenv("OPENGARDEN_JVM_ARGS") ?: "").split(" ").filter { it.isNotBlank() }
    }
}

// Draws every screen to a picture without opening a window, to look at and to compare with the design.
tasks.register<JavaExec>("snapshots") {
    group = "verification"
    description = "Draws the Mac app's screens to mac/build/snapshots."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.opengarden.desktop.SnapshotsKt"
    args(layout.buildDirectory.dir("snapshots").get().asFile.absolutePath, "mac")
    jvmArgs("-Djava.awt.headless=true")
}

// Everything the app runs from, in one folder, for mac/bundle.sh to put inside OpenGarden.app.
tasks.register<Sync>("bundleJars") {
    from(tasks.named("jar"))
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("bundle/app"))
}
