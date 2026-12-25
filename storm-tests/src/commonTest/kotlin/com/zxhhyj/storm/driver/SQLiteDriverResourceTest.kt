@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.driver.sqlite

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.driver.BundledTestDriver
import com.zxhhyj.storm.sql.DataType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [SQLiteDriver.fetch] 的资源契约。
 * 该驱动取代了旧的、一直持有游标的 `ResultSetIterator`；这些测试固定住
 * 「每条退出路径都会释放语句」：读取列元数据时失败、步进时失败，以及收集器提前终止。
 *
 * Resource contract of [SQLiteDriver.fetch].
 *
 * The driver replaced the old cursor-holding `ResultSetIterator`; these tests
 * pin that the statement is released on every exit path: failure while reading
 * column metadata, failure while stepping, and early termination by the
 * collector.
 */
class SQLiteDriverResourceTest {

    @Test
    fun fetchClosesStatementWhenRowExtractionFails() {
        val statement = StubStatement(rows = 1, failOnColumnName = true)
        assertFailsWith<IllegalStateException> {
            runBlocking { SQLiteDriver(StubConnection(statement)).fetch("SELECT c;").first() }
        }
        assertTrue(statement.closed, "statement must be closed when column extraction throws")
    }

    @Test
    fun fetchClosesStatementWhenStepFails() {
        val statement = StubStatement(rows = 1, failOnStep = true)
        assertFailsWith<IllegalStateException> {
            runBlocking { SQLiteDriver(StubConnection(statement)).fetch("SELECT c;").first() }
        }
        assertTrue(statement.closed, "statement must be closed when step() throws")
    }

    @Test
    fun fetchClosesStatementWhenCollectorStopsEarly() {
        val statement = StubStatement(rows = 5)
        runBlocking {
            val first = SQLiteDriver(StubConnection(statement)).fetch("SELECT c;").first()
            assertTrue(first.value(0) == "v")
        }
        assertTrue(statement.closed, "statement must be closed when the collector stops early")
        assertEquals(1, statement.stepped, "fetch must not eagerly read the remaining rows")
    }

    @Test
    fun firstCollectorsShareOneSuspendingInitialization() = runBlocking {
        withTimeout(5_000) {
            val base = BundledTestDriver.openConnection(":memory:")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var setups = 0
            val driver = SQLiteDriver(object : SQLiteConnection by base {
                override suspend fun setForeignKeysEnabled(enabled: Boolean) {
                    setups++
                    entered.complete(Unit)
                    release.await()
                    base.setForeignKeysEnabled(enabled)
                }
            })
            try {
                val rows = driver.fetch("PRAGMA foreign_keys")
                assertEquals(0, setups)
                val first = async { rows.first().value(0) }
                entered.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) { rows.first().value(0) }
                assertFalse(second.isCompleted)
                release.complete(Unit)
                assertEquals(1L, first.await())
                assertEquals(1L, second.await())
                assertEquals(1, setups)
            } finally {
                release.complete(Unit)
                driver.closeAsync()
            }
        }
    }

    @Test
    fun closingBeforeFirstUseDoesNotInitializeOrAdmitWork() = runBlocking {
        val driver = SQLiteDriver(object : SQLiteConnection by StubConnection(StubStatement()) {
            override suspend fun setForeignKeysEnabled(enabled: Boolean): Unit = error("unexpected setup")
        })
        val pending = driver.fetch("SELECT c;")
        driver.close()
        try {
            val failure = assertFailsWith<IllegalStateException> { pending.first() }
            assertEquals("SQLite driver is closed", failure.message)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun ineffectiveInitializationFailsBeforeBeginAndReleasesResources() = runBlocking {
        val probe = StubStatement(rows = 1, longValue = 0)
        var closes = 0
        val driver = SQLiteDriver(object : SQLiteConnection by StubConnection(StubStatement()) {
            override suspend fun prepareAsync(sql: String): SQLiteStatement {
                assertEquals("PRAGMA foreign_keys;", sql)
                return probe
            }
            override suspend fun executeAsync(sql: String): Unit = error("unexpected execution: $sql")
            override suspend fun closeAsync() { closes++ }
        })
        val failure = assertFailsWith<IllegalStateException> { driver.transaction { error("unexpected transaction") } }
        assertEquals("SQLite connection did not enable foreign keys", failure.message)
        assertTrue(probe.closed)
        assertFailsWith<IllegalStateException> { driver.fetch("SELECT c;").first() }
        driver.closeAsync()
        driver.closeAsync()
        assertEquals(1, closes)
    }

    @Test
    fun failedOpenPreservesInitializationAndCloseFailures() = runBlocking {
        var closes = 0
        val transport = SQLiteDriver(object : SQLiteConnection by StubConnection(StubStatement()) {
            override suspend fun setForeignKeysEnabled(enabled: Boolean): Unit = error("setup failed")
            override suspend fun closeAsync() { closes++; error("close failed") }
        })
        val failure = assertFailsWith<IllegalStateException> { openReadWriteDatabase { driver = transport } }
        assertEquals("setup failed", failure.message)
        assertTrue(failure.suppressedExceptions.any { it.message == "close failed" })
        assertEquals(1, closes)
    }

    @Test
    fun cancelledSetupClosesTheConnectionWithoutACallerToAwaitIt() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val driver = SQLiteDriver(object : SQLiteConnection by StubConnection(StubStatement()) {
                override suspend fun setForeignKeysEnabled(enabled: Boolean) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                override suspend fun closeAsync() { closed.complete(Unit) }
            })
            val first = launch { driver.fetch("SELECT c;").first() }
            entered.await()
            first.cancelAndJoin()
            closed.await()
            assertFailsWith<IllegalStateException> { driver.execute("SELECT c;") }
            driver.closeAsync()
        }
    }

    private class StubConnection(private val statement: SQLiteStatement) : SQLiteConnection {
        private var foreignKeys = false
        override fun inTransaction(): Boolean = false
        override suspend fun setForeignKeysEnabled(enabled: Boolean) { foreignKeys = enabled }
        override suspend fun executeAsync(sql: String) = Unit
        override suspend fun prepareAsync(sql: String): SQLiteStatement = when (sql) {
            "PRAGMA foreign_keys;" -> StubStatement(rows = 1, longValue = if (foreignKeys) 1L else 0L)
            else -> statement
        }
        override fun close() = Unit
    }

    private class StubStatement(
        private val rows: Int = 0,
        private val longValue: Long = 0L,
        private val failOnStep: Boolean = false,
        private val failOnColumnName: Boolean = false,
    ) : SQLiteStatement {

        var closed: Boolean = false
            private set

        var stepped: Int = 0
            private set

        override suspend fun stepAsync(): Boolean {
            if (failOnStep) throw IllegalStateException("step failure (test stub)")
            if (stepped >= rows) return false
            stepped++
            return true
        }

        override fun bindNull(index: Int) = Unit
        override fun bindLong(index: Int, value: Long) = Unit
        override fun bindDouble(index: Int, value: Double) = Unit
        override fun bindText(index: Int, value: String) = Unit
        override fun bindBlob(index: Int, value: ByteArray) = Unit
        override fun clearBindings() = Unit

        override fun getColumnCount(): Int = 1

        override fun getColumnName(index: Int): String {
            if (failOnColumnName) throw IllegalStateException("column read failure (test stub)")
            return "c"
        }

        override fun getColumnType(index: Int): DataType = DataType.TEXT
        override fun getLong(index: Int): Long = longValue
        override fun getDouble(index: Int): Double = 0.0
        override fun getText(index: Int): String = "v"
        override fun getBlob(index: Int): ByteArray = ByteArray(0)
        override fun getInt(index: Int): Int = 0
        override fun isNull(index: Int): Boolean = false

        override fun close() {
            closed = true
        }
    }
}
