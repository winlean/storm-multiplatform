package com.zxhhyj.storm.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class PostgresMigrationLockTest {
    @Test
    fun theDialectTakesATransactionScopedLock() {
        val statement = PostgreSqlDialect.migrationLockStatement()
        assertNotNull(statement)
        assertTrue(statement.contains("pg_advisory_xact_lock"))
    }

    @Test
    fun concurrentInitializationsCreateAndMigrateExactlyOnce() = runBlocking {
        PostgresEnv.withIsolatedSchema { schema ->
            raceInitialization(schema, targetVersion = 1)
            raceInitialization(schema, targetVersion = 2)
        }
    }

    private suspend fun raceInitialization(isolatedSchema: String, targetVersion: Int) = withTimeout(25_000) {
        val racersReady = AtomicInteger()
        val allReady = CompletableDeferred<Unit>()
        val start = CompletableDeferred<Unit>()
        val callbackEntered = CompletableDeferred<Unit>()
        val allowCallback = CompletableDeferred<Unit>()
        val createRuns = AtomicInteger()
        val migrationRuns = AtomicInteger()
        val opened = AtomicInteger()
        val racers = (1..3).map {
            async(Dispatchers.IO) {
                HikariDataSource(HikariConfig().apply {
                    dataSource = PostgresEnv.jdbcDataSource(isolatedSchema)
                    maximumPoolSize = 1
                    minimumIdle = 0
                    connectionTimeout = 3_000
                    transactionIsolation = "TRANSACTION_READ_COMMITTED"
                }).use { pool ->
                    if (racersReady.incrementAndGet() == 3) allReady.complete(Unit)
                    start.await()
                    val db = openReadWriteDatabase {
                        driver = JdbcDriver(dataSource = pool, dialect = PostgreSqlDialect)
                        version = targetVersion
                        onDatabaseCreate {
                            createRuns.incrementAndGet()
                            callbackEntered.complete(Unit)
                            allowCallback.await()
                            execSQL("CREATE TABLE migration_events (step INTEGER PRIMARY KEY)")
                            execSQL("INSERT INTO migration_events VALUES (1)")
                        }
                        migrations {
                            migrate(1, 2) {
                                migrationRuns.incrementAndGet()
                                callbackEntered.complete(Unit)
                                allowCallback.await()
                                execSQL("INSERT INTO migration_events VALUES (2)")
                            }
                        }
                        onCreate { opened.incrementAndGet() }
                    }
                    try {
                        assertEquals(targetVersion, db.version)
                        assertEquals(isolatedSchema, db.fetch("SELECT current_schema()").single().value(0))
                        assertEquals(
                            targetVersion.toLong(),
                            db.fetch("SELECT value FROM storm_meta WHERE key = 'schema_version'").single().value(0),
                        )
                        assertEquals(
                            (1..targetVersion).toList(),
                            db.fetch("SELECT step FROM migration_events ORDER BY step")
                                .map { (it.value(0) as Number).toInt() }.toList(),
                        )
                    } finally {
                        withContext(NonCancellable) { db.shutdown() }
                    }
                }
            }
        }
        allReady.await()
        start.complete(Unit)
        callbackEntered.await()
        awaitCompetingAdvisoryLockWaiters(isolatedSchema)
        assertEquals(0, opened.get())
        allowCallback.complete(Unit)
        racers.awaitAll()
        assertEquals(3, opened.get())
        assertEquals(if (targetVersion == 1) 1 else 0, createRuns.get())
        assertEquals(if (targetVersion == 2) 1 else 0, migrationRuns.get())
    }

    private suspend fun awaitCompetingAdvisoryLockWaiters(schema: String) = withTimeout(8_000) {
        withContext(Dispatchers.IO) {
            PostgresEnv.jdbcDataSource().connection.use { connection ->
                connection.prepareStatement(
                    "SELECT COUNT(*) FROM pg_stat_activity " +
                        "WHERE application_name = ? AND wait_event_type = 'Lock' AND wait_event = 'advisory'",
                ).use { statement ->
                    statement.setString(1, schema)
                    while (true) {
                        val waiters = statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
                        if (waiters == 2) break
                        delay(25)
                    }
                }
            }
        }
    }
}
