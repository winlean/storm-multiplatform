package com.zxhhyj.storm.driver

import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SQLiteDriverConcurrencyTest {

    @Test
    fun separateTransactionAndReadWaitForSuspendedTransaction() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val first = async {
                    driver.transaction {
                        driver.execute("INSERT INTO items(value) VALUES (1)")
                        entered.complete(Unit)
                        release.await()
                    }
                }
                entered.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    driver.transaction {
                        driver.execute("INSERT INTO items(value) VALUES (2)")
                    }
                }
                val read = async(start = CoroutineStart.UNDISPATCHED) { values(driver) }
                withContext(driver.ioContext) {
                    assertFalse(second.isCompleted)
                    assertFalse(read.isCompleted)
                }
                release.complete(Unit)
                first.await()
                second.await()
                read.await()
                assertEquals(listOf(1L, 2L), values(driver))
            }
        }
    }

    @Test
    fun cancellationRollsBackBeforeIndependentWriteAcquiresConnection() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                val entered = CompletableDeferred<Unit>()
                val first = async {
                    driver.transaction {
                        driver.execute("INSERT INTO items(value) VALUES (1)")
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
                entered.await()
                val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                    driver.execute("INSERT INTO items(value) VALUES (2)")
                }
                withContext(driver.ioContext) { assertFalse(waiting.isCompleted) }
                first.cancelAndJoin()
                assertEquals(1L, waiting.await())
                assertEquals(listOf(2L), values(driver))
            }
        }
    }

    @Test
    fun savepointRollbackReleasesNameAndRejectsOuterSiblingOperations() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                driver.transaction {
                    val entered = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    coroutineScope {
                        val nested = async {
                            assertFailsWith<IllegalArgumentException> {
                                driver.savepoint("nested name") {
                                    driver.execute("INSERT INTO items(value) VALUES (1)")
                                    entered.complete(Unit)
                                    finish.await()
                                    throw IllegalArgumentException("rollback")
                                }
                            }
                        }
                        entered.await()
                        assertFailsWith<IllegalStateException> {
                            driver.execute("INSERT INTO items(value) VALUES (99)")
                        }
                        finish.complete(Unit)
                        nested.await()
                    }
                    assertFailsWith<Throwable> {
                        driver.execute("RELEASE SAVEPOINT \"nested name\"")
                    }
                    driver.savepoint("nested name") {
                        withContext(Dispatchers.Default) {
                            driver.execute("INSERT INTO items(value) VALUES (2)")
                        }
                    }
                    assertEquals(listOf(2L), values(driver))
                }
                assertEquals(listOf(2L), values(driver))
            }
        }
    }

    @Test
    fun generatedIdsBelongToTheirOwnConcurrentInsert() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                val ids = (1L..40L).map { value ->
                    async(Dispatchers.Default) {
                        val result = driver.executeInsert("INSERT INTO items(value) VALUES (?)", listOf(value))
                        assertEquals(1L, result.rowsAffected)
                        value to result.generatedId
                    }
                }.awaitAll().toMap()
                val actual = driver.fetch("SELECT id, value FROM items").toList().associate { row ->
                    row.value(1) as Long to row.value(0) as Long?
                }
                assertEquals(ids, actual)
            }
        }
    }

    @Test
    fun nonDmlAndIgnoredInsertsDoNotReportPreviousChangesOrId() = runBlocking {
        withDriver { driver ->
            assertEquals(InsertResult(1L, 1L), driver.executeInsert("INSERT INTO items(id, value) VALUES (1, 1)"))
            assertEquals(0L, driver.execute("CREATE TABLE other(value INTEGER)"))
            assertEquals(0L, driver.execute("PRAGMA user_version = 3"))
            assertEquals(0L, driver.execute("SELECT * FROM items"))
            assertEquals(0L, driver.execute("WITH data AS (SELECT * FROM items) SELECT * FROM data"))
            assertEquals(InsertResult(0L, null), driver.executeInsert("INSERT OR IGNORE INTO items(id, value) VALUES (1, 2)"))
            assertEquals(1L, driver.execute("WITH data AS (SELECT 2 AS value) INSERT INTO items(value) SELECT value FROM data"))
            assertEquals(listOf(1L, 2L), values(driver))
        }
    }

    @Test
    fun insertKeySourcesKeepZeroKeysAndDoNotReplayTheWrite() = runBlocking {
        withDriver { driver ->
            driver.transaction {
                assertEquals(InsertResult(1L, 0L), driver.executeInsert("INSERT INTO items(id,value) VALUES (0,1)"))
                assertEquals(InsertResult(2L, null), driver.executeInsert("INSERT INTO items(value) VALUES (2),(3)"))
                assertEquals(InsertResult(0L, null), driver.executeInsert("INSERT OR IGNORE INTO items(id,value) VALUES (2,99)"))
                val returning = "INSERT OR IGNORE INTO items(id,value) VALUES (?,?) RETURNING id"
                assertEquals(InsertResult(1L, 3L), driver.executeInsert(returning, listOf(3L, 4L), InsertKeySource.Returning))
                assertEquals(InsertResult(0L, null), driver.executeInsert(returning, listOf(3L, 99L), InsertKeySource.Returning))
                val two = driver.executeInsert("INSERT INTO items(value) VALUES (5),(6) RETURNING id", keySource = InsertKeySource.Returning)
                assertEquals(InsertResult(2L, null), two)
                val noKey = driver.executeInsert("INSERT INTO items(value) VALUES (7) RETURNING NULL", keySource = InsertKeySource.Returning)
                assertEquals(InsertResult(1L, null), noKey)
                assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L), values(driver))
            }
        }
    }

    @Test
    fun separateDriversKeepTheirTransactionFramesAcrossNestedContexts() = runBlocking {
        withTimeout(10_000) {
            withDriver { left ->
                withDriver { right ->
                    assertFailsWith<IllegalArgumentException> {
                        left.transaction {
                            left.execute("INSERT INTO items(value) VALUES (1)")
                            right.transaction {
                                right.execute("INSERT INTO items(value) VALUES (2)")
                                left.savepoint("left") {
                                    left.execute("INSERT INTO items(value) VALUES (3)")
                                }
                                assertEquals(listOf(1L, 3L), values(left))
                            }
                            throw IllegalArgumentException("rollback left only")
                        }
                    }
                    assertEquals(emptyList(), values(left))
                    assertEquals(listOf(2L), values(right))
                }
            }
        }
    }

    @Test
    fun cursorHoldsConnectionUntilCancelledAndRejectsCollectorReentry() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                driver.execute("INSERT INTO items(value) VALUES (1), (2)")
                val entered = CompletableDeferred<Unit>()
                val reader = async {
                    driver.fetch("SELECT value FROM items").collect {
                        assertFailsWith<IllegalStateException> {
                            driver.execute("INSERT INTO items(value) VALUES (99)")
                        }
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
                entered.await()
                val writer = async(start = CoroutineStart.UNDISPATCHED) {
                    driver.execute("INSERT INTO items(value) VALUES (3)")
                }
                withContext(driver.ioContext) { assertFalse(writer.isCompleted) }
                reader.cancelAndJoin()
                assertEquals(1L, writer.await())
                assertEquals(listOf(1L, 2L, 3L), values(driver))
            }
        }
    }

    @Test
    fun detachedJobCannotUseAnInheritedTransactionFrame() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                driver.transaction {
                    val detached = Job()
                    try {
                        withContext(detached) {
                            assertFailsWith<IllegalStateException> {
                                driver.execute("INSERT INTO items(value) VALUES (99)")
                            }
                        }
                    } finally {
                        detached.cancel()
                    }
                    driver.execute("INSERT INTO items(value) VALUES (1)")
                }
                assertEquals(listOf(1L), values(driver))
            }
        }
    }

    @Test
    fun closeRequestWaitsForLeaseAndRejectsNewOperations() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                val entered = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val transaction = async {
                    driver.transaction {
                        assertFailsWith<IllegalStateException> { driver.closeAsync() }
                        entered.complete(Unit)
                        finish.await()
                        driver.execute("INSERT INTO items(value) VALUES (1)")
                    }
                }
                entered.await()
                driver.close()
                val closed = async(start = CoroutineStart.UNDISPATCHED) { driver.closeAsync() }
                assertFalse(closed.isCompleted)
                assertFailsWith<IllegalStateException> { values(driver) }
                finish.complete(Unit)
                assertEquals(1L, transaction.await())
                closed.await()
                driver.closeAsync()
                assertFailsWith<IllegalStateException> { driver.execute("DELETE FROM items") }
            }
        }
    }

    private suspend fun withDriver(block: suspend (SQLiteDriver) -> Unit) {
        val driver = SQLiteDriver(BundledTestDriver.openConnection(":memory:"))
        try {
            driver.execute("CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, value INTEGER NOT NULL)")
            block(driver)
        } finally {
            driver.closeAsync()
        }
    }

    private suspend fun values(driver: SQLiteDriver): List<Long> =
        driver.fetch("SELECT value FROM items ORDER BY id").toList().map { it.value(0) as Long }
}
