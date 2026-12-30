@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.sqlx4k.Sqlx4kDriver
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import org.junit.Assume
import org.postgresql.ds.PGSimpleDataSource

/**
 * PostgreSQL 集成测试的连接设置。
 * 取值顺序：`STORM_TEST_PG_URL` / `STORM_TEST_PG_USER` /
 * `STORM_TEST_PG_PASSWORD`，然后是 nix 提供的本地实例所用的默认值。当没有任何实例可达时，
 * 测试会被跳过而不是判为失败，这样在没有数据库的机器上测试套件依然能跑。
 *
 * Connection settings for the PostgreSQL integration tests.
 *
 * Resolution order: `STORM_TEST_PG_URL` / `STORM_TEST_PG_USER` /
 * `STORM_TEST_PG_PASSWORD`, then a local default used by the nix-provided
 * instance. When nothing is reachable the tests are skipped rather than failed,
 * so the suite stays runnable on a machine without a database.
 */
internal object PostgresEnv {

    val url: String = System.getenv("STORM_TEST_PG_URL")
        ?: "postgresql://postgres@127.0.0.1:55432/stormtest"

    val user: String = System.getenv("STORM_TEST_PG_USER") ?: "postgres"

    val password: String = System.getenv("STORM_TEST_PG_PASSWORD") ?: ""

    /**
     * 当没有可达的 PostgreSQL 时，跳过调用它的那个测试。
     *
     * Skips the calling test when no PostgreSQL is reachable.
     */
    fun assumeAvailable() {
        val message = "PostgreSQL test database is not reachable; set STORM_TEST_PG_URL or start one."
        val available = reachable()
        if (System.getenv("STORM_TEST_REQUIRE_DATABASES") == "1") {
            check(available) { message }
        } else {
            Assume.assumeTrue(message, available)
        }
    }

    /**
     * 裸 sqlx4k 执行器，用于测试需要绕开 Storm 执行的维护 SQL。
     *
     * Raw sqlx4k executor, for maintenance SQL the tests need outside Storm.
     */
    fun admin() = PostgreSQL(url = url, username = user, password = password)

    fun jdbcDataSource(schema: String? = null) = PGSimpleDataSource().apply {
        setUrl("jdbc:postgresql://" + PostgresEnv.url.removePrefix("jdbc:").substringAfter("://").substringAfter("@"))
        user = PostgresEnv.user
        password = PostgresEnv.password
        connectTimeout = 5
        socketTimeout = 15
        if (schema != null) {
            currentSchema = schema
            applicationName = schema
        }
    }

    suspend fun withIsolatedSchema(block: suspend (String) -> Unit) {
        assumeAvailable()
        val schema = "storm_it_${UUID.randomUUID().toString().replace("-", "")}"
        val admin = jdbcDataSource()
        withContext(Dispatchers.IO) {
            admin.connection.use { connection ->
                connection.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            }
        }
        try {
            block(schema)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                admin.connection.use { connection ->
                    connection.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
                }
            }
        }
    }

    fun open(configure: com.zxhhyj.storm.database.ReadWriteDatabaseBuilder.() -> Unit = {}) =
        ReadWriteDatabase {
            driver = Sqlx4kDriver(
                db = PostgreSQL(url = url, username = user, password = password),
                dialect = PostgreSqlDialect,
            )
            version = 1
            configure()
        }

    private fun reachable(): Boolean {
        val hostPort = Regex("""//(?:[^@/]+@)?([^/:]+)(?::(\d+))?/""").find(url) ?: return false
        val host = hostPort.groupValues[1]
        val port = hostPort.groupValues[2].toIntOrNull() ?: 5432
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), 1_000) }
            true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * 便捷别名，让测试可以直接写 `db.transaction { … }` 而不必额外导入。
 *
 * Convenience alias so tests read as `db.transaction { … }` without extra imports.
 */
internal typealias TestDatabase = ReadWriteDatabase
