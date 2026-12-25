package com.zxhhyj.storm.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalStormApi::class)
class PostgresJdbcPoolTest {
    private suspend fun withPool(
        poolSize: Int = 2,
        queryTimeoutSeconds: Int = 0,
        block: suspend (HikariDataSource, ReadWriteDatabase) -> Unit,
    ) = PostgresEnv.withIsolatedSchema { isolatedSchema ->
        val config = HikariConfig().apply {
            dataSource = PostgresEnv.jdbcDataSource(isolatedSchema)
            maximumPoolSize = poolSize
            minimumIdle = 0
            connectionTimeout = 2_000
            transactionIsolation = "TRANSACTION_READ_COMMITTED"
        }
        HikariDataSource(config).use { pool ->
            val db = openReadWriteDatabase {
                driver = JdbcDriver(
                    dataSource = pool,
                    dialect = PostgreSqlDialect,
                    queryTimeoutSeconds = queryTimeoutSeconds,
                )
                version = 1
                onDatabaseCreate {
                    execSQL("CREATE TABLE pool_entry (id BIGINT PRIMARY KEY)")
                }
            }
            try {
                assertEquals(isolatedSchema, db.scalar("SELECT current_schema()"))
                block(pool, db)
            } finally {
                withContext(NonCancellable) { db.shutdown() }
            }
        }
    }

    private suspend fun ReadWriteDatabase.scalar(sql: String): Any? = fetch(sql).single().value(0)

    private suspend fun ReadWriteDatabase.backendPid(): Long = (scalar("SELECT pg_backend_pid()") as Number).toLong()

    private suspend fun ReadWriteDatabase.rowCount(): Long = (scalar("SELECT COUNT(*) FROM pool_entry") as Number).toLong()

    @Test
    fun poolCapacityExhaustionAndCancellationRecover() = runBlocking {
        withPool { pool, db ->
            withTimeout(20_000) {
                val firstReady = CompletableDeferred<Long>()
                val secondReady = CompletableDeferred<Long>()
                val releaseSecond = CompletableDeferred<Unit>()
                val first = launch {
                    db.transaction {
                        db.execSQL("INSERT INTO pool_entry VALUES (1)")
                        firstReady.complete(db.backendPid())
                        awaitCancellation()
                    }
                }
                val second = async {
                    db.transaction {
                        db.execSQL("INSERT INTO pool_entry VALUES (2)")
                        val pid = db.backendPid()
                        secondReady.complete(pid)
                        releaseSecond.await()
                        assertEquals(pid, db.backendPid())
                    }
                }
                assertNotEquals(firstReady.await(), secondReady.await())
                assertEquals(2, pool.hikariPoolMXBean.activeConnections)
                assertEquals(2, pool.hikariPoolMXBean.totalConnections)

                val exhaustedSince = TimeSource.Monotonic.markNow()
                assertFailsWith<SQLTransientConnectionException> {
                    db.transaction { error("exhausted pool admitted another transaction") }
                }
                assertTrue(exhaustedSince.elapsedNow() in 1.seconds..7.seconds)

                val entered = AtomicBoolean(false)
                val waiting = launch {
                    db.transaction { entered.set(true) }
                }
                withTimeout(1_500) {
                    while (pool.hikariPoolMXBean.threadsAwaitingConnection == 0) delay(10)
                }
                // 阻塞中的 JDBC 借出可能要到 Hikari 的 connectionTimeout 才会观察到取消。
                // A blocked JDBC borrow may not observe cancellation until Hikari's connectionTimeout.
                withTimeout(7_000) { waiting.cancelAndJoin() }
                assertTrue(waiting.isCancelled)
                assertFalse(entered.get())
                assertEquals(2, pool.hikariPoolMXBean.activeConnections)

                first.cancelAndJoin()
                releaseSecond.complete(Unit)
                second.await()
                assertEquals(0, pool.hikariPoolMXBean.activeConnections)
                assertEquals(1L, db.rowCount())
                assertEquals(2L, (db.scalar("SELECT id FROM pool_entry") as Number).toLong())
                db.transaction { db.execSQL("INSERT INTO pool_entry VALUES (3)") }
                assertEquals(2L, db.rowCount())
            }
        }
    }

    @Test
    fun explicitIsolationControlsSnapshotVisibility() = runBlocking {
        withPool { _, db ->
            withTimeout(15_000) {
                for ((isolation, expectedLevel, expectedIncrease) in listOf(
                    Triple(TransactionIsolation.REPEATABLE_READ, "repeatable read", 0L),
                    Triple(TransactionIsolation.READ_COMMITTED, "read committed", 1L),
                )) {
                    val snapshot = CompletableDeferred<Pair<Long, Long>>()
                    val writerCommitted = CompletableDeferred<Unit>()
                    val reader = async {
                        db.transaction(TransactionOptions(isolation = isolation, readOnly = true)) {
                            assertEquals(expectedLevel, db.scalar("SHOW transaction_isolation"))
                            val initial = db.rowCount()
                            snapshot.complete(db.backendPid() to initial)
                            writerCommitted.await()
                            assertEquals(initial + expectedIncrease, db.rowCount())
                        }
                    }
                    val (readerPid, count) = snapshot.await()
                    db.transaction {
                        assertNotEquals(readerPid, db.backendPid())
                        db.execSQL("INSERT INTO pool_entry VALUES (?)", listOf(count + 1L))
                    }
                    writerCommitted.complete(Unit)
                    reader.await()
                    assertEquals(count + 1L, db.rowCount())
                }
            }
        }
    }

    @Test
    fun readOnlyAndIsolationAreRestoredOnCommitAndRollback() = runBlocking {
        withPool(poolSize = 1) { pool, db ->
            val originalPid = db.backendPid()
            val readOnly = TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE, readOnly = true)
            db.transaction(readOnly) {
                assertEquals(originalPid, db.backendPid())
                assertEquals("serializable", db.scalar("SHOW transaction_isolation"))
                assertEquals("on", db.scalar("SHOW transaction_read_only"))
                assertEquals(0L, db.rowCount())
            }
            assertPoolBaseline(pool, originalPid)

            val rejected = assertFailsWith<SQLException> {
                db.transaction(readOnly) {
                    assertEquals(originalPid, db.backendPid())
                    db.execSQL("INSERT INTO pool_entry VALUES (1)")
                }
            }
            assertEquals("25006", rejected.sqlState)
            assertPoolBaseline(pool, originalPid)

            assertFailsWith<IllegalStateException> {
                db.transaction(TransactionOptions(isolation = TransactionIsolation.REPEATABLE_READ)) {
                    db.execSQL("INSERT INTO pool_entry VALUES (1)")
                    error("rollback")
                }
            }
            assertPoolBaseline(pool, originalPid)
            db.transaction {
                assertEquals(originalPid, db.backendPid())
                assertEquals("read committed", db.scalar("SHOW transaction_isolation"))
                assertEquals("off", db.scalar("SHOW transaction_read_only"))
                assertEquals(0L, db.rowCount())
                db.execSQL("INSERT INTO pool_entry VALUES (2)")
            }
            assertEquals(2L, (db.scalar("SELECT id FROM pool_entry") as Number).toLong())
        }
    }

    private suspend fun assertPoolBaseline(pool: HikariDataSource, expectedPid: Long) = withContext(Dispatchers.IO) {
        pool.connection.use { connection ->
            assertTrue(connection.autoCommit)
            assertFalse(connection.isReadOnly)
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.transactionIsolation)
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(expectedPid, rows.getLong(1))
                }
            }
        }
    }

    @Test
    fun transactionBodyTimeoutRollsBackAndReleasesConnection() = runBlocking {
        withPool(poolSize = 1) { pool, db ->
            val originalPid = db.backendPid()
            val written = AtomicBoolean(false)
            assertFailsWith<TimeoutCancellationException> {
                db.transaction(TransactionOptions(isolation = TransactionIsolation.REPEATABLE_READ), timeout = 2.seconds) {
                    db.execSQL("INSERT INTO pool_entry VALUES (1)")
                    written.set(true)
                    awaitCancellation()
                }
            }
            assertTrue(written.get())
            assertPoolBaseline(pool, originalPid)
            assertEquals(0L, db.rowCount())
            db.transaction { db.execSQL("INSERT INTO pool_entry VALUES (2)") }
            assertEquals(1L, db.rowCount())
        }
    }

    @Test
    fun jdbcQueryTimeoutBoundsFetchAndExecuteAndRollsBack() = runBlocking {
        withPool(poolSize = 1, queryTimeoutSeconds = 1) { _, db ->
            val fetchSince = TimeSource.Monotonic.markNow()
            val fetchFailure = assertFailsWith<SQLException> {
                db.transaction {
                    db.execSQL("INSERT INTO pool_entry VALUES (1)")
                    db.fetch("SELECT pg_sleep(6)").single()
                }
            }
            assertEquals("57014", fetchFailure.sqlState)
            assertTrue(fetchSince.elapsedNow() < 5.seconds)
            assertEquals(0L, db.rowCount())

            val executeSince = TimeSource.Monotonic.markNow()
            val executeFailure = assertFailsWith<SQLException> { db.execSQL("SELECT pg_sleep(6)") }
            assertEquals("57014", executeFailure.sqlState)
            assertTrue(executeSince.elapsedNow() < 5.seconds)
            db.transaction { db.execSQL("INSERT INTO pool_entry VALUES (2)") }
            assertEquals(1L, db.rowCount())
        }
    }
}
