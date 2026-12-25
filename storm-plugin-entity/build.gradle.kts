import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.storm.plugin.entity"
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compileSdk { version = release(libs.versions.android.compile.sdk.get().toInt()) }
        compilerOptions { jvmTarget = JvmTarget.JVM_11 }
        optimization {
            consumerKeepRules.file("consumer-rules.pro")
            consumerKeepRules.publish = true
        }
    }
    jvm()

    sourceSets {
        commonMain.dependencies {
            api(projects.stormClient)
            api(libs.kotlinx.coroutines.core)
        }
        // android 与 jvm 共用的实现。显式建中间源集，避免同一目录挂两次让 Dokka 拒绝。
        // A real intermediate source set; Dokka rejects duplicate source roots.
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
            dependencies { implementation(kotlin("reflect")) }
        }
        androidMain.get().dependsOn(jvmSharedMain)
        jvmMain.get().dependsOn(jvmSharedMain)
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(projects.stormDriverAndroidxSqlite)
            implementation(libs.androidx.sqlite.bundled)
        }
        all { languageSettings.optIn("com.zxhhyj.storm.ExperimentalStormApi") }
    }
}
