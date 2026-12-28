import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.chaquopy)
}

// `core/` is the single source of truth shared with the desktop app. It is resolved relative to
// this module (<repo>/android/backend -> <repo>/core) so the sync also works if the module is
// included from another Gradle build; nothing is ever copied into the source tree.
val coreSourceDir = layout.projectDirectory.dir("../../core")
val coreSyncDir = layout.buildDirectory.dir("generated/python")

/**
 * Sync the repository `core/` package into a generated Chaquopy source root.
 *
 * The synced tree ends up as `<build>/generated/python/core/`, so Python can `import core.*`
 * exactly like on desktop. Nothing is copied into the source tree; `core/` is never forked.
 */
val syncCorePython = tasks.register<Sync>("syncCorePython") {
    group = "build"
    description = "Sync repository core/ into the generated Chaquopy Python source directory"
    from(coreSourceDir) {
        exclude("**/__pycache__/**", "**/*.pyc", "**/*.pyo", "**/.DS_Store")
    }
    into(coreSyncDir.map { it.dir("core") })
}

// Chaquopy's Python tasks (pip requirements, bytecode compilation, asset merging, ...) must see
// the synced core package. `preBuild` covers the regular Android pipeline; the name-based hook
// covers the Chaquopy tasks that run before it.
tasks.configureEach {
    if (name != syncCorePython.name && (name.contains("Python") || name.startsWith("generate") && name.endsWith("Chaquopy"))) {
        dependsOn(syncCorePython)
    }
}
tasks.named("preBuild") {
    dependsOn(syncCorePython)
}

android {
    namespace = "com.ncmconverter.backend"
    compileSdk = 36
    // AGP 8.13 defaults libraries to build-tools 35.0.0; pin the documented 36.0.0 toolchain.
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // arm64-v8a for devices / Apple silicon emulators, x86_64 for x86_64 emulators.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            consumerProguardFiles("consumer-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // For a library, targetSdk only affects lint and unit/instrumented tests; the hosting
        // app declares the real targetSdk 36 in its own manifest.
        targetSdk = 36
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

chaquopy {
    defaultConfig {
        // Android runtime Python version. The build machine needs a matching `python3.13`.
        version = "3.13"
        pip {
            // Android dependencies are independent of the desktop requirements.txt.
            // Deliberately no numpy / Pillow: core/ncm.py falls back to Crypto.Util.strxor.
            install("pycryptodome==3.21.0")
            install("mutagen==1.47.0")
            install("pypinyin==0.55.0")
        }
    }
    sourceSets {
        getByName("main") {
            // Default src/main/python (contains ncm_bridge.py) + generated core/ sync output.
            srcDir(coreSyncDir.get().asFile.absolutePath)
        }
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
