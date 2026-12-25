plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.storm.dialect.mysql"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compileSdk { version = release(libs.versions.android.compile.sdk.get().toInt()) }
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        }
    }

    jvm()
    linuxArm64()
    linuxX64()

    dependencies {
        api(projects.stormCore)
    }

    sourceSets.all {
        languageSettings {
            optIn("com.zxhhyj.storm.ExperimentalStormApi")
        }
    }
}
