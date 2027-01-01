import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val aatoVersionName = (findProperty("aatoVersionName") as String?) ?: "1.8.9"
val aatoVersionCode = (findProperty("aatoVersionCode") as String?)?.toIntOrNull() ?: 1_010_809_999
val aatoAppIdSuffix = (findProperty("aatoAppIdSuffix") as String?)?.trim().orEmpty()
val aatoAppLabel = (findProperty("aatoAppLabel") as String?)?.trim().orEmpty()

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use(::load)
}
val releaseKeystorePath = System.getenv("AATO_KEYSTORE_PATH") ?: keystoreProps.getProperty("storeFile")
val releaseKeystoreFile = releaseKeystorePath
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> File(path).takeIf { it.isAbsolute } ?: rootProject.file(path) }
    ?.takeIf { it.isFile }

android {
    namespace = "page.sharath.aato"
    compileSdk = 36

    defaultConfig {
        applicationId = "page.sharath.aato"
        if (aatoAppIdSuffix.isNotEmpty()) {
            applicationIdSuffix = aatoAppIdSuffix
        }
        manifestPlaceholders["appLabel"] = aatoAppLabel.ifEmpty { "@string/app_name" }
        minSdk = 31
        targetSdk = 36
        versionCode = aatoVersionCode
        versionName = aatoVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystoreFile != null) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = System.getenv("AATO_KEYSTORE_PASSWORD") ?: keystoreProps.getProperty("storePassword")
                keyAlias = System.getenv("AATO_KEY_ALIAS") ?: keystoreProps.getProperty("keyAlias")
                keyPassword = System.getenv("AATO_KEY_PASSWORD") ?: keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += setOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so",
            )
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        error += setOf("NewApi", "InlinedApi")
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.4.0")

    // Optical glass blur (Android 12+ / API 31+ RenderEffect) + G2 continuous squircle geometry
    implementation("dev.chrisbanes.haze:haze:1.7.2")
    implementation("dev.chrisbanes.haze:haze-materials:1.7.2")
    implementation("io.github.kyant0:capsule:2.1.3")

    // Optional on-device Shizuku integration for 1-tap WRITE_SECURE_SETTINGS grant (no PC needed)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // On-device high-accuracy neural ASR runtime (Parakeet TDT 0.6B / Moonshine via sherpa-onnx)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.k2fsa.sherpa:sherpa-onnx:2.0.4@aar")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
