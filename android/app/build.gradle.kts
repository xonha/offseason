plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val libtorrent4jVersion = "2.1.0-39"

android {
    namespace = "app.offseason"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.xonha.offseason"
        minSdk = 24
        // Sideloaded only. A TV running Android 12 delivered BOOT_COMPLETED after its 20 s
        // exemption had expired, and apps targeting 31+ may not start a foreground service then.
        //noinspection ExpiredTargetSdkVersion
        targetSdk = 30
        versionCode = 1
        versionName = "0.1.0"

        // Android TV boxes are arm only. Skipping x86 keeps the torrent engine
        // from tripling the APK for architectures nobody installs this on.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
            // -PemulatorAbi adds x86_64 so the APK also runs on an emulator.
            if (project.hasProperty("emulatorAbi")) abiFilters += "x86_64"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
            )
        }
        jniLibs {
            // libtorrent is ~30 MB of uncompressed .so. This app is sideloaded from a GitHub
            // release onto a TV, so download size matters far more than the extra copy the
            // installer leaves on internal storage.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // The real org.json: android.jar only has stubs on the unit-test classpath.
    testImplementation("org.json:json:20240303")
    // QR code of the panel address on the TV screen.
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // BitTorrent fallback for magnet streams (libtorrent 2.x via JNI).
    implementation("org.libtorrent4j:libtorrent4j:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-x86_64:$libtorrent4jVersion")
}
