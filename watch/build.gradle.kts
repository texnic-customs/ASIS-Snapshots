plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "music.tune.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        // Wear Data Layer checks the application ID and signing certificate of both APKs.
        applicationId = "ru.texnic.music"
        minSdk = 30
        targetSdk = 35
        buildConfigField("boolean", "IS_WATCH", "true")
        buildConfigField("String", "ASIS_PAGES_HOST", "\"\"")
        versionCode = 145
        versionName = "2.2.0"
        buildConfigField("String", "ASIS_ADMIN_VERIFIER", "\"\"")
        buildConfigField("String", "ASIS_HQ_VERIFIER", "\"\"")
        buildConfigField("String", "UPDATE_FEED_URL", "\"https://api.github.com/repos/texnic-customs/ASIS/releases/latest\"")
    }
    sourceSets["main"].apply {
        java.srcDir("../app/src/main/java")
        java.srcDir("../app/src/main/kotlin")
        res.srcDir("../app/src/main/res")
        assets.srcDir("../app/src/main/assets")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "watch.pro")
        }
    }
    buildFeatures { buildConfig = true }
    packaging { jniLibs.useLegacyPackaging = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(21); compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("androidx.wear.tiles:tiles:1.4.1")
    implementation("androidx.wear.protolayout:protolayout:1.2.1")
    implementation("androidx.concurrent:concurrent-futures:1.2.0")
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
        val notes = entry.substringAfter("), listOf(", "")
        check(notes.contains('"')) { "Добавьте сводку этой платформы в ReleaseSummary.kt для $releaseVersion" }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSummary) }
