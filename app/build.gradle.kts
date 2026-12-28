import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

// so a phone can be checked for which build it runs: yyMMddHH grows with every build
val builtAt: LocalDateTime = LocalDateTime.now()

plugins {
    alias(libs.plugins.android.app)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "io.github.tinkernamedferro.wwt"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.tinkernamedferro.wwt"
        minSdk = 31
        targetSdk = 35
        versionCode = builtAt.format(DateTimeFormatter.ofPattern("yyMMddHH")).toInt()
        versionName = "0.10"
        buildConfigField("String", "BUILT_AT", "\"${builtAt.format(DateTimeFormatter.ofPattern("d MMM yyyy HH:mm"))}\"")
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
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        // the model template is memory-mapped and patched
        noCompress += "tflite"
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.compose)
    implementation(libs.coroutines.android)
    implementation(libs.litert)
    // only to show whether Shizuku is running; this app never asks to use it
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
}
