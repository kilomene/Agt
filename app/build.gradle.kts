plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.novainc.agt"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.novainc.agt"
        minSdk = 26
        // targetSdk stays at 28 on purpose: Android's SELinux policy
        // for apps targeting 29+ denies execve of files in the app
        // data dir, which is exactly where the native bootstrap
        // tree lives (the Bionic binaries NativeLinux executes
        // from the app's own prefix), so at 34 its bash could
        // never start ("Permission denied" on the phone, v1.6.3).
        // Every app that executes binaries from its data dir
        // (Termux included) targets 28 for this reason.
        // compileSdk stays 34; only the target is pinned.
        targetSdk = 28
        versionCode = 57
        versionName = "1.7.21"
        // Client config injected at build time from CI secrets (GitHub
        // repo secrets SUPABASE_ANON_KEY and TUNNEL_TOKEN). Local builds
        // without the env vars build with empty values and the legs
        // report not-configured, exactly like before.
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${System.getenv("SUPABASE_ANON_KEY") ?: ""}\"")
        buildConfigField("String", "TUNNEL_TOKEN", "\"${System.getenv("TUNNEL_TOKEN") ?: ""}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Permanent signing identity (v1.6.14): CI materializes ONE fixed
    // keystore from the repo secret AGT_KEYSTORE_B64 and points
    // AGT_KEYSTORE_FILE / AGT_KEYSTORE_PASSWORD at it, so every build
    // carries the same certificate and Android accepts each new
    // version as an UPDATE over the installed one, keeping all app
    // data. Before this, every CI run generated a throwaway debug
    // key, Android rejected every in-place update, and the only way
    // to install the next version was uninstall first, which wiped
    // pairing, deployments and every stored file. Local builds
    // without the env vars keep the default debug signing.
    signingConfigs {
        if (System.getenv("AGT_KEYSTORE_FILE") != null) {
            create("stable") {
                storeFile = file(System.getenv("AGT_KEYSTORE_FILE"))
                storePassword = System.getenv("AGT_KEYSTORE_PASSWORD")
                keyAlias = "agt"
                keyPassword = System.getenv("AGT_KEYSTORE_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            if (System.getenv("AGT_KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
        release {
            if (System.getenv("AGT_KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("stable")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        // Keep the rootfs asset uncompressed so the installer can copy it
        // by stream without depending on AssetFileDescriptor behaviour.
        noCompress += "bundle"
    }
    packaging {
        jniLibs {
            // The app EXECUTES its jniLibs (libproot.so, libcloudflared.so)
            // from the native library dir, and loads libagtpty.so (the
            // shell's PTY library) from there too, so they must be extracted to
            // real files at install time. Without legacy packaging AGP
            // stores them uncompressed inside the APK and File.exists()
            // on nativeLibraryDir is false on the phone, which shipped
            // as "cloudflared binary missing from the app install".
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // QR code rendering for the grammar generation 2 qrCode node,
    // plus family pairing show and scan. Reading runs on the
    // phone through this same bundled core. No outside scanning
    // service exists anywhere in the app.
    implementation("com.google.zxing:core:3.5.3")

    // HTTP for the Supabase and Firebase legs and rootfs download.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // JSON for the store, jobs and Supabase payloads (works in unit tests too).
    implementation("com.google.code.gson:gson:2.10.1")
    // Tar extraction of the rootfs, snapshots and bundles (pure Java).
    implementation("org.apache.commons:commons-compress:1.26.1")
    // Firebase: real FCM push (FirebaseMessagingService) plus the
    // RTDB doorbell. The app is registered in project agentlink-84609;
    // google-services.json is materialized by CI from a repo secret.
    val firebaseBom = platform("com.google.firebase:firebase-bom:33.3.0")
    implementation(firebaseBom)
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.firebase:firebase-database")

    // Ed25519 device identity and signed jobs (pure Java, all API levels).
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
