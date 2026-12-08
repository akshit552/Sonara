import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

val hostIsWindows = System.getProperty("os.name").contains("Windows", ignoreCase = true)
val nativeClassifier = if (hostIsWindows) "windows-x86_64" else "linux-x86_64"
val ortVersion = "1.29.0"
val ortArtifact = "com.microsoft.onnxruntime:onnxruntime:$ortVersion"

dependencies {
    implementation(project(":innertube"))
    // Same lyrics sources as the Android app.
    implementation(project(":lrclib"))
    // The FLAC page's catalogue, shared with the Android app.
    implementation(project(":openflac"))
    implementation(project(":connect"))
    implementation(project(":betterlyrics"))
    implementation(project(":simpmusic"))
    implementation(project(":kugou"))
    // Moving covers: the Android app's Apple Music and Tidal motion-artwork lookups.
    implementation(project(":canvas"))
    // Integrations, the same modules as the Android app.
    implementation(project(":lastfm"))
    implementation(project(":kizzy"))
    // The Last.fm module's calls return ktor responses.
    implementation(libs.ktor.client.core)
    // The online lyrics sources shared with the Android app: JSON replies and Genius's pages.
    implementation(libs.ktor.serialization.json)
    implementation(libs.jsoup)
    // The Android app's Material 3 colour generator (pure Java), for accents and artwork theming.
    implementation("com.github.Kyant0:m3color:2026.1")

    // Nova Automix: ONNX Runtime for Beat This! + vocal separation, and FFmpeg/JavaCPP for PCM decode.
    implementation(ortArtifact)
    implementation("org.bytedeco:javacpp:1.5.12")
    implementation("org.bytedeco:javacpp:1.5.12:$nativeClassifier")
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12")
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12:$nativeClassifier")

    implementation(compose.desktop.currentOs)
    implementation(libs.compose.desktop.material3)
    implementation(libs.compose.desktop.icons.core)
    // Kyant's liquid glass — the same library as the Android app; it ships a desktop target.
    implementation(libs.backdrop.desktop)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    implementation(libs.okhttp)
    implementation(libs.jna)
    // Reading GitHub's release list for the updates page.
    implementation(libs.json)
    // JetBrains Runtime API: a custom title bar that keeps Windows' own drag, snap and resize.
    // Does nothing on other JDKs, where the window falls back to undecorated.
    implementation("org.jetbrains.runtime:jbr-api:1.9.0")
    // Chromium for the YouTube Music sign-in window. Natives (~100 MB) download on first sign-in.
    implementation("me.friwi:jcefmaven:146.0.10")

    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
}

// Writes the runtime classpath so Exhale can be started straight from Java without a Gradle daemon
// holding gigabytes for as long as the app is open.
tasks.register("writeRunClasspath") {
    // Locals only: the configuration cache can't serialize references back to the build script.
    val classpath = files(sourceSets.main.map { it.runtimeClasspath })
    val out = layout.buildDirectory.file("run-classpath.txt")
    inputs.files(classpath)
    outputs.file(out)
    doLast { out.get().asFile.writeText(classpath.files.joinToString(File.pathSeparator)) }
}

// The commit a build came from, for About → Information. Read through Gradle's providers so the
// configuration cache tracks it, and shipped as a resource so the installed app has it too.
val gitCommit = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }
// One version for both apps: Windows installers ride on the same GitHub releases (and tags) as the
// Android APK, and the updater compares the tag against this, so it is the Android versionName
// (version.properties is the single source for that on this branch).
val appVersion = Properties().run {
    rootProject.file("../version.properties").inputStream().use { load(it) }
    listOf("VERSION_MAJOR", "VERSION_MINOR", "VERSION_PATCH").joinToString(".") {
        getProperty(it) ?: throw GradleException("$it not found in version.properties")
    }
}
val buildInfoDir = layout.buildDirectory.dir("generated/build-info")
val writeBuildInfo = tasks.register("writeBuildInfo") {
    val out = buildInfoDir.map { it.file("exhale-build.properties") }
    val commit = gitCommit
    val version = appVersion
    inputs.property("commit", commit)
    inputs.property("version", version)
    outputs.file(out)
    doLast {
        out.get().asFile.apply {
            parentFile.mkdirs()
            writeText("commit=${commit.get()}\nversion=$version\n")
        }
    }
}
sourceSets.main { resources.srcDir(buildInfoDir) }
tasks.named("processResources") { dependsOn(writeBuildInfo) }

tasks.test {
    // The smoke test hits YouTube and plays audio (muted); opt in with EXHALE_SMOKE=1, or with
    // -PexhaleSmoke=1 — a long-lived daemon keeps the environment it was started with, so a variable
    // exported in the shell afterwards never reaches the test.
    environment("EXHALE_SMOKE", (findProperty("exhaleSmoke") as String?) ?: System.getenv("EXHALE_SMOKE") ?: "0")
    // Which video a probe should use, when the default isn't the one being looked into.
    (findProperty("exhaleVideoId") as String?)?.let { environment("EXHALE_VIDEO_ID", it) }
    // Which album track a lossless probe should look up on its own (OpenFlacAlbumProbe).
    (findProperty("exhaleOnlyTitle") as String?)?.let { environment("EXHALE_ONLY_TITLE", it) }
    // A copy of the settings folder for a test to run against, so it never writes to the real one.
    (findProperty("exhaleAppData") as String?)?.let { environment("APPDATA", it) }
    (findProperty("exhaleMpvLog") as String?)?.let { environment("EXHALE_MPV_LOG", it) }
    testLogging { showStandardStreams = true }
}

// Last.fm keys come from the same place as the Android build: local.properties, or the environment.
val localProperties = Properties().apply {
    val file = rootProject.file("../local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun secret(name: String): String = localProperties.getProperty(name) ?: System.getenv(name) ?: ""

compose.desktop {
    application {
        mainClass = "com.ozyern.exhale.desktop.MainKt"
        // Packaging JDK lookup: SONARA_PACKAGE_JDK / EXHALE_PACKAGE_JDK or installed JDK 21 in ~/.jdks.
        val packagingJdk = System.getenv("SONARA_PACKAGE_JDK")
            ?: System.getenv("EXHALE_PACKAGE_JDK")
            ?: listOf(
                "${System.getProperty("user.home")}/.jdks/jdk-21.0.12.1+1",
                "${System.getProperty("user.home")}/.jdks/jbrsdk-21.0.11",
            ).firstOrNull { File(it, "bin/jpackage.exe").exists() || File(it, "bin/jpackage").exists() }
        if (packagingJdk != null && (File(packagingJdk, "bin/jpackage.exe").exists() || File(packagingJdk, "bin/jpackage").exists())) javaHome = packagingJdk
        jvmArgs += listOf(
            // G1 with a short pause target. ZGC's pauses were shorter still, but it mapped the heap several
            // times over and held on to it — over a gigabyte of memory for a music player. G1 keeps pauses
            // well inside a frame, gives idle memory back to Windows, and dedupes the many repeated strings
            // YouTube responses carry.
            "-XX:+UseG1GC",
            "-XX:MaxGCPauseMillis=8",
            "-XX:G1PeriodicGCInterval=20000",
            "-XX:+UseStringDeduplication",
            // Something under the app calls System.gc() (the JDK does, to reclaim direct buffers): by
            // default that's a full, stop-everything collection — a 75 ms freeze in the middle of a
            // scroll. This makes it an ordinary concurrent cycle instead.
            "-XX:+ExplicitGCInvokesConcurrent",
            "-Xms96m",
            "-Xmx1g",
            // Direct buffers (network, audio) capped: past this the JDK collects to reclaim them
            // instead of letting native memory grow unchecked.
            "-XX:MaxDirectMemorySize=256m",
            // Hand an emptied heap back to Windows sooner; matters most on PCs with little memory.
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            // Compile hot code after a third of the usual calls, so the first scroll through Home and
            // the first open of the player stop running interpreted sooner.
            "-XX:CompileThresholdScaling=0.33",
            // Class data from the first launch is kept beside the app, so later launches start faster.
            "-XX:+AutoCreateSharedArchive",
            "-XX:SharedArchiveFile=\$APPDIR/sonara.jsa",
            "-Dfile.encoding=UTF-8",
            "-Dexhale.lastfm.key=${secret("LASTFM_API_KEY")}",
            "-Dexhale.lastfm.secret=${secret("LASTFM_SECRET")}",
            "-Dexhale.jamendo.id=${secret("JAMENDO_CLIENT_ID")}",
        )

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "Sonara"
            // MSI versions are MAJOR.MINOR.BUILD with MAJOR <= 255.
            packageVersion = appVersion
            vendor = "Akshit Uikey"
            // Shown as the app's name in Task Manager and Installed apps, so just the name.
            description = "Sonara"

            // resources/windows/libmpv-2.dll ships next to the app; see scripts/fetch-libmpv.ps1.
            appResourcesRootDir.set(rootProject.layout.projectDirectory.dir("resources"))
            modules("java.management", "java.naming", "java.sql", "jdk.crypto.ec", "jdk.management", "jdk.unsupported")

            windows {
                iconFile.set(rootProject.layout.projectDirectory.file("icons/sonara.ico"))
                menuGroup = "Sonara"
                perUserInstall = true
                dirChooser = true
                shortcut = true
                // Dedicated upgrade UUID for Sonara Windows package identity.
                upgradeUuid = "9d4a6e21-8c73-4f5a-b310-6e82d9c4a712"
            }
        }
    }
}

// Listen Together speaks the Android app's own protocol: its message classes are compiled in from
// the shared module rather than copied, so the two apps can never drift apart on the wire.
// ServerClock is left out: it needs atomicfu, and the desktop client keeps its own simpler clock.
kotlin.sourceSets.named("main") {
    kotlin.srcDir("../../feature/listen-together/domain/src/commonMain/kotlin/com/ozyern/exhale/listentogether")
    kotlin.exclude("**/ServerClock.kt")
}
