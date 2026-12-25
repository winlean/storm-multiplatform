plugins {
    alias(libs.plugins.kotlin.jvm)
}

// 只在 JVM 上验证服务端链路：sqlx4k 的 PostgreSQL 驱动是服务端用的，Android
// 上没有意义。CI 里给一个可连的 PostgreSQL（容器或服务），本地可用环境变量指定。
// Server-side verification only; point STORM_TEST_PG_URL at a reachable PostgreSQL.
dependencies {
    testImplementation(projects.stormCore)
    testImplementation(projects.stormPluginEntity)
    testImplementation(projects.stormPluginObserve)
    testImplementation(projects.stormDialectPostgresql)
    testImplementation(projects.stormDriverSqlx4k)
    testImplementation(projects.stormDriverJdbc)
    testImplementation(libs.sqlx4k.postgres)
    testImplementation(libs.postgresql.jdbc)
    testImplementation(libs.hikaricp)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.core)
}

tasks.test {
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    useJUnit()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
