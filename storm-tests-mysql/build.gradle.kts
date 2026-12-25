plugins {
    alias(libs.plugins.kotlin.jvm)
}

// MySQL / MariaDB 集成测试：JDBC 传输 + MySqlDialect。
dependencies {
    testImplementation(projects.stormCore)
    testImplementation(projects.stormPluginEntity)
    testImplementation(projects.stormPluginObserve)
    testImplementation(projects.stormDialectMysql)
    testImplementation(projects.stormDriverJdbc)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.mariadb.client)
    testImplementation(libs.hikaricp)
}

tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    useJUnit()
    testLogging {
        events("passed", "failed", "skipped")
    }
}
