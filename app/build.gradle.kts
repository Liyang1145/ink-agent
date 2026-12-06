import java.security.SecureRandom
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Release signing is read from a gitignored keystore.properties when present.
// F-Droid builds without that file, producing an unsigned APK it verifies against
// the published (signed) binary for reproducible builds.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val hasReleaseSigning = keystorePropertiesFile.exists()
val keystoreProperties = Properties().apply {
    if (hasReleaseSigning) keystorePropertiesFile.inputStream().use { load(it) }
}

android {
    namespace = "com.xnotes"
    compileSdk = 36
    // Pinned toolchain for the vendored native builds (F-Droid reproducibility).
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.inkagent"
        minSdk = 26
        targetSdk = 36
        versionCode = 46
        versionName = "0.6.30"
        // Built-in ClinePass key: injected at build time from the CI secret (env INK_BUILTIN_KEY), XOR-masked
        // with a per-build random pad so the plain key never appears in the dex/strings. Never committed;
        // local builds without the env get an empty key (no built-in provider).
        val builtinKey = (System.getenv("INK_BUILTIN_KEY") ?: "").trim()
        val pad = ByteArray(builtinKey.toByteArray(Charsets.UTF_8).size).also { SecureRandom().nextBytes(it) }
        val masked = builtinKey.toByteArray(Charsets.UTF_8).mapIndexed { i, b -> (b.toInt() xor pad[i].toInt()) and 0xff }
        buildConfigField("String", "BK_A", "\"" + masked.joinToString("") { "%02x".format(it) } + "\"")
        buildConfigField("String", "BK_B", "\"" + pad.joinToString("") { "%02x".format(it) } + "\"")
        // v0.6.30: built-in BearLab AI key (secret BEARLAB_KEY → env INK_BEARLAB_KEY), masked the same way.
        val bearlabKey = (System.getenv("INK_BEARLAB_KEY") ?: "").trim()
        val blPad = ByteArray(bearlabKey.toByteArray(Charsets.UTF_8).size).also { SecureRandom().nextBytes(it) }
        val blMasked = bearlabKey.toByteArray(Charsets.UTF_8).mapIndexed { i, b -> (b.toInt() xor blPad[i].toInt()) and 0xff }
        buildConfigField("String", "BL_A", "\"" + blMasked.joinToString("") { "%02x".format(it) } + "\"")
        buildConfigField("String", "BL_B", "\"" + blPad.joinToString("") { "%02x".format(it) } + "\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            // The tree-sitter parser tables gzip ~6x: compressed packaging keeps the
            // APK at ~12MB instead of ~30MB, at the cost of extract-on-install.
            useLegacyPackaging = true
        }
    }

    // F-Droid rejects the AGP dependency-metadata block in the APK signing block.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        // CI writes a fixed debug key here (secret DEBUG_KEYSTORE) so every build upgrades in place.
        val ciDebugKey = rootProject.file("ci-debug.keystore")
        if (ciDebugKey.exists()) getByName("debug") {
            storeFile = ciDebugKey
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // InkAgent: same id as release so debug builds upgrade the old com.inkagent app.
        }
        release {
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            // R8 shrinks/optimises release builds (see proguard-rules.pro for the few keeps). R8
            // output is reproducible (pinned AGP fixes the R8 version + mapping); the one
            // non-reproducible artefact, the baseline profile, is dropped below (see ArtProfile).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Lists every values-* translation in the manifest so Android 13+ offers a per-app language.
    androidResources {
        generateLocaleConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// F-Droid runs verified builds: its from-source APK must byte-match the released one. AGP's
// auto-merged baseline profile (assets/dexopt/baseline.prof, built from the Compose/AndroidX
// library profiles) is not reproducible across build hosts, so omit it from release builds.
// Tradeoff: slightly slower first-run startup (no ART pre-warm profile).
tasks.configureEach {
    if (name.contains("ArtProfile")) enabled = false
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.pdfbox.android)
    implementation(libs.androidsvg)
    implementation(libs.latex.base)
    implementation(libs.latex.parser)
    implementation(libs.latex.renderer)
    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.json)
}
