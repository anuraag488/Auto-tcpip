import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

val libadbVersion = "3.1.1"
val ciVersionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 1
val ciVersionName = System.getenv("APP_VERSION_NAME").takeUnless { it.isNullOrBlank() } ?: "1.0"

android {
    namespace = "anu.autotcpip"
    compileSdk = 37

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "anu.autotcpip"
        minSdk = 30
        targetSdk = 37
        versionCode = ciVersionCode
        versionName = ciVersionName
        buildConfigField("String", "LIBADB_VERSION", "\"$libadbVersion\"")
    }

    signingConfigs {
        getByName("debug") {
            val ciKeystore = rootProject.file("debug.keystore")
            if (ciKeystore.exists()) {
                storeFile = ciKeystore
                storePassword = System.getenv("DEBUG_KEYSTORE_PASSWORD").takeUnless { it.isNullOrEmpty() } ?: "android"
                keyAlias = System.getenv("DEBUG_KEY_ALIAS").takeUnless { it.isNullOrEmpty() } ?: "androiddebugkey"
                keyPassword = System.getenv("DEBUG_KEY_PASSWORD").takeUnless { it.isNullOrEmpty() } ?: "android"
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    implementation("com.github.MuntashirAkon:libadb-android:$libadbVersion")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
}

