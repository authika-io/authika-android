plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.authika.android.compose"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures { compose = true }
    lint {
        warningsAsErrors = true
        // Versions are pinned on purpose and reviewed by hand.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi", "UseKtx")
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":core"))
    api(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.lifecycle.compose)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
    androidTestImplementation(libs.compose.test.junit4)
    androidTestImplementation(libs.compose.test.accessibility)
    debugImplementation(libs.compose.test.manifest)
}
