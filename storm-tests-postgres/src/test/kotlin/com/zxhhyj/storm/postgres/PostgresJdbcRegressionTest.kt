package com.zxhhyj.storm.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Instant

class PostgresJdbcRegressionTest {
    @Test
    fun independentOperationsCommitOnManualCommitPoolAndRestoreBorrowedSettings() = runBlocking {
        PostgresEnv.withIsolatedSchema { schema ->
            HikariDataSource(HikariConfig().apply {
                dataSource = PostgresEnv.jdbcDataSource(schema)
                maximumPoolSize = 1
                minimumIdle = 0
                isAutoCommit = false
                connectionTimeout = 2_000
            }).use { pool ->
                val driver = JdbcDriver(pool, PostgreSqlDialect)
                try {
                    driver.execute("CREATE TABLE entries(id BIGINT PRIMARY KEY)")
                    driver.execute("INSERT INTO entries VALUES (1)")
                    assertEquals(1L, driver.fetch("SELECT COUNT(*) FROM entries").single().value(0))
                    driver.transaction { driver.execute("INSERT INTO entries VALUES (2)") }
                    val inserted = driver.executeInsert("INSERT INTO entries VALUES (?) RETURNING id", listOf(3L), InsertKeySource.Returning)
                    assertEquals(InsertResult(1L, 3L), inserted)
                    val two = driver.executeInsert("INSERT INTO entries VALUES (4),(5) RETURNING id", keySource = InsertKeySource.Returning)
                    assertEquals(InsertResult(2L, null), two)
                    assertEquals(5L, driver.fetch("SELECT COUNT(*) FROM entries").single().value(0))
                    withContext(Dispatchers.IO) {
                        pool.connection.use { connection ->
                            assertFalse(connection.autoCommit)
                            connection.createStatement().use { statement ->
                                statement.executeQuery("SELECT COUNT(*) FROM entries").use { rows ->
                                    rows.next()
                                    assertEquals(5L, rows.getLong(1))
                                }
                            }
                            connection.rollback()
                        }
                    }
                } finally {
                    driver.closeAsync()
                }
            }
        }
    }

    @Test
    fun timestamptzAndZoneLessTimestampDecodeUnderNonUtcJvmDefault() = runBlocking {
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        try {
            PostgresEnv.withIsolatedSchema { schema ->
                val driver = JdbcDriver(PostgresEnv.jdbcDataSource(schema), PostgreSqlDialect)
                try {
                    driver.execute("CREATE TABLE timestamps(aware TIMESTAMPTZ, wall TIMESTAMP)")
                    val aware = Instant.parse("2026-12-01T10:15:30.123456Z")
                    val wall = Instant.parse("2026-03-08T02:30:00.123456Z")
                    driver.execute("INSERT INTO timestamps VALUES (?, TIMESTAMP '2026-03-08 02:30:00.123456')", listOf(aware))
                    val row = driver.fetch("SELECT aware, wall FROM timestamps").single()
                    assertEquals(aware, row.value(0))
                    assertEquals(wall, row.value(1))
                } finally {
                    driver.closeAsync()
                }
            }
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }
}
