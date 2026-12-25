import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.storm.sqlite"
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

    applyDefaultHierarchyTemplate()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    dependencies {
        implementation(projects.stormCore)
        api(projects.stormDriverSqlite)
    }

    sourceSets {
        // 共享给 android/jvm/native 的中间源集。同一目录重复挂到多个源集时，
        // Dokka 会拒绝生成文档（重复 root），所以这里显式建一层。
        // Dokka rejects the same source root in multiple source sets.
        val nonWebMain by creating { dependsOn(commonMain.get()) }
        androidMain.get().dependsOn(nonWebMain)
        jvmMain.get().dependsOn(nonWebMain)
        nativeMain.get().dependsOn(nonWebMain)
        commonMain.dependencies {
            api(libs.androidx.sqlite.sqlite)
        }
        androidMain.dependencies {
            api(libs.androidx.sqlite.sqlite)
            implementation(libs.androidx.sqlite.framework)
        }
        linuxArm64Main.dependencies {
            api(libs.androidx.sqlite.sqlite)
        }
        linuxX64Main.dependencies {
            api(libs.androidx.sqlite.sqlite)
        }
        // 浏览器里 SQLite 是 WASM 版，由 Web Worker 承载；驱动实现由 sqlite-web 提供
        wasmJsMain.dependencies {
            api(libs.androidx.sqlite.sqlite)
            api(libs.androidx.sqlite.web)
            api(libs.androidx.sqlite.async)
        }
    }

    sourceSets.all {
        languageSettings {
            optIn("com.zxhhyj.storm.ExperimentalStormApi")
        }
    }
}
