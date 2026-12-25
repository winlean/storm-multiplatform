import java.time.Duration
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

tasks.withType<KotlinNativeTest>().configureEach {
    timeout.set(Duration.ofMinutes(5))
    testLogging.events("started", "failed")
}

kotlin {
    explicitApi()

    jvm {
        providers.gradleProperty("stormQueryApiFixture").orNull?.let { fixture ->
            compilations.create("queryApi") {
                defaultSourceSet.kotlin.srcDir(fixture)
                defaultSourceSet.dependencies {
                    implementation(projects.stormCore)
                    implementation(projects.stormPluginEntity)
                }
                compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xrender-internal-diagnostic-names") }
            }
        }
    }
    linuxArm64()
    linuxX64()

    sourceSets {
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(projects.stormCore)
            implementation(projects.stormDialectMysql)
            implementation(projects.stormDialectPostgresql)
            implementation(projects.stormClient)
            implementation(projects.stormPluginMigrations)
            implementation(projects.stormPluginMetrics)
            implementation(projects.stormPluginRetry)
            implementation(projects.stormPluginLogging)
            implementation(projects.stormPluginPragmas)
            implementation(projects.stormPluginCache)
            implementation(projects.stormPluginObserve)
            implementation(projects.stormDriverAndroidxSqlite)
            implementation(libs.androidx.sqlite.bundled)
        }
    }
}
