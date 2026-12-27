import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    explicitApi()
    compilerOptions { jvmTarget = JvmTarget.JVM_11 }
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

dependencies {
    api(libs.coroutines.core)
    implementation(libs.nimbus)
    testImplementation(libs.junit)
}

tasks.test {
    useJUnit { excludeCategories("io.authika.android.core.Live") }
}

// Needs the synthetic issuer on port 8081. See README.md.
tasks.register<Test>("liveTest") {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnit { includeCategories("io.authika.android.core.Live") }
    outputs.upToDateWhen { false }
}
