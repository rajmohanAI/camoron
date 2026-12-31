import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.aboutlibraries)
}

// Read from environment variables first, then from ~/.gradle/gradle.properties for a local signed build.
val uploadKey = listOf(
    "CAMORON_UPLOAD_STORE_FILE",
    "CAMORON_UPLOAD_STORE_PASSWORD",
    "CAMORON_UPLOAD_KEY_ALIAS",
    "CAMORON_UPLOAD_KEY_PASSWORD",
).associateWith { System.getenv(it) ?: providers.gradleProperty(it).orNull }

android {
    namespace = "com.camoron.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.camoron.app"
        minSdk = 26
        targetSdk = 36
        // CI numbers each build, so the phone's App info shows which build is installed.
        // The release workflow passes its own run number, so every upload to Play has a higher versionCode.
        val build = (System.getenv("CAMORON_VERSION_CODE") ?: System.getenv("GITHUB_RUN_NUMBER"))?.toIntOrNull() ?: 1
        versionCode = build
        versionName = System.getenv("CAMORON_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.1.$build"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The tester build hides the normal app's launcher icon behind its own Auto test screen.
        manifestPlaceholders["mainLauncherCategory"] = "android.intent.category.LAUNCHER"
    }

    signingConfigs {
        // Shared debug key so CI builds install over each other. Debug only; release signing is separate.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // Play upload key. It never lives in the repository: the release workflow writes the keystore
        // from a GitHub secret and passes the passwords as environment variables (see docs/release-signing.md).
        // Without them, release builds come out unsigned, which is what pull-request CI checks.
        if (uploadKey.values.all { !it.isNullOrBlank() }) {
            create("upload") {
                storeFile = file(uploadKey.getValue("CAMORON_UPLOAD_STORE_FILE")!!)
                storePassword = uploadKey["CAMORON_UPLOAD_STORE_PASSWORD"]
                keyAlias = uploadKey["CAMORON_UPLOAD_KEY_ALIAS"]
                keyPassword = uploadKey["CAMORON_UPLOAD_KEY_PASSWORD"]
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("upload")?.let { signingConfig = it }
        }
        // A fast build for trying on a phone: optimised like a release (not debuggable, so the app
        // runs at full speed) but signed with the shared debug key so it installs over CI builds.
        create("fast") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
        // "Camoron Tester": a separate app (installs beside Camoron) that opens on a self-running
        // test of every camera mode the phone offers, then shares a report with the photos taken.
        // Its own code lives in src/autotest. (Build type names can't start with "test".)
        create("autotest") {
            initWith(getByName("fast"))
            applicationIdSuffix = ".tester"
            versionNameSuffix = "-tester"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            manifestPlaceholders["mainLauncherCategory"] = "android.intent.category.DEFAULT"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // The face and hair models are memory-mapped straight from the APK, which needs them uncompressed.
    androidResources {
        noCompress += listOf("tflite", "task")
    }
}

// Settings > Open-source notices reads res/raw/aboutlibraries.json, which this plugin writes at build
// time from every library the app depends on, plus the AI models and data in config/aboutlibraries
// (they ship as files, so no build tool can find them).
aboutLibraries {
    configPath = rootProject.file("config/aboutlibraries").absolutePath
    // The screen shows names, versions, websites and licences only.
    excludeFields = arrayOf("developers", "funding", "scm", "organization")
    prettyPrint = false
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.core.designsystem)
    implementation(projects.data.billing)
    implementation(projects.data.camera)
    implementation(projects.data.media)
    implementation(projects.data.processing)
    implementation(projects.data.settings)
    implementation(projects.feature.onboarding)
    implementation(projects.feature.plus)
    implementation(projects.feature.camera)
    implementation(projects.feature.settings)
    implementation(projects.feature.editor)
    implementation(projects.engine)
    implementation(projects.domain)

    implementation(libs.androidx.core.ktx)
    // Applies the libraries' start-up profiles (Compose and others), so screens are compiled ahead of time.
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.kotlinx.serialization.json)
    // Runs photo optimisation in the background, even after the share menu has closed.
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.exifinterface)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
}
