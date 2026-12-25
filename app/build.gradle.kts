import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.gradle.api.tasks.testing.Test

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
        versionCode = 80
        versionName = "1.7.44"
        // Client config injected at build time from CI secrets (GitHub
        // repo secrets SUPABASE_ANON_KEY and TUNNEL_TOKEN). Local builds
        // without the env vars build with empty values and the legs
        // report not-configured, exactly like before.
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${System.getenv("SUPABASE_ANON_KEY") ?: ""}\"")
        buildConfigField("String", "TUNNEL_TOKEN", "\"${System.getenv("TUNNEL_TOKEN") ?: ""}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // No abiFilters here. Each product flavor below
        // declares its own, so the two builds can never mix:
        // redmi10c is arm64 only exactly as the owner phone
        // has always installed, universal carries arm64-v8a,
        // armeabi-v7a and x86_64 for other phones. Root is
        // not part of install compatibility in either build:
        // no root requirement exists in the manifest or
        // here, and the installer decision is the ABI
        // folders in the APK against the phone ABI list.
    }

    // Two builds, never mixed, one codebase.
    //
    // redmi10c: the owner build. Continuity upgrade over
    // the installed AGT on the owner Redmi 10C: same
    // package id com.novainc.agt, same signer, arm64 only,
    // bootstrap bundled and pinned exactly as today, full
    // profile. Artifact name AGT_Redmi10C_<version>.apk.
    //
    // universal: the other phones build. Smaller RAM and
    // CPU compatibility: arm64, armv7 and x86_64 native
    // folders in one APK, detection first launch, RAM tier
    // profiles, per CPU bootstrap selection, signed
    // resumable download for packs that are not bundled.
    // Artifact name AGT_Universal_<version>.apk.
    //
    // Same applicationId in both on purpose. A different id
    // would let both run side by side on the owner phone
    // fighting over tunnel, dashboard and desk ports, and
    // would split the update and fleet identity road. Same
    // id plus the in app guard (core/BuildGuard.kt) warns
    // in plain words on the wrong phone and installing the
    // right build over it keeps all app data.
    flavorDimensions += "device"
    productFlavors {
        create("redmi10c") {
            dimension = "device"
            buildConfigField(
                "String", "FLAVOR_NAME", "\"redmi10c\""
            )
            buildConfigField(
                "String", "TARGET_PHONES",
                "\"Owner Redmi 10C, arm64, full profile\""
            )
            buildConfigField(
                "String", "BOOTSTRAP_MODE", "\"bundled\""
            )
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("universal") {
            dimension = "device"
            buildConfigField(
                "String", "FLAVOR_NAME", "\"universal\""
            )
            buildConfigField(
                "String", "TARGET_PHONES",
                "\"Other phones, arm64 armv7 x86_64, " +
                    "automatic RAM profile\""
            )
            buildConfigField(
                "String", "BOOTSTRAP_MODE",
                "\"bundled arm64, signed download other CPU\""
            )
            ndk {
                abiFilters += listOf(
                    "arm64-v8a", "armeabi-v7a", "x86_64"
                )
            }
        }
    }

    // The native binaries and the Linux bootstrap are staged by
    // Gradle itself (stageAgtNativeBinaries below), into generated
    // source dirs, on EVERY build road: local, CI and the store
    // rebuild alike. They used to be copied into jniLibs and
    // assets by one CI workflow shell step only, so any build that
    // did not pass through that exact step silently produced an
    // APK with no libcloudflared.so, no libproot.so, no
    // libagtpty.so and no bootstrap zip, and a fresh phone
    // install of that APK could never start the tunnel or the
    // NovaBase desk. Staging here, with sha256 pins verified
    // before packaging, makes a binary-less APK unbuildable.
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(
                project.layout.buildDirectory
                    .dir("generated/agtNative/jniLibs").get().asFile
            )
            assets.srcDir(
                project.layout.buildDirectory
                    .dir("generated/agtNative/assets").get().asFile
            )
        }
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

// Stage and pin-verify the native binaries and the Linux
// bootstrap. The pins for the bootstrap and the desk bundle must
// stay in step with AgtConfig.BOOTSTRAP_SHA256 and
// AgtConfig.DESK_BUNDLE_SHA256; the desk bundle asset itself is
// tracked in src/main/assets and verified here so a swapped or
// corrupted bundle fails the build instead of the fresh phone.
val stageAgtNativeBinaries by tasks.registering {
    description = "Stage pin verified native binaries and bootstrap per CPU"
    group = "build"
    val repoRoot = rootProject.projectDir
    val jniRoot = layout.buildDirectory.dir(
        "generated/agtNative/jniLibs"
    )
    val jniOut = layout.buildDirectory.dir(
        "generated/agtNative/jniLibs/arm64-v8a"
    )
    val jniArmv7Out = layout.buildDirectory.dir(
        "generated/agtNative/jniLibs/armeabi-v7a"
    )
    val jniX86Out = layout.buildDirectory.dir(
        "generated/agtNative/jniLibs/x86_64"
    )
    val assetsOut = layout.buildDirectory.dir("generated/agtNative/assets")
    val cloudflaredParts = listOf(
        "native-binaries/cloudflared-arm64.part00",
        "native-binaries/cloudflared-arm64.part01",
        "native-binaries/cloudflared-arm64.part02"
    ).map { File(repoRoot, it) }
    val bootstrapParts = listOf(
        "native-bootstrap/bootstrap-aarch64.zip.part1",
        "native-bootstrap/bootstrap-aarch64.zip.part2"
    ).map { File(repoRoot, it) }
    val proot = File(repoRoot, "native-binaries/proot-aarch64")
    val agtpty = File(repoRoot, "native-binaries/libagtpty.so")
    // libagtpty compiled from native-binaries/src/agtpty.c
    // with the NDK clang for API 26, the minSdk floor. The
    // arm64 library above keeps its long standing pin byte
    // for byte; these two are new files for the new CPUs.
    val agtptyArmv7 = File(
        repoRoot, "native-binaries/libagtpty-armeabi-v7a.so"
    )
    val agtptyX86 = File(
        repoRoot, "native-binaries/libagtpty-x86_64.so"
    )
    val deskBundle = File(projectDir, "src/main/assets/desk.bundle")
    inputs.files(
        cloudflaredParts + bootstrapParts + proot + agtpty +
            agtptyArmv7 + agtptyX86 + deskBundle
    )
    outputs.dir(jniRoot)
    outputs.dir(assetsOut)
    doLast {
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes).joinToString("") { "%02x".format(it) }
        fun joined(parts: List<File>, what: String): ByteArray {
            val out = ByteArrayOutputStream()
            for (part in parts) {
                check(part.isFile) { "$what part missing from the repo: $part" }
                out.write(part.readBytes())
            }
            return out.toByteArray()
        }
        fun pinned(bytes: ByteArray, pin: String, what: String): ByteArray {
            val got = sha256(bytes)
            check(got == pin) {
                "$what checksum mismatch: packaged bytes do not match " +
                    "the pin (got $got)"
            }
            return bytes
        }
        fun aarch64Elf(bytes: ByteArray, what: String): ByteArray {
            check(bytes.size >= 20 &&
                bytes[0] == 0x7f.toByte() &&
                bytes[1] == 'E'.code.toByte() &&
                bytes[2] == 'L'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            ) { "$what is not an ELF binary" }
            val lo = bytes[18].toInt() and 0xff
            val hi = bytes[19].toInt() and 0xff
            val machine = if (bytes[5].toInt() == 2) {
                hi or (lo shl 8)
            } else {
                lo or (hi shl 8)
            }
            check(machine == 183) {
                "$what is not an AArch64 ELF (ELF machine $machine)"
            }
            return bytes
        }
        fun elfFor(bytes: ByteArray, machineWanted: Int, what: String): ByteArray {
            check(bytes.size >= 20 &&
                bytes[0] == 0x7f.toByte() &&
                bytes[1] == 'E'.code.toByte() &&
                bytes[2] == 'L'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            ) { "$what is not an ELF binary" }
            val lo = bytes[18].toInt() and 0xff
            val hi = bytes[19].toInt() and 0xff
            val machine = if (bytes[5].toInt() == 2) {
                hi or (lo shl 8)
            } else {
                lo or (hi shl 8)
            }
            check(machine == machineWanted) {
                "$what ELF machine $machine, wanted $machineWanted"
            }
            return bytes
        }
        val jniDir = jniOut.get().asFile.apply { mkdirs() }
        val assetsDir = assetsOut.get().asFile.apply { mkdirs() }
        File(jniDir, "libcloudflared.so").writeBytes(
            aarch64Elf(
                pinned(
                    joined(cloudflaredParts, "cloudflared"),
                    "abe54a006acf9faf2d19ee9d953cb0d0804e92f59c5382a162e57b84d086f56f",
                    "cloudflared"
                ),
                "cloudflared"
            )
        )
        check(proot.isFile) { "proot binary missing from the repo: $proot" }
        File(jniDir, "libproot.so").writeBytes(
            aarch64Elf(
                pinned(
                    proot.readBytes(),
                    "fa10b1a7818c2f5b1dcb5834450570c368c9ecf66d31521509621b95c4538a45",
                    "proot"
                ),
                "proot"
            )
        )
        check(agtpty.isFile) { "libagtpty missing from the repo: $agtpty" }
        File(jniDir, "libagtpty.so").writeBytes(
            aarch64Elf(
                pinned(
                    agtpty.readBytes(),
                    "06aabdf71b7fbcd49e4a858f78f0ccd5d2b7c02777132a9ab81f80b9c8258152",
                    "libagtpty"
                ),
                "libagtpty"
            )
        )
        // Core shell CPUs: libagtpty only. No cloudflared, no
        // proot and no bootstrap asset is faked for these
        // folders. The app reads that absence through
        // DeviceArch and states it plainly, so a wrong CPU
        // binary can never be execed by mistake.
        val jniArmv7Dir = jniArmv7Out.get().asFile.apply { mkdirs() }
        check(agtptyArmv7.isFile) {
            "libagtpty armeabi-v7a missing from the repo: $agtptyArmv7"
        }
        File(jniArmv7Dir, "libagtpty.so").writeBytes(
            elfFor(
                pinned(
                    agtptyArmv7.readBytes(),
                    "31af31407903e45e714fe2e432639154c26bb639f8da397b6af3cf89f6294caa",
                    "libagtpty armeabi-v7a"
                ),
                40,
                "libagtpty armeabi-v7a"
            )
        )
        val jniX86Dir = jniX86Out.get().asFile.apply { mkdirs() }
        check(agtptyX86.isFile) {
            "libagtpty x86_64 missing from the repo: $agtptyX86"
        }
        File(jniX86Dir, "libagtpty.so").writeBytes(
            elfFor(
                pinned(
                    agtptyX86.readBytes(),
                    "3aa68514dbbb580c9e6af10b69797688442c5c5b2309eea82a2777e212e5b192",
                    "libagtpty x86_64"
                ),
                62,
                "libagtpty x86_64"
            )
        )
        File(assetsDir, "bootstrap-aarch64.zip").writeBytes(
            pinned(
                joined(bootstrapParts, "Linux bootstrap"),
                "b3ec7218caf34d6234879f4d493b0a4eb766f9f6e568c7f2d0b2f81689864cd4",
                "Linux bootstrap"
            )
        )
        check(deskBundle.isFile) {
            "NovaBase desk bundle missing from assets: $deskBundle"
        }
        pinned(
            deskBundle.readBytes(),
            "2afcbf290a3f95509052f3b6980f8a7bd43baf70284b45a1a349bf5464cd739f",
            "NovaBase desk bundle"
        )
    }
}

// Packaging and asset merging must never run ahead of staging,
// and a plain preBuild (the road every assemble takes) carries it
// too, so no build shape can skip the binaries.
tasks.matching {
    it.name == "preBuild" ||
        (it.name.startsWith("merge") &&
            (it.name.contains("Assets") || it.name.contains("JniLibFolders")))
}.configureEach {
    dependsOn(stageAgtNativeBinaries)
}

// Unit tests run fake desk servers on 127.0.0.1. The test worker
// must use the IPv4 stack from process start, matching the Gradle
// daemon setting in gradle.properties. Without it, some Linux
// network namespaces accept the client connection into a dual
// stack socket that the Java server socket never delivers, and
// OkHttp reports connection reset against a healthy fake desk.
tasks.withType<Test>().configureEach {
    systemProperty("java.net.preferIPv4Stack", "true")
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
