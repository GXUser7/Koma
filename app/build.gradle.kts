import java.util.Properties

plugins {
    id("com.android.application") version "9.3.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10"
    id("com.google.devtools.ksp") version "2.3.6"
}

val config = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}
android {
    namespace = "app.koma.reader"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "app.koma.reader"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.0-beta.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
        for (tracker in listOf("anilist", "shikimori")) for (key in listOf("client_id", "client_secret")) {
            val value = config.getProperty("$tracker.$key", "").replace("\\", "\\\\").replace("\"", "\\\"")
            buildConfigField("String", (tracker + "_" + key).uppercase(), "\"$value\"")
        }
    }
    androidResources {
        localeFilters += listOf("ru", "en")
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            manifestPlaceholders["appLabel"] = "Koma Dev"
        }
        release {
            manifestPlaceholders["appLabel"] = "Koma"
            isMinifyEnabled = true
            isShrinkResources = true
            // Sign with debug key so APK installs directly on tester devices and upgrades smoothly
            // over existing dev installs without wiping Room DB or downloaded models.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    packaging {
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/INDEX.LIST",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/DEPENDENCIES",
            "DebugProbesKt.bin",
            "kotlin-tooling-metadata.json"
        )
        jniLibs.pickFirsts += "**/libc++_shared.so"
        // Never bundle the build-time OpenCL ICD stub; resolve device /vendor/lib64/libOpenCL.so at runtime.
        jniLibs.excludes += "**/libOpenCL.so"
        // Extract .so files so ggml_backend_load_all_from_path() can discover runtime ARMv8/v9/OpenCL backends.
        jniLibs.useLegacyPackaging = true
    }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

// litertlm-android:0.20.1 ships Kotlin 2.4.0 metadata & transitive stdlib 2.4.0;
// pin stdlib/reflect to AGP 9.3.1's bundled Kotlin 2.2.10 and allow reading 2.4.0 metadata.
configurations.configureEach {
    resolutionStrategy.force(
        "org.jetbrains.kotlin:kotlin-stdlib:2.2.10",
        "org.jetbrains.kotlin:kotlin-stdlib-common:2.2.10",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.10",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.10",
        "org.jetbrains.kotlin:kotlin-reflect:2.2.10"
    )
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

tasks.withType<Test>().configureEach {
    val live = System.getProperty("koma.live") ?: "false"
    systemProperty("koma.live", live)
    if (live == "true") {
        outputs.upToDateWhen { false }
        testLogging {
            showStandardStreams = true
            events("passed", "failed", "skipped")
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.material3:material3:1.5.0-alpha26")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.graphics:graphics-shapes:1.1.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-process:2.11.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.palette:palette-ktx:1.0.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("io.insert-koin:koin-android:4.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("me.saket.telephoto:zoomable-image-coil3:0.19.0")
    implementation("com.github.Kotatsu-Redo:kotatsu-parsers-redo:d036a84e90") { isTransitive = false }
    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("androidx.collection:collection:1.5.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-korean:16.0.2")
    implementation("com.google.mlkit:translate:17.0.3")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}



