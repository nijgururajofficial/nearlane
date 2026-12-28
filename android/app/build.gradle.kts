import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.nearlane.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.nearlane.android"
        minSdk = 29 // First release with TLS 1.3 in the platform.
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    // Not shrunk: it saves little here, and code that is found by name, such as the messages, would need rules to survive it.
    buildTypes.getByName("release") { isMinifyEnabled = false }
    // The key for public builds stays outside the project. See docs/releasing.md.
    val keystore = System.getenv("NEARLANE_KEYSTORE")
    if (!keystore.isNullOrEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("NEARLANE_KEYSTORE_PASSWORD")
            keyAlias = "nearlane"
            keyPassword = System.getenv("NEARLANE_KEYSTORE_PASSWORD")
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("release") }
    } else if (!providers.gradleProperty("unsignedRelease").isPresent) {
        // Phones refuse an unsigned app, so don't let one look like a finished release.
        tasks.matching { it.name == "packageRelease" }.configureEach {
            doFirst { throw GradleException("No signing key. Set NEARLANE_KEYSTORE as in docs/releasing.md, or add -PunsignedRelease to only check that it builds.") }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The privacy page the app shows is the public one.
    sourceSets["main"].assets.srcDir("../../site")
    buildFeatures { compose = true; buildConfig = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
}
