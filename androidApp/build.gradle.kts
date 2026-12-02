plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val signingEnvironment = listOf("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it).orNull }
val releaseSigningConfigured = signingEnvironment.values.all { !it.isNullOrBlank() }
check(signingEnvironment.values.all { it == null } || releaseSigningConfigured) {
    "Release signing requires all four ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD variables."
}

android {
    namespace = "dev.codexgo.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.codexgo.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        manifestPlaceholders["cleartext"] = "false"
    }
    signingConfigs {
        if (releaseSigningConfigured) create("distribution") {
            storeFile = rootProject.file(signingEnvironment.getValue("ANDROID_KEYSTORE_PATH")!!)
            storePassword = signingEnvironment.getValue("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = signingEnvironment.getValue("ANDROID_KEY_ALIAS")
            keyPassword = signingEnvironment.getValue("ANDROID_KEY_PASSWORD")
        }
    }
    buildTypes {
        debug { manifestPlaceholders["cleartext"] = "true" }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("distribution")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.compose.material3)
    implementation(libs.compose.foundation)
    implementation(libs.compose.preview)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    debugImplementation(libs.compose.tooling)
}
