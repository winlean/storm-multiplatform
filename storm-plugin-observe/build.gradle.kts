import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.storm.plugin.observe"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compileSdk { version = release(libs.versions.android.compile.sdk.get().toInt()) }
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    jvm()
    linuxArm64()
    linuxX64()
    mingwX64()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    dependencies {
        api(projects.stormClient)
        implementation(libs.kotlinx.coroutines.core)
    }

    sourceSets.commonTest.dependencies {
        implementation(libs.kotlin.test)
    }
}

kotlin.sourceSets.all {
    languageSettings.optIn("com.zxhhyj.storm.ExperimentalStormApi")
}

tasks.withType<KotlinCompilationTask<*>>().configureEach {
    compilerOptions.freeCompilerArgs.addAll("-Xexpect-actual-classes")
}
