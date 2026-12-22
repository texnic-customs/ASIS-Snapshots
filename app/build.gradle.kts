plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val updateFeedUrl = "https://api.github.com/repos/texnic-customs/ASIS/releases/latest"
// Enable short links only after deploying and verifying our own Pages project.
val pagesHost = providers.environmentVariable("ASIS_PAGES_HOST").orElse("asis-music.pages.dev").get()
require(pagesHost.isEmpty() || pagesHost.matches(Regex("""[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.pages\.dev""")))

android {
    sourceSets["main"].java.srcDir("src/phone/java")
    namespace = "music.tune.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
        applicationId = "ru.texnic.music"
        minSdk = 26
        targetSdk = 35
        buildConfigField("boolean", "IS_WATCH", "false")
        versionCode = 164
        versionName = "2.5.6"
        for (field in listOf("ASIS_ADMIN_VERIFIER", "ASIS_HQ_VERIFIER")) {
            val verifier = providers.environmentVariable(field).orElse("").get()
            require(verifier.isEmpty() || verifier.matches(Regex("[a-f0-9]{32}:[a-f0-9]{64}")))
            buildConfigField("String", field, "\"$verifier\"")
        }
        buildConfigField("String", "UPDATE_FEED_URL", "\"$updateFeedUrl\"")
        buildConfigField("String", "ASIS_PAGES_HOST", "\"$pagesHost\"")
        if (pagesHost.isNotEmpty()) manifestPlaceholders["asisPagesHost"] = pagesHost
    }

    if (pagesHost.isNotEmpty()) {
        for (variant in listOf("debug", "release")) {
            sourceSets.getByName(variant).manifest.srcFile("src/pages/AndroidManifest.xml")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        debug {
            for (field in listOf("ASIS_ADMIN_VERIFIER", "ASIS_HQ_VERIFIER")) {
                buildConfigField("String", field, "\"\"")
            }
        }
    }
    buildFeatures { buildConfig = true }
    // Keep multi-ABI speech libraries compressed in the universal APK.
    packaging { jniLibs.useLegacyPackaging = true }
    // Optional local reference tracks are excluded from standard builds.
    val sqAssets = providers.environmentVariable("ASIS_SQ_ASSETS").orNull
    if (!sqAssets.isNullOrBlank()) {
        sourceSets["main"].assets.srcDir(sqAssets)
        androidResources.noCompress += "zip"
    }
}

kotlin { jvmToolchain(21); compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    // The transitively requested Fragment 1.0 predates Activity Result callbacks.
    constraints { implementation("androidx.fragment:fragment:1.8.6") }
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Fail a release build if the current version lacks an in-app summary.
val summariesFile = rootProject.file("app/src/main/java/music/tune/android/ReleaseSummary.kt")
val releaseVersion = requireNotNull(android.defaultConfig.versionName)
val checkReleaseSummary by tasks.registering {
    inputs.file(summariesFile)
    inputs.property("version", releaseVersion)
    doLast {
        val entries = summariesFile.readText().split("\n    ReleaseSummary(").drop(1)
        val entry = entries.singleOrNull { it.startsWith("\"$releaseVersion\",") }.orEmpty()
        val notes = entry.substringAfter("listOf(", "").substringBefore("), listOf(")
        check(notes.contains('"')) { "Добавьте сводку этой платформы в ReleaseSummary.kt для $releaseVersion" }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSummary) }
