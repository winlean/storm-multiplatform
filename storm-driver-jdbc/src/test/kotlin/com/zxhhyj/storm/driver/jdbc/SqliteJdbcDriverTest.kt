@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.driver.jdbc

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqliteDialect
import java.io.File
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.sqlite.SQLiteDataSource
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 通过 JDBC 访问 SQLite，包括原生自增主键与返回行的插入。
 *
 * SQLite over JDBC, including native generated keys and row-returning inserts.
 */
@OptIn(ExperimentalStormApi::class)
class SqliteJdbcDriverTest {

    private object Item : Table("t_jdbc_item") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    @Test
    fun constraintViolationsAreClassifiedForSqliteOverJdbc() = runBlocking {
        // SQLite 没有 SQLState，而 JDBC 只携带主结果码（SQLITE_CONSTRAINT = 19），
        // 因此该传输层上报的是共同的基础类型。
        // SQLite has no SQLState, and JDBC only carries the primary result code
        // (SQLITE_CONSTRAINT = 19), so the transport reports the shared base type.
        val file = java.io.File.createTempFile("storm-jdbc-", ".db").apply { deleteOnExit() }
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }
        val db = ReadWriteDatabase {
            driver = JdbcDriver(dataSource = dataSource, dialect = SqliteDialect)
            version = 1
            onDatabaseCreate { createTable(Item, ifNotExists = true) }
            onCreate { }
            onClose { }
        }

        try {
            db.insert(Item) { this[Item.name] = "dup" }
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS ux_jdbc_item_name ON t_jdbc_item (name);")
            kotlin.test.assertFailsWith<com.zxhhyj.storm.error.ConstraintViolation> {
                db.insert(Item) { this[Item.name] = "dup" }
            }
            Unit
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun insertReturnsTheGeneratedId() = runBlocking {
        // 在 sqlite-jdbc 下每个连接的 `:memory:` 都是一个全新的库，而这个驱动每次调用都会借一次连接——
        // 用文件才是贴近真实的配置。
        // `:memory:` is a fresh database per connection with sqlite-jdbc, and this
        // driver borrows a connection per call — a file is the realistic setup.
        val file = java.io.File.createTempFile("storm-jdbc-", ".db").apply { deleteOnExit() }
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }
        val db = ReadWriteDatabase {
            driver = JdbcDriver(dataSource = dataSource, dialect = SqliteDialect)
            version = 1
            onDatabaseCreate { createTable(Item, ifNotExists = true) }
            onCreate { }
            onClose { }
        }

        try {
            val first = db.insert(Item) { this[Item.name] = "a" }
            val second = db.insert(Item) { this[Item.name] = "b" }

            assertEquals(1L, first)
            assertEquals(2L, second)
            assertTrue(db.form(Item).selectAll().toList().map { it[Item.name] } == listOf("a", "b"))
        } finally {
            db.close()
            file.delete()
        }
    }

    private object DecimalItem : Table("t_jdbc_decimal") {
        val id = long("id").primaryKey().autoincrement()
        val amount = decimal("amount").notNull()
    }

    @Test
    fun decimalTextRoundTripsWithoutScientificNotationOrScaleLoss() = runBlocking {
        val file = File.createTempFile("storm-jdbc-decimal-", ".db")
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }
        val db = ReadWriteDatabase {
            driver = JdbcDriver(dataSource, SqliteDialect)
            version = 1
            onDatabaseCreate { createTable(DecimalItem, ifNotExists = true) }
        }
        try {
            val amounts = listOf(
                Decimal.of(Long.MIN_VALUE, 0),
                Decimal.of(Long.MIN_VALUE, Decimal.MAX_SCALE),
                Decimal.of(1L, Decimal.MAX_SCALE),
                Decimal.of(-1L, Decimal.MAX_SCALE),
                Decimal.of(10L, Decimal.MAX_SCALE),
                Decimal.parse("1.2300"),
            )
            amounts.forEach { amount -> db.insert(DecimalItem) { this[DecimalItem.amount] = amount } }

            val raw = db.fetch("SELECT amount, typeof(amount) FROM t_jdbc_decimal ORDER BY id").toList()
            assertEquals(amounts.map { it.toString() }, raw.map { it.value(0) })
            assertTrue(raw.all { it.value(1) == "text" })
            val stored = db.form(DecimalItem).selectAll().orderBy(DecimalItem.id).toList().map { it[DecimalItem.amount] }
            assertEquals(amounts.map { it.unscaled to it.scale }, stored.map { it.unscaled to it.scale })
        } finally {
            try {
                db.shutdown()
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun foreignKeysAndIndependentWritesWorkOnEveryManualCommitLease() = runBlocking {
        val file = File.createTempFile("storm-jdbc-fk-", ".db")
        val delegate = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }
        val dataSource = object : DataSource by delegate {
            override fun getConnection(): Connection = delegate.connection.apply {
                createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                autoCommit = false
            }
        }
        val dialect = object : Dialect by SqliteDialect { override val name = "custom-sqlite" }
        val driver = JdbcDriver(dataSource, dialect)
        try {
            driver.execute("CREATE TABLE parent(id INTEGER PRIMARY KEY)")
            driver.execute("CREATE TABLE child(id INTEGER PRIMARY KEY AUTOINCREMENT, parent_id INTEGER NOT NULL REFERENCES parent(id))")
            driver.execute("INSERT INTO parent VALUES (1)")
            assertFailsWith<com.zxhhyj.storm.error.ConstraintViolation> {
                driver.execute("INSERT INTO child(parent_id) VALUES (999)")
            }
            assertEquals(InsertResult(1L, 1L), driver.executeInsert("INSERT INTO child(parent_id) VALUES (1)"))
            driver.transaction {
                assertFailsWith<com.zxhhyj.storm.error.ConstraintViolation> {
                    driver.execute("INSERT INTO child(parent_id) VALUES (999)")
                }
                driver.execute("INSERT INTO child(parent_id) VALUES (1)")
            }
            assertEquals(1L, driver.fetch("PRAGMA foreign_keys").toList().single().value(0))
            assertEquals(2L, driver.fetch("SELECT COUNT(*) FROM child").toList().single().value(0))
        } finally {
            try {
                driver.closeAsync()
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun ignoredNativeInsertCannotReuseTheLastGeneratedKeyOnTheSameSession() = runBlocking {
        withDriver { driver ->
            driver.transaction {
                assertEquals(InsertResult(1L, 0L), driver.executeInsert("INSERT INTO items VALUES (0,1)"))
                assertEquals(InsertResult(2L, null), driver.executeInsert("INSERT INTO items VALUES (2,2),(3,3)"))
                assertEquals(InsertResult(0L, null), driver.executeInsert("INSERT OR IGNORE INTO items VALUES (3,99)"))
                assertEquals(listOf(1L, 2L, 3L), driver.values())
            }
        }
    }

    @Test
    fun nestedTransactionsAreIsolatedByDriverInstance() = runBlocking {
        withDriver { a ->
            withDriver { b ->
                assertFailsWith<IllegalStateException> {
                    a.transaction {
                        a.execute("INSERT INTO items(value) VALUES (1)")
                        assertEquals(InsertResult(1L, 1L), b.executeInsert("INSERT INTO items(value) VALUES (10)"))
                        b.transaction {
                            b.execute("INSERT INTO items(value) VALUES (20)")
                            a.savepoint("nested_a") {
                                withContext(Dispatchers.Default) {
                                    a.execute("INSERT INTO items(value) VALUES (2)")
                                    assertEquals(listOf(1L, 2L), a.values())
                                    assertEquals(listOf(10L, 20L), b.values())
                                }
                            }
                        }
                        error("rollback only A")
                    }
                }
                assertEquals(emptyList(), a.values())
                assertEquals(listOf(10L, 20L), b.values())
            }
        }
    }

    @Test
    fun siblingCannotWriteIntoAnotherCoroutinesSavepoint() = runBlocking {
        withDriver { driver ->
            driver.transaction {
                withTimeout(5_000) {
                    coroutineScope {
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        val nested = async {
                            assertFailsWith<IllegalArgumentException> {
                                driver.savepoint("nested") {
                                    driver.execute("INSERT INTO items(value) VALUES (1)")
                                    entered.complete(Unit)
                                    release.await()
                                    throw IllegalArgumentException("rollback savepoint")
                                }
                            }
                        }
                        entered.await()
                        try {
                            assertFailsWith<IllegalStateException> {
                                driver.execute("INSERT INTO items(value) VALUES (2)")
                            }
                        } finally {
                            release.complete(Unit)
                        }
                        nested.await()
                    }
                }
                driver.execute("INSERT INTO items(value) VALUES (3)")
            }
            assertEquals(listOf(3L), driver.values())
        }
    }

    @Test
    fun rejectsReentrantStreamingAndDetachedOperations() = runBlocking {
        withDriver { driver ->
            driver.transaction {
                driver.execute("INSERT INTO items(value) VALUES (1)")
                driver.fetch("SELECT value FROM items").collect {
                    assertFailsWith<IllegalStateException> {
                        driver.execute("INSERT INTO items(value) VALUES (2)")
                    }
                }
                assertFailsWith<IllegalStateException> {
                    withContext(NonCancellable) {
                        driver.execute("INSERT INTO items(value) VALUES (3)")
                    }
                }
                driver.execute("INSERT INTO items(value) VALUES (4)")
            }
            assertEquals(listOf(1L, 4L), driver.values())
        }
    }

    @Test
    fun cancelledTransactionAndExpiredContextCannotHoldTheConnection() = runBlocking {
        withDriver { driver ->
            val entered = CompletableDeferred<CoroutineContext>()
            val task = launch {
                driver.transaction {
                    driver.execute("INSERT INTO items(value) VALUES (1)")
                    entered.complete(currentCoroutineContext().minusKey(Job))
                    awaitCancellation()
                }
            }
            val oldContext = entered.await()
            task.cancelAndJoin()
            assertEquals(emptyList(), driver.values())
            assertFailsWith<IllegalStateException> {
                withContext(oldContext) {
                    driver.execute("INSERT INTO items(value) VALUES (2)")
                }
            }
            driver.transaction { driver.execute("INSERT INTO items(value) VALUES (3)") }
            assertEquals(listOf(3L), driver.values())
        }
    }

    @Test
    fun failedRollbackDoesNotRestoreAutoCommitOrReplaceTheOriginalFailure() = runBlocking {
        val delegate = SQLiteDataSource().apply { url = "jdbc:sqlite::memory:" }
        var restored = false
        var returned = false
        val rollbackFailure = IllegalStateException("rollback failed")
        val dataSource = object : DataSource by delegate {
            override fun getConnection(): Connection {
                val connection = delegate.connection
                return object : Connection by connection {
                    override fun rollback() { throw rollbackFailure }
                    override fun setAutoCommit(autoCommit: Boolean) {
                        if (autoCommit) restored = true
                        connection.autoCommit = autoCommit
                    }
                    override fun close() {
                        connection.close()
                        returned = true
                    }
                }
            }
        }
        val driver = JdbcDriver(dataSource, SqliteDialect)
        val original = IllegalArgumentException("transaction body failed")
        val actual = assertFailsWith<IllegalArgumentException> {
            driver.transaction { throw original }
        }
        assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === original })
        assertTrue(generateSequence<Throwable>(actual) { it.cause }
            .flatMap { it.suppressedExceptions }.any { it === rollbackFailure })
        assertFalse(restored)
        assertTrue(returned)
    }

    @Test
    fun closeDrainsAnAdmittedTransactionAndSurvivesCancelledWaiters() = runBlocking {
        withClosingDriver { driver, source ->
            withTimeout(5_000) {
                coroutineScope {
                    val entered = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    val running = async {
                        driver.transaction {
                            driver.execute("INSERT INTO items(value) VALUES (1)")
                            assertFailsWith<IllegalStateException> { driver.closeAsync() }
                            driver.close()
                            entered.complete(Unit)
                            resume.await()
                            driver.execute("INSERT INTO items(value) VALUES (2)")
                            assertEquals(listOf(1L, 2L), driver.values())
                            42
                        }
                    }
                    entered.await()
                    driver.close()
                    assertEquals(0, source.closeCalls.get())
                    assertFailsWith<IllegalStateException> { driver.execute("INSERT INTO items(value) VALUES (3)") }
                    assertFailsWith<IllegalStateException> { driver.values() }
                    assertFailsWith<IllegalStateException> { driver.transaction {} }
                    val waiter = async(start = CoroutineStart.UNDISPATCHED) { driver.closeAsync() }
                    assertFalse(waiter.isCompleted)
                    waiter.cancelAndJoin()
                    resume.complete(Unit)
                    assertEquals(42, running.await())
                }
            }
            driver.closeAsync()
            driver.close()
            assertEquals(1, source.closeCalls.get())
        }
    }

    @Test
    fun collectingQueryRejectsAwaitedCloseButCanRequestShutdown() = runBlocking {
        withClosingDriver { driver, source ->
            driver.execute("INSERT INTO items(value) VALUES (1)")
            driver.fetch("SELECT value FROM items").collect {
                assertFailsWith<IllegalStateException> { driver.closeAsync() }
                driver.close()
                assertEquals(0, source.closeCalls.get())
            }
            driver.closeAsync()
            assertEquals(1, source.closeCalls.get())
        }
    }

    @Test
    fun poolClosesOnlyAfterAllAdmittedQueriesFinish() = runBlocking {
        withClosingDriver { driver, source ->
            driver.execute("INSERT INTO items(value) VALUES (1)")
            withTimeout(5_000) {
                coroutineScope {
                    val enteredFirst = CompletableDeferred<Unit>()
                    val enteredSecond = CompletableDeferred<Unit>()
                    val releaseFirst = CompletableDeferred<Unit>()
                    val releaseSecond = CompletableDeferred<Unit>()
                    val first = launch {
                        driver.fetch("SELECT value FROM items").collect {
                            enteredFirst.complete(Unit)
                            releaseFirst.await()
                        }
                    }
                    val second = launch {
                        driver.fetch("SELECT value FROM items").collect {
                            enteredSecond.complete(Unit)
                            releaseSecond.await()
                        }
                    }
                    enteredFirst.await()
                    enteredSecond.await()
                    val waiter = async(start = CoroutineStart.UNDISPATCHED) { driver.closeAsync() }
                    assertFalse(waiter.isCompleted)
                    releaseFirst.complete(Unit)
                    first.join()
                    assertEquals(0, source.closeCalls.get())
                    assertFalse(waiter.isCompleted)
                    releaseSecond.complete(Unit)
                    second.join()
                    waiter.await()
                    assertEquals(1, source.closeCalls.get())
                }
            }
        }
    }

    @Test
    fun deferredPoolCloseFailureIsPreservedAlongsideTransactionFailure() = runBlocking {
        val closeFailure = IllegalStateException("pool close failed")
        withClosingDriver(closeFailure = closeFailure) { driver, source ->
            val bodyFailure = IllegalArgumentException("body failed")
            val actual = assertFailsWith<IllegalArgumentException> {
                driver.transaction {
                    driver.close()
                    throw bodyFailure
                }
            }
            assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === bodyFailure })
            assertTrue(generateSequence<Throwable>(actual) { it.cause }
                .flatMap { it.suppressedExceptions }
                .any { suppressed -> generateSequence(suppressed) { it.cause }.any { it === closeFailure } })
            val failure = assertFailsWith<IllegalStateException> { driver.closeAsync() }
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === closeFailure })
            assertEquals(1, source.closeCalls.get())
        }
    }

    private class ClosingDataSource(
        delegate: SQLiteDataSource,
        private val closeFailure: Throwable?,
    ) : DataSource by delegate, AutoCloseable {
        val closeCalls = AtomicInteger()

        override fun close() {
            closeCalls.incrementAndGet()
            closeFailure?.let { throw it }
        }
    }

    private suspend fun withClosingDriver(
        closeFailure: Throwable? = null,
        block: suspend (JdbcDriver, ClosingDataSource) -> Unit,
    ) {
        val file = File.createTempFile("storm-jdbc-", ".db")
        val dataSource = ClosingDataSource(SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }, closeFailure)
        val driver = JdbcDriver(dataSource, SqliteDialect)
        try {
            driver.execute("CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, value INTEGER NOT NULL)")
            block(driver, dataSource)
        } finally {
            try {
                driver.close()
            } finally {
                file.delete()
            }
        }
    }

    private suspend fun withDriver(block: suspend (JdbcDriver) -> Unit) {
        val file = File.createTempFile("storm-jdbc-", ".db")
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.absolutePath}" }
        val driver = JdbcDriver(dataSource, SqliteDialect)
        try {
            driver.execute("CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, value INTEGER NOT NULL)")
            block(driver)
        } finally {
            driver.close()
            file.delete()
        }
    }

    private suspend fun JdbcDriver.values(): List<Long> =
        fetch("SELECT value FROM items ORDER BY id").toList().map { it.value(0) as Long }
}
