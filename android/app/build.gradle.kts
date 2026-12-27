import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Single version source, shared with the desktop app (version.py).
val appVersionName: String = run {
    val file = rootProject.projectDir.parentFile.resolve("version.py")
    val match = Regex("""__version__\s*=\s*"([^"]+)"""").find(file.readText())
    match?.groupValues?.get(1) ?: "0.0.0"
}
val appVersionCode: Int = run {
    val parts = appVersionName.split(".").map { it.toIntOrNull() ?: 0 }
    ((parts.getOrElse(0) { 0 } * 10000) + (parts.getOrElse(1) { 0 } * 100) + parts.getOrElse(2) { 0 })
        .coerceAtLeast(1)
}

plugins {
    id("com.android.application")
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // NOTE: Chaquopy is applied by :backend only (the Android plugin allows one Chaquopy module per
    // app). The backend AAR transitively ships the Python runtime, stdlib, pip packages and core/.
}

android {
    namespace = "com.ncmconverter.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.ncmconverter.app"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Backend ships arm64-v8a (devices / Apple silicon emulators) + x86_64 (x86_64 emulators).
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":backend"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
}
