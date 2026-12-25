plugins {
    alias(libs.plugins.kotlin.jvm)
}

// JDBC 是 JVM 专有传输：服务端的 JVM 版本（以及仍在用 sqlite-jdbc 的模块）走这条路径。
// 原生服务端仍用 storm-driver-sqlx4k。
kotlin {
    explicitApi()
}

dependencies {
    api(projects.stormCore)
    // StormDriver exposes Flow in its signatures and the driver dispatches onto
    // Dispatchers.IO, so coroutines are part of this module's public surface.
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.sqlite.jdbc)
}
