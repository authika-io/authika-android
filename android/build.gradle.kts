plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.authika.android"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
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
    implementation(libs.coroutines.android)
    implementation(libs.browser)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
}
