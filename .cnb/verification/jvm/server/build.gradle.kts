plugins {
    kotlin("jvm") version "2.4.21"
}

val stormVersion = providers.gradleProperty("stormVersion").get()
dependencies {
    testImplementation("com.zxhhyj:storm-driver-jdbc:$stormVersion")
    testImplementation("com.zxhhyj:storm-driver-sqlx4k:$stormVersion")
    testImplementation("com.zxhhyj:storm-dialect-postgresql:$stormVersion")
    testImplementation("com.zxhhyj:storm-dialect-mysql:$stormVersion")
    testImplementation("org.xerial:sqlite-jdbc:3.54.1.0")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
