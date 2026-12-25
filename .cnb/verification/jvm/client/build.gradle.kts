plugins {
    kotlin("jvm") version "2.4.21"
}

val stormVersion = providers.gradleProperty("stormVersion").get()

dependencies {
    testImplementation("com.zxhhyj:storm-driver-androidx-sqlite:$stormVersion")
    testImplementation("androidx.sqlite:sqlite-bundled:2.7.1")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
