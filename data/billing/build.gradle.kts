import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.camoron.data.billing"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Play Console > Monetise > Monetisation setup > Licensing: the app's public key (Base64). It is
        // public, so it can live in gradle.properties as camoron.playLicenseKey. When set, purchases whose
        // Play signature doesn't match are ignored; when empty (as until the Play Console exists), the
        // check is skipped.
        val licenseKey = providers.gradleProperty("camoron.playLicenseKey")
            .orElse(providers.environmentVariable("PLAY_LICENSE_KEY"))
            .getOrElse("")
        buildConfigField("String", "PLAY_LICENSE_KEY", "\"$licenseKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(libs.play.billing)
    implementation(libs.androidx.datastore)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
}
