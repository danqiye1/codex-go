plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

val mobile = !providers.gradleProperty("coreOnly").isPresent
if (mobile) apply(plugin = "com.android.library")

kotlin {
    jvmToolchain(21)
    jvm()
    if (mobile) androidTarget()
    if (System.getProperty("os.name") == "Mac OS X") {
        listOf(iosArm64(), iosSimulatorArm64()).forEach {
            it.binaries.framework { baseName = "Shared"; isStatic = true }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.ktor.core)
            implementation(libs.ktor.websockets)
            implementation(libs.coroutines.core)
            implementation(libs.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmMain.dependencies { implementation(libs.ktor.okhttp) }
        if (mobile) getByName("androidMain").dependencies { implementation(libs.ktor.okhttp) }
        if (System.getProperty("os.name") == "Mac OS X") {
            getByName("iosMain").dependencies { implementation(libs.ktor.darwin) }
        }
    }
}

if (mobile) extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "dev.codexgo.shared"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

tasks.register<JavaExec>("liveSmoke") {
    group = "verification"
    description = "Read-only handshake/list/reconnect against CODEX_SMOKE_URL (no model turn)."
    val target = kotlin.targets.getByName("jvm")
    val compilation = target.compilations.getByName("test")
    dependsOn(compilation.compileTaskProvider)
    classpath = files(compilation.output.allOutputs, compilation.runtimeDependencyFiles)
    mainClass.set("dev.codexgo.core.LiveSmokeKt")
}
