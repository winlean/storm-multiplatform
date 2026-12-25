@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.driver

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SQLiteDriverTransactionOptionsTest {
    @Test
    fun readOnlyEnforcesWritesAndProtectsSettingsInNestedSavepoints() = runBlocking {
        withDriver { driver ->
            driver.execute("INSERT INTO items VALUES (1)")
            driver.transaction(TransactionOptions(readOnly = true)) {
                assertEquals(1L, pragma(driver, "query_only"))
                assertEquals(listOf(1L), values(driver))
                assertFailsWith<Exception> { driver.execute("INSERT INTO items VALUES (2)") }
                assertFailsWith<Exception> { driver.execute("CREATE TABLE other(value INTEGER)") }
                assertFailsWith<Exception> { driver.executeInsert("INSERT INTO items VALUES (3)") }
                assertFailsWith<Exception> { driver.fetch("INSERT INTO items VALUES (4) RETURNING value").toList() }
                assertFailsWith<IllegalArgumentException> { driver.execute("PRAGMA query_only = OFF") }
                assertFailsWith<IllegalArgumentException> { driver.fetch("/* raw */ PRAGMA main.query_only(0)").toList() }
                assertFailsWith<IllegalArgumentException> { driver.execute("ATTACH DATABASE ':memory:' AS other") }
                assertFailsWith<IllegalArgumentException> { driver.execute("END TRANSACTION") }
                driver.savepoint("nested") {
                    assertEquals(1L, pragma(driver, "query_only"))
                    assertFailsWith<IllegalArgumentException> { driver.execute("PRAGMA query_only = 0") }
                    assertFailsWith<Exception> { driver.execute("WITH data AS (SELECT 5 AS value) INSERT INTO items SELECT value FROM data") }
                    assertEquals("value", driver.fetch("PRAGMA table_info(items)").first().value(1))
                }
                assertEquals(listOf(1L), values(driver))
            }
            assertEquals(0L, pragma(driver, "query_only"))
            assertEquals(1L, driver.execute("INSERT INTO items VALUES (6)"))
        }
    }

    @Test
    fun readOnlyRestoresExistingQueryOnlyConfiguration() = runBlocking {
        withDriver { driver ->
            driver.execute("PRAGMA query_only = ON")
            driver.transaction(TransactionOptions(readOnly = true)) {
                assertEquals(1L, pragma(driver, "query_only"))
                assertEquals(emptyList(), values(driver))
            }
            assertEquals(1L, pragma(driver, "query_only"))
            assertFailsWith<Exception> { driver.execute("INSERT INTO items VALUES (1)") }
            driver.execute("PRAGMA query_only = OFF")
            assertEquals(1L, driver.execute("INSERT INTO items VALUES (1)"))
        }
    }

    @Test
    fun readOnlyRestoresOnFailureAndCancellationBeforeAdmittingWaitingWrite() = runBlocking {
        withTimeout(10_000) {
            withDriver { driver ->
                assertFailsWith<IllegalStateException> {
                    driver.transaction(TransactionOptions(readOnly = true)) { error("user failure") }
                }
                assertEquals(0L, pragma(driver, "query_only"))
                val entered = CompletableDeferred<Unit>()
                val reader = async {
                    driver.transaction(TransactionOptions(readOnly = true)) {
                        assertEquals(1L, pragma(driver, "query_only"))
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
                entered.await()
                val writer = async(start = CoroutineStart.UNDISPATCHED) {
                    driver.execute("INSERT INTO items VALUES (1)")
                }
                withContext(driver.ioContext) { assertFalse(writer.isCompleted) }
                reader.cancelAndJoin()
                assertEquals(1L, writer.await())
                assertEquals(0L, pragma(driver, "query_only"))
                assertEquals(listOf(1L), values(driver))
            }
        }
    }

    @Test
    fun serializableForcesAndRestoresReadUncommittedPragma() = runBlocking {
        withDriver { driver ->
            driver.execute("PRAGMA read_uncommitted = ON")
            assertEquals(1L, pragma(driver, "read_uncommitted"))
            val options = TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE, immediate = false)
            driver.transaction(options) {
                assertEquals(0L, pragma(driver, "read_uncommitted"))
                assertEquals(1L, driver.execute("INSERT INTO items VALUES (1)"))
                driver.savepoint("nested") {
                    assertFailsWith<IllegalArgumentException> { driver.execute("PRAGMA read_uncommitted = TRUE") }
                    assertEquals(0L, pragma(driver, "read_uncommitted"))
                    assertEquals(1L, driver.execute("INSERT INTO items VALUES (2)"))
                }
            }
            assertEquals(1L, pragma(driver, "read_uncommitted"))
            assertFailsWith<IllegalStateException> {
                driver.transaction(options.copy(readOnly = true)) {
                    assertEquals(0L, pragma(driver, "read_uncommitted"))
                    assertEquals(1L, pragma(driver, "query_only"))
                    error("user failure")
                }
            }
            assertEquals(1L, pragma(driver, "read_uncommitted"))
            assertEquals(0L, pragma(driver, "query_only"))
            assertEquals(listOf(1L, 2L), values(driver))
        }
    }

    @Test
    fun unsupportedIsolationIsRejectedBeforeTheBlock() = runBlocking {
        withDriver { driver ->
            for (isolation in listOf(TransactionIsolation.READ_UNCOMMITTED, TransactionIsolation.READ_COMMITTED, TransactionIsolation.REPEATABLE_READ)) {
                var ran = false
                assertFailsWith<IllegalArgumentException> {
                    driver.transaction(TransactionOptions(isolation = isolation)) { ran = true }
                }
                assertFalse(ran)
            }
            assertEquals(1L, driver.execute("INSERT INTO items VALUES (1)"))
        }
    }

    @Test
    fun failedSettingsApplyAndBeginStillRestoreConnectionConfiguration() = runBlocking {
        for (failSql in listOf("PRAGMA query_only = 1;", "BEGIN TRANSACTION;")) {
            val base = BundledTestDriver.openConnection(":memory:")
            val connection = object : SQLiteConnection by base {
                override suspend fun executeAsync(sql: String) {
                    if (sql == failSql) {
                        if (sql.startsWith("PRAGMA")) base.executeAsync(sql)
                        error("injected setup failure")
                    }
                    base.executeAsync(sql)
                }
            }
            withDriver(connection) { driver ->
                var ran = false
                assertFailsWith<IllegalStateException> {
                    driver.transaction(TransactionOptions(readOnly = true)) { ran = true }
                }
                assertFalse(ran)
                assertEquals(0L, pragma(driver, "query_only"))
                assertEquals(1L, driver.execute("INSERT INTO items VALUES (1)"))
            }
        }
    }

    @Test
    fun restoreFailurePoisonsConnectionWithoutMaskingBlockFailure() = runBlocking {
        val base = BundledTestDriver.openConnection(":memory:")
        val connection = object : SQLiteConnection by base {
            var closed = false
            override suspend fun executeAsync(sql: String) {
                if (sql == "PRAGMA query_only = 0;") error("injected restore failure")
                base.executeAsync(sql)
            }
            override fun close() {
                closed = true
                base.close()
            }
            override suspend fun closeAsync() {
                closed = true
                base.closeAsync()
            }
        }
        withDriver(connection) { driver ->
            val failure = assertFailsWith<IllegalStateException> {
                driver.transaction(TransactionOptions(readOnly = true)) { error("user failure") }
            }
            assertEquals("user failure", failure.message)
            assertTrue(failure.suppressedExceptions.any { it.cause?.message == "injected restore failure" })
            assertFailsWith<IllegalStateException> { driver.execute("INSERT INTO items VALUES (1)") }
            driver.closeAsync()
            assertTrue(connection.closed)
        }
    }

    @Test
    fun restoreFailureAfterCommitReportsCommitAndClosesConnection() = runBlocking {
        val base = BundledTestDriver.openConnection(":memory:")
        base.executeAsync("PRAGMA read_uncommitted = ON")
        val connection = object : SQLiteConnection by base {
            var committed = false
            override suspend fun executeAsync(sql: String) {
                if (sql == "PRAGMA read_uncommitted = 1;") error("injected restore failure")
                base.executeAsync(sql)
                if (sql == "END TRANSACTION;") committed = true
            }
        }
        withDriver(connection) { driver ->
            val failure = assertFailsWith<IllegalStateException> {
                driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) {
                    driver.execute("INSERT INTO items VALUES (1)")
                }
            }
            assertTrue(connection.committed)
            assertTrue(failure.message.orEmpty().contains("committed"))
            assertFailsWith<IllegalStateException> { values(driver) }
            driver.closeAsync()
        }
    }

    private suspend fun withDriver(
        connection: SQLiteConnection = BundledTestDriver.openConnection(":memory:"),
        block: suspend (SQLiteDriver) -> Unit,
    ) {
        val driver = SQLiteDriver(connection)
        try {
            driver.execute("CREATE TABLE items(value INTEGER)")
            block(driver)
        } finally {
            driver.closeAsync()
        }
    }

    private suspend fun pragma(driver: SQLiteDriver, name: String): Long = driver.fetch("PRAGMA $name").first().value(0) as Long
    private suspend fun values(driver: SQLiteDriver): List<Long> = driver.fetch("SELECT value FROM items ORDER BY value").toList().map { it.value(0) as Long }
}
