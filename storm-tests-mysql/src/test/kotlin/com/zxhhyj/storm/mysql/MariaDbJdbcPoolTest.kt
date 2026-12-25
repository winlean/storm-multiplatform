package com.zxhhyj.storm.mysql

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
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
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalStormApi::class)
class MariaDbJdbcPoolTest {
    private class EntryTable(name: String) : Table(name) {
        val id = long("id").primaryKey().autoincrement()
    }

    private val entry = EntryTable("storm_pool_${UUID.randomUUID().toString().replace("-", "")}")

    private fun newPool(poolSize: Int) = HikariDataSource(HikariConfig().apply {
        dataSource = MySqlEnv.pooledJdbcDataSource()
        maximumPoolSize = poolSize
        minimumIdle = 0
        connectionTimeout = 2_000
        transactionIsolation = "TRANSACTION_READ_COMMITTED"
    })

    private suspend fun withPool(
        poolSize: Int = 2,
        queryTimeoutSeconds: Int = 0,
        block: suspend (HikariDataSource, ReadWriteDatabase) -> Unit,
    ) {
        MySqlEnv.assumeAvailable()
        newPool(poolSize).use { pool ->
            val db = openReadWriteDatabase {
                driver = JdbcDriver(
                    dataSource = pool,
                    dialect = MySqlDialect,
                    queryTimeoutSeconds = queryTimeoutSeconds,
                )
                version = 1
                schemaManagement = SchemaManagement.EXTERNAL
            }
            try {
                db.execSQL("CREATE TABLE ${entry.tableName} (id BIGINT PRIMARY KEY AUTO_INCREMENT) ENGINE=InnoDB")
                block(pool, db)
            } finally {
                withContext(NonCancellable) {
                    try {
                        db.execSQL("DROP TABLE IF EXISTS ${entry.tableName}")
                    } finally {
                        db.shutdown()
                    }
                }
            }
        }
    }

    private suspend fun ReadWriteDatabase.scalar(sql: String): Any? = fetch(sql).single().value(0)

    private suspend fun ReadWriteDatabase.connectionId(): Long = (scalar("SELECT CAST(CONNECTION_ID() AS SIGNED)") as Number).toLong()

    private suspend fun ReadWriteDatabase.rowCount(): Long = (scalar("SELECT CAST(COUNT(*) AS SIGNED) FROM ${entry.tableName}") as Number).toLong()

    private suspend fun ReadWriteDatabase.insertEntry(id: Long) = execSQL("INSERT INTO ${entry.tableName} VALUES (?)", listOf(id))

    @Test
    fun poolCapacityExhaustionAndCancellationRecover() = runBlocking {
        withPool { pool, db ->
            withTimeout(20_000) {
                val firstReady = CompletableDeferred<Long>()
                val secondReady = CompletableDeferred<Long>()
                val releaseSecond = CompletableDeferred<Unit>()
                val first = launch {
                    db.transaction {
                        db.insertEntry(1L)
                        firstReady.complete(db.connectionId())
                        awaitCancellation()
                    }
                }
                val second = async {
                    db.transaction {
                        db.insertEntry(2L)
                        val connection = db.connectionId()
                        secondReady.complete(connection)
                        releaseSecond.await()
                        assertEquals(connection, db.connectionId())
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
                assertEquals(2L, (db.scalar("SELECT id FROM ${entry.tableName}") as Number).toLong())
                db.transaction { db.insertEntry(3L) }
                assertEquals(2L, db.rowCount())
            }
        }
    }

    @Test
    fun explicitIsolationControlsSnapshotVisibility() = runBlocking {
        withPool { _, db ->
            withTimeout(15_000) {
                for ((isolation, expectedLevel, expectedIncrease) in listOf(
                    Triple(TransactionIsolation.REPEATABLE_READ, "REPEATABLE-READ", 0L),
                    Triple(TransactionIsolation.READ_COMMITTED, "READ-COMMITTED", 1L),
                )) {
                    val snapshot = CompletableDeferred<Pair<Long, Long>>()
                    val writerCommitted = CompletableDeferred<Unit>()
                    val reader = async {
                        db.transaction(TransactionOptions(isolation = isolation, readOnly = true)) {
                            assertEquals(expectedLevel, db.scalar("SELECT @@session.tx_isolation"))
                            val initial = db.rowCount()
                            snapshot.complete(db.connectionId() to initial)
                            writerCommitted.await()
                            assertEquals(initial + expectedIncrease, db.rowCount())
                        }
                    }
                    val (readerId, count) = snapshot.await()
                    db.transaction {
                        assertNotEquals(readerId, db.connectionId())
                        db.insertEntry(count + 1L)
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
            val originalId = db.connectionId()
            val readOnly = TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE, readOnly = true)
            db.transaction(readOnly) {
                assertEquals(originalId, db.connectionId())
                assertEquals("SERIALIZABLE", db.scalar("SELECT @@session.tx_isolation"))
                assertEquals(0L, db.rowCount())
            }
            assertPoolBaseline(pool, originalId)

            val rejected = assertFailsWith<SQLException> {
                db.transaction(readOnly) {
                    assertEquals(originalId, db.connectionId())
                    db.insertEntry(1L)
                }
            }
            assertEquals(1792, rejected.errorCode)
            assertPoolBaseline(pool, originalId)

            assertFailsWith<IllegalStateException> {
                db.transaction(TransactionOptions(isolation = TransactionIsolation.REPEATABLE_READ)) {
                    db.insertEntry(1L)
                    error("rollback")
                }
            }
            assertPoolBaseline(pool, originalId)
            db.transaction {
                assertEquals(originalId, db.connectionId())
                assertEquals("READ-COMMITTED", db.scalar("SELECT @@session.tx_isolation"))
                assertEquals(0L, db.rowCount())
                db.insertEntry(2L)
            }
            assertEquals(2L, (db.scalar("SELECT id FROM ${entry.tableName}") as Number).toLong())
        }
    }

    private suspend fun assertPoolBaseline(pool: HikariDataSource, expectedId: Long) = withContext(Dispatchers.IO) {
        pool.connection.use { connection ->
            assertTrue(connection.autoCommit)
            assertFalse(connection.isReadOnly)
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.transactionIsolation)
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT CAST(CONNECTION_ID() AS SIGNED)").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(expectedId, rows.getLong(1))
                }
            }
        }
    }

    @Test
    fun transactionBodyTimeoutRollsBackAndReleasesConnection() = runBlocking {
        withPool(poolSize = 1) { pool, db ->
            val originalId = db.connectionId()
            val written = AtomicBoolean(false)
            assertFailsWith<TimeoutCancellationException> {
                db.transaction(TransactionOptions(isolation = TransactionIsolation.REPEATABLE_READ), timeout = 2.seconds) {
                    db.insertEntry(1L)
                    written.set(true)
                    awaitCancellation()
                }
            }
            assertTrue(written.get())
            assertPoolBaseline(pool, originalId)
            assertEquals(0L, db.rowCount())
            db.transaction { db.insertEntry(2L) }
            assertEquals(1L, db.rowCount())
        }
    }

    @Test
    fun jdbcQueryTimeoutBoundsFetchExecuteAndGeneratedKeys() = runBlocking {
        withPool(poolSize = 1, queryTimeoutSeconds = 1) { _, db ->
            assertQueryTimedOut {
                db.transaction {
                    db.insertEntry(1L)
                    db.fetch("SELECT 1 FROM DUAL WHERE SLEEP(6) = 0").single()
                }
            }
            assertEquals(0L, db.rowCount())

            assertQueryTimedOut { db.execSQL("SELECT 1 FROM DUAL WHERE SLEEP(6) = 0") }
            assertQueryTimedOut {
                db.insertReturningId(
                    "INSERT INTO ${entry.tableName} (id) SELECT NULL FROM DUAL WHERE SLEEP(6) = 0",
                    emptyList(),
                    entry,
                )
            }
            assertEquals(0L, db.rowCount())
            db.transaction { db.insertEntry(2L) }
            assertEquals(1L, db.rowCount())
        }
    }

    @Test
    fun migrationsHoldSessionLockAcrossDdlUntilCommitAndReleaseOnRollback() = runBlocking {
        withPool(poolSize = 1) { _, db ->
            newPool(1).use { firstPool ->
                newPool(1).use { secondPool ->
                    val firstDriver = JdbcDriver(firstPool, MySqlDialect)
                    val secondDriver = JdbcDriver(secondPool, MySqlDialect)
                    try {
                        withTimeout(20_000) {
                            val lockOwnerSql = "SELECT CAST(IS_USED_LOCK(CONCAT('storm:migration:', MD5(DATABASE()))) AS SIGNED)"
                            val firstId = (firstDriver.fetch("SELECT CAST(CONNECTION_ID() AS SIGNED)").single().value(0) as Number).toLong()
                            val secondId = (secondDriver.fetch("SELECT CAST(CONNECTION_ID() AS SIGNED)").single().value(0) as Number).toLong()
                            assertNotEquals(firstId, secondId)
                            val firstWritten = CompletableDeferred<Unit>()
                            val allowCommit = CompletableDeferred<Unit>()
                            val first = async {
                                firstDriver.migrationTransaction {
                                    firstDriver.execute("ALTER TABLE ${entry.tableName} ADD COLUMN marker INTEGER DEFAULT 0")
                                    firstDriver.execute("INSERT INTO ${entry.tableName} (id, marker) VALUES (1, 1)")
                                    firstWritten.complete(Unit)
                                    allowCommit.await()
                                }
                            }
                            firstWritten.await()
                            assertEquals(firstId, (db.scalar(lockOwnerSql) as Number).toLong())
                            assertEquals(0L, db.rowCount())
                            val second = async {
                                secondDriver.migrationTransaction {
                                    val seen = secondDriver.fetch("SELECT marker FROM ${entry.tableName} WHERE id = 1")
                                        .single().value(0) as Number
                                    assertEquals(1L, seen.toLong())
                                    secondDriver.execute("INSERT INTO ${entry.tableName} (id, marker) VALUES (2, 2)")
                                }
                            }
                            withTimeout(5_000) {
                                while (true) {
                                    val waiting = db.fetch(
                                        "SELECT CAST(COUNT(*) AS SIGNED) FROM information_schema.PROCESSLIST WHERE ID = ? AND INFO LIKE '%GET_LOCK(%'",
                                        listOf(secondId),
                                    ).single().value(0) as Number
                                    if (waiting.toLong() == 1L) break
                                    delay(25)
                                }
                            }
                            assertFalse(second.isCompleted)
                            assertEquals(firstId, (db.scalar(lockOwnerSql) as Number).toLong())
                            allowCommit.complete(Unit)
                            first.await()
                            second.await()
                            assertEquals(2L, db.rowCount())
                            assertEquals(null, db.scalar(lockOwnerSql))

                            assertFailsWith<IllegalStateException> {
                                firstDriver.migrationTransaction {
                                    firstDriver.execute("INSERT INTO ${entry.tableName} (id, marker) VALUES (3, 3)")
                                    error("rollback")
                                }
                            }
                            assertEquals(2L, db.rowCount())
                            assertEquals(null, db.scalar(lockOwnerSql))
                            secondDriver.migrationTransaction {
                                secondDriver.execute("INSERT INTO ${entry.tableName} (id, marker) VALUES (4, 4)")
                            }
                            assertEquals(3L, db.rowCount())
                            assertEquals(null, db.scalar(lockOwnerSql))
                        }
                    } finally {
                        withContext(NonCancellable) {
                            try {
                                firstDriver.closeAsync()
                            } finally {
                                secondDriver.closeAsync()
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun assertQueryTimedOut(block: suspend () -> Unit) {
        val since = TimeSource.Monotonic.markNow()
        val failure = assertFailsWith<SQLException> { block() }
        assertTrue(failure is SQLTimeoutException || failure.errorCode == 1969, "Expected query timeout, got $failure")
        assertTrue(since.elapsedNow() < 5.seconds)
    }
}
