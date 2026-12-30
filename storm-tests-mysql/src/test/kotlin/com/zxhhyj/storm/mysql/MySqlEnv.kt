@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.Assume
import org.mariadb.jdbc.MariaDbDataSource

/**
 * MySQL 集成测试的连接设置。
 * 取值顺序：`STORM_TEST_MYSQL_HOST` / `_PORT` / `_DB` / `_USER` /
 * `_PASSWORD`，然后是本地默认值。当没有实例可达时，测试会被跳过而不是判为失败。
 *
 * Connection settings for the MySQL integration tests.
 *
 * Resolution order: `STORM_TEST_MYSQL_HOST` / `_PORT` / `_DB` / `_USER` /
 * `_PASSWORD`, then a local default. When nothing is reachable the tests are
 * skipped instead of failed.
 */
internal object MySqlEnv {

    val host: String = System.getenv("STORM_TEST_MYSQL_HOST") ?: "127.0.0.1"
    val port: Int = System.getenv("STORM_TEST_MYSQL_PORT")?.toInt() ?: 53306
    val database: String = System.getenv("STORM_TEST_MYSQL_DB") ?: "stormtest"
    val user: String = System.getenv("STORM_TEST_MYSQL_USER") ?: "root"
    val password: String = System.getenv("STORM_TEST_MYSQL_PASSWORD") ?: ""

    private val jdbcUrl: String get() = "jdbc:mariadb://$host:$port/$database"

    fun pooledJdbcDataSource() = MariaDbDataSource("$jdbcUrl?connectTimeout=5000&socketTimeout=10000").apply {
        setUser(MySqlEnv.user)
        setPassword(MySqlEnv.password)
    }

    fun assumeAvailable() {
        val message = "MySQL test database is not reachable at $host:$port; set STORM_TEST_MYSQL_HOST or start one."
        val available = reachable()
        if (System.getenv("STORM_TEST_REQUIRE_DATABASES") == "1") {
            check(available) { message }
        } else {
            Assume.assumeTrue(message, available)
        }
    }

    private fun reachable(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 500) }
        true
    } catch (_: Throwable) {
        false
    }

    fun open(configure: com.zxhhyj.storm.database.ReadWriteDatabaseBuilder.() -> Unit = {}) =
        ReadWriteDatabase {
            driver = JdbcDriver(
                dataSource = MariaDbDataSource(jdbcUrl).apply {
                    setUser(MySqlEnv.user)
                    setPassword(MySqlEnv.password)
                },
                dialect = MySqlDialect,
            )
            version = 1
            configure()
        }
}
