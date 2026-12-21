import java.security.KeyStore

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Nothing is configured at build time. The app is set up on the device, which is also why a
// published APK cannot contain anybody's pre-shared key: there is no field for it.

// Set by the workflow from the newest vX.Y.Z tag; absent in any other build.
val releaseVersionName = (findProperty("versionNameOverride") as String?)?.takeIf { it.isNotBlank() }
val releaseVersionCode = (findProperty("versionCodeOverride") as String?)?.toIntOrNull()

fun signingValue(env: String): String? = System.getenv(env)?.takeIf { it.isNotBlank() }

val keystoreFile = signingValue("KEYSTORE_FILE")
val keystorePassword = signingValue("KEYSTORE_PASSWORD")
// A .p12 written by PowerShell takes its entry name from the certificate's friendly name, which
// cannot be inspected without keytool, so with no alias configured the store's only one is used.
val keystoreAlias = signingValue("KEY_ALIAS") ?: keystoreFile?.let { path ->
    val f = file(path)
    if (f.isFile) {
        KeyStore.getInstance("PKCS12").run {
            f.inputStream().use { load(it, keystorePassword?.toCharArray()) }
            aliases().toList().firstOrNull()
        }
    } else null
}

android {
    namespace = "io.github.lcebot.clipsync"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "io.github.lcebot.clipsync"
        // 35 for two reasons. Pairing needs Conscrypt's native scrypt, which AOSP registers as
        // SecretKeyFactory.SCRYPT from android15-release on, and the only stretching below that
        // would be pure-Java PBKDF2, slower on a phone and weaker against brute force. The
        // system_server hooks are written and verified against android-15.0.0_r1. Lowering this
        // means changing Pairing and clipsync_pair together, since both ends must derive the same
        // key or pairing fails without saying why.
        minSdk = 35
        targetSdk = 37
        versionCode = releaseVersionCode ?: 1000
        versionName = releaseVersionName ?: "1.0"

        // The only native code is Compose's androidx.graphics:graphics-path, loaded on every API
        // level. The phones this app is for (Android 15 and up, rooted, with LSPosed) are 64-bit ARM.
        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (keystoreAlias != null) create("release") {
            storeFile = file(keystoreFile!!)
            storeType = "PKCS12"
            storePassword = keystorePassword
            keyAlias = keystoreAlias
            keyPassword = signingValue("KEY_PASSWORD") ?: keystorePassword
            // v3 carries the proof-of-rotation lineage, the only supported way to ever move the app
            // to another key; v1 is never consulted at this minSdk, and v4 needs its own .idsig file.
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    }

    // Unit tests run on the release type, so CI builds the APK from the classes the tests compiled.
    testBuildType = "release"

    buildTypes {
        release {
            if (keystoreAlias != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // The release build plus commands over adb (src/hooks), for testing several devices on one
        // desk. Removing it takes this block, src/hooks, src/release, the calls to TestHooks and the
        // workflow's test build step.
        create("hooks") {
            initWith(getByName("release"))
            isDebuggable = true
            versionNameSuffix = "-hooks"
        }
    }

    compileOptions {
        // libxposed api 102 uses sealed interfaces and records, which need Java 17.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // The one native library, Compose's graphics-path, ships already stripped, so there is nothing
    // left to strip.
    packaging {
        jniLibs {
            keepDebugSymbols += "**/*.so"
        }
    }
}

dependencies {
    // The LSPosed half runs inside system_server, which provides the API, so it is not packaged.
    compileOnly(libs.libxposed.api)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
}
