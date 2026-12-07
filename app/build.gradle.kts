import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from the environment (CI) or from keystore.properties
// at the project root (local builds). Without either the release build stays
// unsigned, which is what a plain `assembleRelease` used to produce.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
fun signingValue(env: String, key: String): String? =
    System.getenv(env) ?: keystoreProperties.getProperty(key)
val releaseStoreFile = signingValue("VOIDPULSE_KEYSTORE", "storeFile")

android {
    namespace = "org.voidpulse"
    compileSdk = 37

    ndkVersion = "30.0.15729638"

    defaultConfig {
        applicationId = "org.voidpulse"
        minSdk = 26
        targetSdk = 36
        // CI passes these from the release tag; local builds keep the defaults.
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("versionName") as String?) ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                // Oboe ships C++17 headers; the shared STL keeps the APK from
                // carrying a second copy per library once more land here.
                arguments += listOf("-DANDROID_STL=c++_shared")
                // Debug native code was built -O0: soxr alone cost ~8% of a core on
                // a 44.1->48 conversion. Keep symbols, optimise.
                arguments += listOf("-DCMAKE_C_FLAGS_DEBUG=-O2 -g", "-DCMAKE_CXX_FLAGS_DEBUG=-O2 -g")
            }
        }
        // The probe is only ever run on real hardware, and x86 emulator
        // images have no MMAP path to measure anyway.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = signingValue("VOIDPULSE_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("VOIDPULSE_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("VOIDPULSE_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseStoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    buildFeatures {
        compose = true
        // Oboe is distributed as an AAR with prefab metadata.
        prefab = true
    }

    testOptions {
        unitTests { isReturnDefaultValues = true }
    }

    lint {
        // Every ExoPlayer entry point is @UnstableApi -- that is how Media3
        // ships. The Kotlin opt-in is on the functions that use them, which is
        // what the compiler checks; lint's experimental-annotation detector
        // does not follow Kotlin's @OptIn through Compose default arguments,
        // so it reports the same call sites the compiler already accepted.
        disable += "UnsafeOptInUsageError"
        // Failing the build on a newer library being available makes the build
        // depend on the network's mood.
        disable += "GradleDependency"
        warningsAsErrors = false
        abortOnError = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.rt)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.prev)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.extended)
    implementation(libs.androidx.lifecycle.vm.c)
    implementation(libs.androidx.lifecycle.runtime.c)
    implementation(libs.androidx.navigation)
    implementation(libs.coroutines.android)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.ui.compose)
    implementation(libs.coil.compose)
    implementation(libs.okhttp)
    implementation(libs.androidx.work)
    implementation(libs.androidx.datastore)
    implementation(libs.oboe)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    // org.json ships with Android, but the unit-test android.jar only has stubs;
    // this puts the real implementation on the test classpath.
    testImplementation(libs.json.jvm)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
