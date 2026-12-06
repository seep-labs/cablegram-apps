import java.util.Properties

plugins {
    id("com.android.application") version "8.11.1"
    id("org.jetbrains.kotlin.android") version "2.4.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.10"
}

// Optional local build settings (e.g. Cast receiver ID); Telegram identity comes from the server.
val localSettings = Properties().apply {
    val local = rootProject.file("local.properties")
    if (local.exists()) local.inputStream().use { load(it) }
}
fun localSetting(name: String): String =
    (project.findProperty(name) as String?) ?: localSettings.getProperty(name) ?: ""

android {
    namespace = "app.cablegram.phone"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.cablegram.phone"
        (project.findProperty("CABLEGRAM_APP_ID_SUFFIX") as String?)?.let { applicationIdSuffix = it }
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("CABLEGRAM_VERSION_CODE").orElse("5").get().toInt()
        versionName = providers.gradleProperty("CABLEGRAM_VERSION_NAME").orElse("0.4.0").get()
        testInstrumentationRunner = (project.findProperty("CABLEGRAM_TEST_RUNNER") as String?) ?: "androidx.test.runner.AndroidJUnitRunner"
        val apiBase = (project.findProperty("CABLEGRAM_API_BASE") as String?)
            ?: (project.findProperty("CABLEGRAM_API_BASE_URL") as String?)
            ?: "https://api.cablegram.app/"
        buildConfigField("String", "API_BASE", "\"$apiBase\"")
        // CAB-62: TVs' pairing QR codes open this web remote address; the app takes those links (see the manifest).
        val webAppBase = (project.findProperty("CABLEGRAM_WEB_APP_BASE") as String?) ?: "https://app.cablegram.app"
        buildConfigField("String", "WEB_APP_BASE", "\"${webAppBase.trimEnd('/')}\"")
        buildConfigField("String", "API_BASE_URL", "\"$apiBase\"")
        // Optional Cast console receiver ID; an empty value keeps Cast disabled.
        val castAppId = localSetting("CABLEGRAM_CAST_APP_ID").trim()
            .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "CABLEGRAM_CAST_APP_ID", "\"$castAppId\"")
        // Test-only: emulators sit behind separate NATs, so the E2E harness forwards the LAN
        // server through the host and announces 10.0.2.2 instead of the phone's own IPv4.
        val lanHostOverride = (project.findProperty("CABLEGRAM_LAN_HOST_OVERRIDE") as String?).orEmpty()
        buildConfigField("String", "LAN_HOST_OVERRIDE", "\"$lanHostOverride\"")
        // Matching subtitles to the video's speech (listen for dialogue, then shift the timing) is off for the
        // first release. Search, local files and manual timing work without it. -PCABLEGRAM_SUBTITLE_SPEECH_SYNC=true
        // turns it on for development and testing.
        val subtitleSpeechSync = (project.findProperty("CABLEGRAM_SUBTITLE_SPEECH_SYNC") as String?).toBoolean()
        buildConfigField("boolean", "SUBTITLE_SPEECH_SYNC", "$subtitleSpeechSync")
        // Sentry DSN for crash and error monitoring; defaults to empty for open-source and dev builds
        val sentryDsn = ((project.findProperty("SENTRY_DSN") as String?)
            ?: (project.findProperty("SENTRY_DSN_ANDROID") as String?)
            ?: localSetting("SENTRY_DSN").ifBlank { localSetting("SENTRY_DSN_ANDROID") }).trim()
            .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")
        // Optional, e.g. -PCABLEGRAM_ABIS=arm64-v8a: TDLib ships ~22 MB of native code per ABI,
        // so a universal debug APK is ~100 MB. Play delivers one ABI per device from the bundle.
        (project.findProperty("CABLEGRAM_ABIS") as String?)?.let { abis ->
            ndk { abiFilters += abis.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
        }
    }
    // Sideload releases get one APK per ABI instead of a universal one (LibVLC and TDLib ship native
    // code for four ABIs). -PCABLEGRAM_ABIS is an ndk filter and cannot be combined with splits, so a
    // build that sets it still gets a single APK of those ABIs. Debug builds keep every ABI, x86_64
    // included, for emulators. AGP cannot build a bundle with splits on, so run `assembleRelease` and
    // `bundleRelease` as separate Gradle invocations (both in one gives a universal APK and the bundle).
    splits {
        abi {
            val tasks = gradle.startParameter.taskNames
            isEnable = project.findProperty("CABLEGRAM_ABIS") == null &&
                tasks.any { it.contains("release", ignoreCase = true) } && tasks.none { it.contains("bundle", ignoreCase = true) }
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }
    buildTypes {
        debug {
            val idleMs = (project.findProperty("CABLEGRAM_LAN_IDLE_TIMEOUT_MS") as String?)?.toLong() ?: 1_800_000L
            require(idleMs > 0) { "CABLEGRAM_LAN_IDLE_TIMEOUT_MS must be positive" }
            buildConfigField("long", "LAN_IDLE_TIMEOUT_MS", "${idleMs}L")
        }
        release {
            buildConfigField("long", "LAN_IDLE_TIMEOUT_MS", "1800000L")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // Robolectric tests read the bundled strings, so messages have one English source.
    testOptions { unitTests.isIncludeAndroidResources = true }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":telegram-discovery"))
    implementation("com.google.android.gms:play-services-cast-framework:22.3.1")
    implementation("androidx.mediarouter:mediarouter:1.7.0")
    implementation(platform("androidx.compose:compose-bom:2025.03.00"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 1.11: the versions the TDLib wrapper is built against.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    // TDLib for Telegram as cloud storage (spec 004).
    implementation("dev.g000sha256:tdl-coroutines-android:15.0.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("androidx.browser:browser:1.9.0")
    // Spec 007: "Continue with Google" through Credential Manager (Sign in with Google button flow).
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("androidx.core:core-ktx:1.15.0")
    // Spec 008 FR-013: the periodic Auto-add run while the app is closed.
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("io.sentry:sentry-android:8.16.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.03.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // 3.7 uses the system InputManager service; older Espresso reflection fails on Android 17.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

// The TDLib wrapper's AAR asks for compileSdk 37, which AGP 8.11 (compileSdk 36 at most) does not support; it is a JNI wrapper with
// no API-37 calls. AGP cannot skip one dependency, so the whole AAR metadata check is off: re-enable it
// once the project moves to compileSdk 37 and an AGP that supports it (spec 004 assumptions).
tasks.matching { it.name.startsWith("check") && it.name.endsWith("AarMetadata") }.configureEach { enabled = false }

// The GPL-3.0 licence and the third-party notices at the repository root ship inside the app (About
// screen), so the text in the app is the text in the repository.
val copyLegalAssets = tasks.register<Copy>("copyLegalAssets") {
    from(rootDir.resolve("../../NOTICE"), rootDir.resolve("../../LICENSE"))
    into(layout.buildDirectory.dir("generated/legal/legal"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/legal"))
tasks.matching { it.name != copyLegalAssets.name && Regex("(merge.*Assets|.*Lint.*|lint.*)").matches(it.name) }
    .configureEach { dependsOn(copyLegalAssets) }
