@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.driver.sqlx4k

import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.MigrationSessionLock
import com.zxhhyj.storm.sql.SqliteDialect
import io.github.smyrgeorge.sqlx4k.Connection
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.ExecuteResult
import io.github.smyrgeorge.sqlx4k.QueryExecutor
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.Transaction
import io.github.smyrgeorge.sqlx4k.ValueEncoderRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sqlx4kDriverTransactionTest {
    @Test
    fun nativeInsertUsesOneResultFromTheActiveExecutor() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        try {
            backend.insertResult = ExecuteResult(1L, 43L)
            assertEquals(InsertResult(1L, 43L), driver.executeInsert("one row"))
            backend.insertResult = ExecuteResult(2L, 44L)
            assertEquals(InsertResult(2L, null), driver.executeInsert("two rows"))
            driver.transaction {
                val active = backend.transactions.single()
                active.insertResult = ExecuteResult(1L, null)
                assertEquals(InsertResult(1L, null), driver.executeInsert("no generated key"))
                active.insertResult = ExecuteResult(1L, 0L)
                assertEquals(InsertResult(1L, 0L), driver.executeInsert("zero key"))
                active.insertResult = ExecuteResult(0L, 43L)
                assertEquals(InsertResult(0L, null), driver.executeInsert("ignored"))
            }
            assertEquals(listOf("insert:one row", "insert:two rows"), backend.events)
            assertEquals(listOf("insert:no generated key", "insert:zero key", "insert:ignored", "commit"), backend.transactions.single().events)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun nestedTransactionsRetainBothDriverContexts() = runBlocking {
        val backendA = Backend()
        val backendB = Backend()
        val a = Sqlx4kDriver(backendA, SqliteDialect)
        val b = Sqlx4kDriver(backendB, SqliteDialect)
        val failure = IllegalArgumentException("rollback A")

        val actual = assertFailsWith<IllegalArgumentException> {
            a.transaction {
                a.execute("a1")
                b.execute("outside B")
                b.transaction {
                    b.execute("b1")
                    a.savepoint("nested_a") {
                        a.execute("a2")
                        assertEquals(1, a.fetch("query A").count())
                        assertEquals(1, b.fetch("query B").count())
                    }
                }
                throw failure
            }
        }
        assertTrue(actual.hasCause(failure))

        assertTrue(backendA.events.isEmpty())
        assertEquals(listOf("execute:outside B"), backendB.events)
        assertEquals(
            listOf("execute:a1", "savepoint:nested_a", "execute:a2", "fetch:query A", "release:nested_a", "rollback"),
            backendA.transactions.single().events,
        )
        assertEquals(listOf("execute:b1", "fetch:query B", "commit"), backendB.transactions.single().events)
    }

    @Test
    fun siblingCannotWriteIntoAnotherCoroutinesSavepoint() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        driver.transaction {
            withTimeout(5_000) {
                coroutineScope {
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val nested = async {
                        assertFailsWith<IllegalArgumentException> {
                            driver.savepoint("nested") {
                                driver.execute("nested write")
                                entered.complete(Unit)
                                release.await()
                                throw IllegalArgumentException("rollback savepoint")
                            }
                        }
                    }
                    entered.await()
                    try {
                        assertFailsWith<IllegalStateException> { driver.execute("sibling write") }
                    } finally {
                        release.complete(Unit)
                    }
                    nested.await()
                }
            }
            driver.execute("outer write")
        }
        assertEquals(
            listOf("savepoint:nested", "execute:nested write", "rollbackTo:nested", "release:nested", "execute:outer write", "commit"),
            backend.transactions.single().events,
        )
    }

    @Test
    fun rejectsReentrantStreamingAndDetachedOperations() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        driver.transaction {
            driver.fetch("query").collect {
                assertFailsWith<IllegalStateException> { driver.execute("reentrant write") }
            }
            assertFailsWith<IllegalStateException> {
                withContext(NonCancellable) { driver.execute("detached write") }
            }
            driver.execute("outer write")
        }
        assertEquals(listOf("fetch:query", "execute:outer write", "commit"), backend.transactions.single().events)
    }

    @Test
    fun cancellationRollsBackSavepointAndTransactionAndExpiresItsContext() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val entered = CompletableDeferred<CoroutineContext>()
        val task = launch {
            driver.transaction {
                driver.savepoint("nested") {
                    entered.complete(currentCoroutineContext().minusKey(Job))
                    awaitCancellation()
                }
            }
        }
        val oldContext = entered.await()
        task.cancelAndJoin()
        assertEquals(
            listOf("savepoint:nested", "rollbackTo:nested", "release:nested", "rollback"),
            backend.transactions.single().events,
        )
        assertFailsWith<IllegalStateException> {
            withContext(oldContext) { driver.execute("expired write") }
        }
        driver.execute("outside transaction")
        assertEquals(listOf("execute:outside transaction"), backend.events)
    }

    @Test
    fun cancellationDuringBeginStillRollsBackTheAcquiredTransaction() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        backend.onBegin = {
            started.complete(Unit)
            finish.await()
        }
        val task = launch {
            driver.transaction { error("cancelled transaction must not run its block") }
        }
        started.await()
        task.cancel()
        finish.complete(Unit)
        task.join()
        assertEquals(listOf("rollback"), backend.transactions.single().events)
    }

    @Test
    fun rollbackFailureIsSuppressedAndDoesNotReplaceTheBodyFailure() = runBlocking {
        val backend = Backend()
        val original = IllegalArgumentException("transaction body failed")
        val rollback = IllegalStateException("rollback failed")
        backend.rollbackFailure = rollback
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val actual = assertFailsWith<IllegalArgumentException> {
            driver.transaction { throw original }
        }
        assertTrue(actual.hasCause(original))
        assertTrue(actual.hasSuppressed(rollback))
        assertEquals(listOf("rollback"), backend.transactions.single().events)
    }

    @Test
    fun failedSavepointCleanupMarksTransactionRollbackOnly() = runBlocking {
        val backend = Backend()
        val rollback = IllegalStateException("savepoint rollback failed")
        backend.savepointRollbackFailure = rollback
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val actual = assertFailsWith<IllegalStateException> {
            driver.transaction {
                val original = assertFailsWith<IllegalArgumentException> {
                    driver.savepoint("nested") { throw IllegalArgumentException("body failure") }
                }
                assertTrue(original.hasSuppressed(rollback))
            }
        }
        assertTrue(actual.hasCause(rollback))
        assertEquals(listOf("savepoint:nested", "rollbackTo:nested", "rollback"), backend.transactions.single().events)
    }

    @Test
    fun closeDrainsTransactionAndWaitsForActualPoolCloseDespiteCancelledWaiter() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val closing = CompletableDeferred<Unit>()
        val finishClose = CompletableDeferred<Unit>()
        backend.onClose = {
            closing.complete(Unit)
            finishClose.await()
        }
        withTimeout(5_000) {
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val running = async {
                    driver.transaction {
                        driver.execute("first write")
                        assertFailsWith<IllegalStateException> { driver.closeAsync() }
                        driver.close()
                        entered.complete(Unit)
                        resume.await()
                        driver.savepoint("nested") { driver.execute("admitted write") }
                        42
                    }
                }
                try {
                    entered.await()
                    driver.close()
                    assertEquals(0, backend.closeCalls)
                    assertFailsWith<IllegalStateException> { driver.execute("new write") }
                    assertFailsWith<IllegalStateException> { driver.fetch("new query").count() }
                    assertFailsWith<IllegalStateException> { driver.transaction {} }
                    val cancelled = async(start = CoroutineStart.UNDISPATCHED) { driver.closeAsync() }
                    assertFalse(cancelled.isCompleted)
                    cancelled.cancelAndJoin()
                    val waiting = async(start = CoroutineStart.UNDISPATCHED) { driver.closeAsync() }
                    resume.complete(Unit)
                    closing.await()
                    assertFalse(waiting.isCompleted)
                    finishClose.complete(Unit)
                    assertEquals(42, running.await())
                    waiting.await()
                } finally {
                    finishClose.complete(Unit)
                }
            }
        }
        driver.closeAsync()
        driver.close()
        assertEquals(1, backend.closeCalls)
        assertEquals(listOf("execute:first write", "savepoint:nested", "execute:admitted write", "release:nested", "commit"), backend.transactions.single().events)
    }

    @Test
    fun collectingQueryRejectsAwaitedCloseButCanRequestShutdown() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        driver.fetch("query").collect {
            assertFailsWith<IllegalStateException> { driver.closeAsync() }
            driver.close()
            assertEquals(0, backend.closeCalls)
        }
        driver.closeAsync()
        assertEquals(1, backend.closeCalls)
        assertFailsWith<IllegalStateException> { driver.execute("after close") }
        Unit
    }

    @Test
    fun poolClosesOnlyAfterAllAdmittedQueriesFinish() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        withTimeout(5_000) {
            coroutineScope {
                val enteredFirst = CompletableDeferred<Unit>()
                val enteredSecond = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val releaseSecond = CompletableDeferred<Unit>()
                val first = launch {
                    driver.fetch("first query").collect {
                        enteredFirst.complete(Unit)
                        releaseFirst.await()
                    }
                }
                val second = launch {
                    driver.fetch("second query").collect {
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
                assertEquals(0, backend.closeCalls)
                assertFalse(waiter.isCompleted)
                releaseSecond.complete(Unit)
                second.join()
                waiter.await()
                assertEquals(1, backend.closeCalls)
            }
        }
    }

    @Test
    fun deferredPoolCloseFailureDoesNotTurnSuccessfulCommitIntoFailure() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, SqliteDialect)
        val closeFailure = IllegalStateException("pool close failed")
        backend.closeFailure = closeFailure
        assertEquals(42, driver.transaction {
            driver.close()
            driver.execute("admitted write")
            42
        })
        assertEquals(listOf("execute:admitted write", "commit"), backend.transactions.single().events)
        val failure = assertFailsWith<IllegalStateException> { driver.closeAsync() }
        assertTrue(failure.hasCause(closeFailure))
        driver.close()
        assertEquals(1, backend.closeCalls)
    }

    @Test
    fun postgresOptionsRunAsFirstTransactionStatementAndDoNotChangeLaterTransactions() = runBlocking {
        val backend = Backend()
        val driver = Sqlx4kDriver(backend, postgresDialect)
        for (isolation in TransactionIsolation.entries) {
            val options = TransactionOptions(isolation = isolation, readOnly = true)
            driver.transaction(options) {
                driver.execute("body")
                driver.savepoint("nested") { driver.execute("nested body") }
            }
            val settings = "SET TRANSACTION ISOLATION LEVEL ${isolation.name.replace('_', ' ')}, READ ONLY"
            assertEquals(
                listOf("execute:$settings", "execute:body", "savepoint:nested", "execute:nested body", "release:nested", "commit"),
                backend.transactions.last().events,
            )
        }
        driver.transaction(TransactionOptions(readOnly = true)) { driver.execute("read only") }
        assertEquals(listOf("execute:SET TRANSACTION READ ONLY", "execute:read only", "commit"), backend.transactions.last().events)
        driver.transaction { driver.execute("default") }
        assertEquals(listOf("execute:default", "commit"), backend.transactions.last().events)
    }

    @Test
    fun unsupportedExplicitOptionsAndSessionLockMigrationsFailBeforeBegin() = runBlocking {
        val backend = Backend()
        val mysql = object : Dialect {
            override val name = "mysql"
            override fun migrationSessionLock() = MigrationSessionLock("acquire", "release")
        }
        val driver = Sqlx4kDriver(backend, mysql)
        assertFailsWith<IllegalArgumentException> {
            driver.transaction(TransactionOptions(readOnly = true)) { error("not reached") }
        }
        assertFailsWith<IllegalArgumentException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.READ_COMMITTED)) { error("not reached") }
        }
        assertFailsWith<IllegalArgumentException> { driver.migrationTransaction { error("not reached") } }
        assertTrue(backend.transactions.isEmpty())
    }

    @Test
    fun failedTransactionSettingsRollBackAndPreserveOriginalAndCleanupErrors() = runBlocking {
        val backend = Backend()
        val settingsFailure = IllegalStateException("SET TRANSACTION failed")
        val rollbackFailure = IllegalArgumentException("rollback failed")
        backend.settingsFailure = settingsFailure
        backend.rollbackFailure = rollbackFailure
        val driver = Sqlx4kDriver(backend, postgresDialect)
        val actual = assertFailsWith<IllegalStateException> {
            driver.transaction(TransactionOptions(readOnly = true)) { error("not reached") }
        }
        assertTrue(actual.hasCause(settingsFailure))
        assertTrue(actual.hasSuppressed(rollbackFailure))
        assertEquals(listOf("execute:SET TRANSACTION READ ONLY", "rollback"), backend.transactions.single().events)
    }

    @Test
    fun caughtPostgresStatementFailureRollsBackOnlyItsTransactionFrame() = runBlocking {
        val backendFailure = IllegalStateException("backend statement failure")
        val backend = Backend().apply { statementFailure = backendFailure }
        val driver = Sqlx4kDriver(backend, postgresDialect)
        val outer = assertFailsWith<IllegalStateException> {
            driver.transaction {
                assertFailsWith<IllegalStateException> { driver.execute("bad") }
                assertFailsWith<IllegalStateException> { driver.execute("must not execute") }
            }
        }
        assertTrue(outer.hasCause(backendFailure))
        assertEquals(listOf("execute:bad", "rollback"), backend.transactions.last().events)
        driver.transaction {
            val nested = assertFailsWith<IllegalStateException> {
                driver.savepoint("inner") {
                    assertFailsWith<IllegalStateException> { driver.execute("bad") }
                }
            }
            assertTrue(nested.hasCause(backendFailure))
            driver.execute("after savepoint")
        }
        assertEquals(listOf("savepoint:inner", "execute:bad", "rollbackTo:inner", "release:inner", "execute:after savepoint", "commit"), backend.transactions.last().events)
    }

    @Test
    fun postgresFetchFailurePoisonsFrameButCollectorAndBindingErrorsDoNot() = runBlocking {
        val backendFailure = IllegalStateException("backend fetch failure")
        val backend = Backend().apply { statementFailure = backendFailure }
        val driver = Sqlx4kDriver(backend, postgresDialect)
        val outer = assertFailsWith<IllegalStateException> {
            driver.transaction {
                assertFailsWith<IllegalStateException> { driver.fetch("bad query").first() }
            }
        }
        assertTrue(outer.hasCause(backendFailure))
        assertEquals(listOf("fetch:bad query", "rollback"), backend.transactions.last().events)
        driver.transaction {
            assertFailsWith<SQLError> { driver.execute("no placeholders", listOf(1)) }
            assertFailsWith<IllegalArgumentException> {
                driver.fetch("query").collect { throw IllegalArgumentException("collector failure") }
            }
            driver.fetch("early first").first()
            driver.execute("after collector")
        }
        assertEquals(listOf("fetch:query", "fetch:early first", "execute:after collector", "commit"), backend.transactions.last().events)
    }

    private val postgresDialect = object : Dialect {
        override val name = "postgresql"
    }

    private fun Throwable.hasCause(expected: Throwable): Boolean =
        generateSequence(this) { it.cause }.any { it === expected }

    private fun Throwable.hasSuppressed(expected: Throwable): Boolean =
        generateSequence(this) { it.cause }.flatMap { it.suppressedExceptions }.any { it.hasCause(expected) }

    private open class Executor : QueryExecutor {
        override val encoders = ValueEncoderRegistry()
        val events = mutableListOf<String>()
        var insertResult = ExecuteResult(1L, null)

        override suspend fun executeWithResult(statement: Statement): Result<ExecuteResult> {
            events += "insert:${statement.sql}"
            return Result.success(insertResult)
        }

        override suspend fun execute(sql: String): Result<Long> {
            events += "execute:$sql"
            return Result.success(1L)
        }

        override suspend fun execute(statement: Statement): Result<Long> = execute(statement.sql)

        override suspend fun fetchAll(sql: String): Result<ResultSet> = error("Unused by this adapter")

        override suspend fun fetchAll(statement: Statement): Result<ResultSet> = fetchAll(statement.sql)

        override fun fetch(sql: String, fetchSize: Int): Flow<ResultSet.Row> = flow {
            events += "fetch:$sql"
            emit(ResultSet.Row(emptyList()))
        }

        override fun fetch(statement: Statement, fetchSize: Int): Flow<ResultSet.Row> = fetch(statement.sql, fetchSize)
    }

    private class Backend : Executor(), QueryExecutor.Transactional, ConnectionPool {
        val transactions = mutableListOf<RecordingTransaction>()
        var onBegin: suspend () -> Unit = {}
        var rollbackFailure: Throwable? = null
        var savepointRollbackFailure: Throwable? = null
        var settingsFailure: Throwable? = null
        var statementFailure: Throwable? = null
        var onClose: suspend () -> Unit = {}
        var closeFailure: Throwable? = null
        var closeCalls = 0
            private set

        override fun poolSize(): Int = 1

        override fun poolIdleSize(): Int = 1

        override suspend fun acquire(): Result<Connection> = error("Unused by this adapter")

        override suspend fun close(): Result<Unit> {
            yield()
            closeCalls++
            onClose()
            return closeFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override suspend fun begin(): Result<Transaction> {
            val transaction = RecordingTransaction(rollbackFailure, savepointRollbackFailure, settingsFailure, statementFailure)
            transactions += transaction
            onBegin()
            return Result.success(transaction)
        }
    }

    private class RecordingTransaction(
        private val rollbackFailure: Throwable?,
        private val savepointRollbackFailure: Throwable?,
        private val settingsFailure: Throwable?,
        private val statementFailure: Throwable?,
    ) : Executor(), Transaction {
        override var status = Transaction.Status.Open
            private set
        override var commited = false
            private set
        override var rollbacked = false
            private set

        override suspend fun execute(sql: String): Result<Long> {
            val result = super.execute(sql)
            val failure = when {
                sql.startsWith("SET TRANSACTION") -> settingsFailure
                sql == "bad" -> statementFailure
                else -> null
            }
            return failure?.let { Result.failure(it) } ?: result
        }

        override fun fetch(sql: String, fetchSize: Int): Flow<ResultSet.Row> =
            if (sql == "bad query" && statementFailure != null) flow {
                events += "fetch:$sql"
                throw statementFailure
            } else super<Executor>.fetch(sql, fetchSize)

        override suspend fun commit(): Result<Unit> {
            yield()
            events += "commit"
            commited = true
            status = Transaction.Status.Closed
            return Result.success(Unit)
        }

        override suspend fun rollback(): Result<Unit> {
            yield()
            events += "rollback"
            rollbackFailure?.let { return Result.failure(it) }
            rollbacked = true
            status = Transaction.Status.Closed
            return Result.success(Unit)
        }

        override suspend fun savepoint(name: String): Result<Unit> {
            yield()
            events += "savepoint:$name"
            return Result.success(Unit)
        }

        override suspend fun releaseSavepoint(name: String): Result<Unit> {
            yield()
            events += "release:$name"
            return Result.success(Unit)
        }

        override suspend fun rollbackToSavepoint(name: String): Result<Unit> {
            yield()
            events += "rollbackTo:$name"
            return savepointRollbackFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }
    }
}
