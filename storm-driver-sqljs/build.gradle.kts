plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    explicitApi()

    // 只在浏览器里用：sql.js 把 SQLite 编译成 wasm，同步跑在主线程。
    wasmJs {
        browser()
    }

    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    dependencies {
        implementation(projects.stormCore)
        api(projects.stormDriverSqlite)
    }

    sourceSets {
        val wasmJsMain by getting {
            dependencies {
                implementation(npm("sql.js", "1.17.0"))
            }
        }
    }
}

kotlin.sourceSets.all {
    languageSettings {
        optIn("com.zxhhyj.storm.ExperimentalStormApi")
    }
}
