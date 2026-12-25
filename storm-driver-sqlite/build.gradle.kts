import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

// 嵌入式 SQLite 传输：游标 SPI、SQLiteDriver，以及 connection = ... 的便利工厂。
// core 不再包含任何具体传输。
kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.storm.sqlite.driver"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compileSdk { version = release(libs.versions.android.compile.sdk.get().toInt()) }
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    jvm()
    linuxArm64()
    linuxX64()
    wasmJs { browser() }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    dependencies {
        api(projects.stormCore)
        api(libs.kotlinx.coroutines.core)
    }

    sourceSets.all {
        languageSettings {
            optIn("com.zxhhyj.storm.ExperimentalStormApi")
        }
    }
}
