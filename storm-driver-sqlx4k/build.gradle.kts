import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// 目标集合与 sqlx4k 实际发布的平台保持一致：jvm + linux/mingw。
// 服务端不跑在 Android 上，所以这里没有 android() 目标。
// Targets mirror what sqlx4k publishes; there is no android() target on purpose.
kotlin {
    explicitApi()

    jvm()
    linuxArm64()
    linuxX64()
    mingwX64()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    dependencies {
        api(projects.stormCore)
        api(libs.sqlx4k)
    }

    sourceSets {
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.core)
        }
        // 原生链路冒烟：JVM 上的集成测试走 JDBC 变体，Native 走各自的 FFI，
        // 两条路径必须分别验证。
        linuxX64Test.dependencies {
            implementation(projects.stormDialectPostgresql)
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.sqlx4k.postgres)
        }
    }

    sourceSets.all {
        languageSettings {
            optIn("com.zxhhyj.storm.ExperimentalStormApi")
        }
    }
}

tasks.matching { it.name == "linuxX64Test" }.configureEach {
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}
