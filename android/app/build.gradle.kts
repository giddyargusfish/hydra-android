import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    // Proposed application id; not final until Giddy confirms (it can't change
    // after the first Play upload). See docs in the HydraNG project.
    namespace = "io.github.giddyargusfish.hydrang"
    compileSdk = 36
    // NDK r30 LTS: 16 KB page-aligned output by default. The .so files are
    // built by cargo-ndk (see scripts/build-android-jni.sh), not by Gradle.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "io.github.giddyargusfish.hydrang"
        minSdk = 24
        targetSdk = 36
        versionCode = 28
        versionName = "0.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 32-bit x86 is left out because libhydrang is not built for it.
        // With -PabiSplits (release builds) the splits block below picks the ABIs instead.
        if (!project.hasProperty("abiSplits")) {
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // android.jar stubs return defaults instead of throwing in JVM unit tests.
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Every release ships arm64-v8a, armeabi-v7a and universal APKs (-PabiSplits).
    splits {
        abi {
            isEnable = project.hasProperty("abiSplits")
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    packaging {
        jniLibs {
            // youtubedl-android ships Python and ffmpeg as lib*.zip.so archives
            // that it unpacks from nativeLibraryDir at first start, so the
            // libraries must be extracted on install (extractNativeLibs=true).
            useLegacyPackaging = true
            // Keeps 32-bit x86 out of the universal APK when abiFilters is off.
            excludes += "lib/x86/**"
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    // Video sites: CPython + yt-dlp + QuickJS, and ffmpeg/ffprobe (GPL-3.0).
    implementation(libs.youtubedl.android.library)
    implementation(libs.youtubedl.android.ffmpeg)
    // BitTorrent: libtorrent (BSD) through libtorrent4j (MIT), one native jar per ABI.
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.x8664)
    debugImplementation(libs.androidx.compose.ui.tooling)
    // Plain JVM unit tests for the pure logic (retry backoff, pause reasons).
    testImplementation(libs.junit)
    // Emulator checks (scripts/ci/device-checks.sh).
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
