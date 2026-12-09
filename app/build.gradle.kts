// :app, the 121GW Companion for Android (Jetpack Compose).  The protocol is in :meter121kit.
//
// Release signing: the "release" signing config exists only when the environment names a keystore
// (ANDROID_KEYSTORE_FILE, ANDROID_KEYSTORE_PASSWORD; the key alias is 121gw and its password is the store password).
// That is the CI release build; a debug build and a release build without those variables are not affected.

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val keystoreFile: String? = System.getenv("ANDROID_KEYSTORE_FILE")?.takeIf { it.isNotEmpty() }
val keystorePassword: String? = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }
val releaseSigned = keystoreFile != null && keystorePassword != null

android {
    namespace = "io.github.zombu4.meter121"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.zombu4.meter121"
        minSdk = 31
        targetSdk = 36
        versionCode = 4
        versionName = "1.2.3"
    }

    if (releaseSigned) {
        signingConfigs {
            create("release") {
                storeFile = file(keystoreFile!!)
                storePassword = keystorePassword
                keyAlias = "121gw"
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseSigned) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":meter121kit"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
