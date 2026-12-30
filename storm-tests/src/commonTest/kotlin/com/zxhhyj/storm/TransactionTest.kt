@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.driver.Attributes
import com.zxhhyj.storm.driver.InterceptingDriver
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class TransactionTest : MultiDriverTest() {

    private fun TestDriver.openTransactionDb() = openDb(
        version = 1,
        onDatabaseCreate = {
            execSQL(AutoincTable createTable IfNotExists)
            execSQL("DELETE FROM t_autoinc;")
        }
    )

    @Test
    fun testCommitPersistsData() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            insert(AutoincTable) {
                this[AutoincTable.id] = 1L
                this[AutoincTable.name] = "alice"
            }
            insert(AutoincTable) {
                this[AutoincTable.id] = 2L
                this[AutoincTable.name] = "bob"
            }
        }
        val list = db.transaction {
            db.form(AutoincTable).selectAll().toList()
        }
        assertEquals(2, list.size, "Transaction commit should persist both rows")
        db.close()
    }

    @Test
    fun testExceptionTriggersRollback() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            insert(AutoincTable) {
                this[AutoincTable.id] = 1L
                this[AutoincTable.name] = "before"
            }
        }
        assertFailsWith<IllegalStateException> {
            db.transaction {
                insert(AutoincTable) {
                    this[AutoincTable.id] = 2L
                    this[AutoincTable.name] = "will-rollback"
                }
                throw IllegalStateException("rollback!")
            }
        }
        val list = db.transaction {
            db.form(AutoincTable).selectAll().toList()
        }
        assertEquals(
            1,
            list.size,
            "Only the row from the first successful transaction should exist"
        )
        assertEquals("before", list[0][AutoincTable.name])
        db.close()
    }

    @Test
    fun completionObserversFollowTheirSavepointAndIsolateFailures() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        val calls = mutableListOf<String>()
        suspend fun observe(name: String, fail: Boolean = false) = db.onTransactionCompletion { committed ->
            calls += "$name:$committed"
            if (fail) error("observer failed")
        }
        try {
            observe("outside", fail = true)
            assertEquals(listOf("outside:true"), calls)
            calls.clear()
            val result = db.transaction {
                observe("outer", fail = true)
                db.transaction { observe("released") }
                val failure = assertFailsWith<IllegalStateException> {
                    db.transaction {
                        observe("inner")
                        db.transaction { observe("inner-released", fail = true) }
                        assertTrue(calls.isEmpty())
                        error("rollback savepoint")
                    }
                }
                assertEquals("rollback savepoint", failure.message)
                assertEquals(listOf("inner-released:false", "inner:false"), calls)
                observe("last")
                42
            }
            assertEquals(42, result)
            assertEquals(listOf("inner-released:false", "inner:false", "outer:true", "released:true", "last:true"), calls)
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun cancellationUnwindsReleasedSavepointsInReverseOrder() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        val calls = mutableListOf<Pair<Int, Boolean>>()
        try {
            withTimeout(5_000) {
                val entered = CompletableDeferred<Unit>()
                val tx = launch {
                    db.transaction {
                        db.onTransactionCompletion { calls += 1 to it }
                        db.transaction { db.onTransactionCompletion { calls += 2 to it; error("observer failed") } }
                        db.onTransactionCompletion { calls += 3 to it }
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
                entered.await()
                assertTrue(calls.isEmpty())
                tx.cancelAndJoin()
                assertTrue(tx.isCancelled)
            }
            assertEquals(listOf(3 to false, 2 to false, 1 to false), calls)
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun structuredChildrenRetainEveryRegistrationInOrderAcrossFrames() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        val calls = mutableListOf<Pair<Int, Boolean>>()
        suspend fun observe(id: Int) = db.onTransactionCompletion { calls += id to it }
        try {
            db.transaction {
                withTimeout(5_000) {
                    val nested = CompletableDeferred<Unit>()
                    val registered = CompletableDeferred<Unit>()
                    launch(Dispatchers.Default) {
                        nested.await()
                        observe(2)
                        registered.complete(Unit)
                    }
                    db.transaction {
                        observe(1)
                        nested.complete(Unit)
                        registered.await()
                        observe(3)
                    }
                }
                coroutineScope { for (id in 4..128) launch(Dispatchers.Default) { observe(id) } }
                assertTrue(calls.isEmpty())
            }
            assertEquals((1..3).map { it to true }, calls.take(3))
            assertEquals((4..128).map { it to true }, calls.drop(3).sortedBy { it.first })
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun wrappedCommittedFailureOnlyCommitsObserversOnItsOwnDatabase() = runOnEachDriver { driver ->
        val delegate = SQLiteDriver(driver.openConnection(":memory:"))
        val calls = mutableListOf<String>()
        val transport = object : StormDriver by delegate {
            val failure = TransactionCommittedException("committed", IllegalStateException("cleanup"), this)
            var afterCommit: () -> Unit = {}

            override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T {
                delegate.transaction(options, block)
                assertTrue(calls.isEmpty())
                afterCommit()
                throw failure
            }
        }
        val db = openReadWriteDatabase {
            this.driver = InterceptingDriver(transport, emptyList(), Attributes())
            logger { }
            schemaManagement = SchemaManagement.OFF
        }
        try {
            val rollbackDb = driver.openTransactionDb()
            try {
                val failure = assertFailsWith<TransactionCommittedException> {
                    rollbackDb.transaction {
                        rollbackDb.onTransactionCompletion { calls += "other:$it" }
                        db.transaction {
                            db.onTransactionCompletion { calls += "committed:$it"; error("observer failed") }
                        }
                    }
                }
                assertSame(transport.failure, failure)
                assertEquals(listOf("committed:true", "other:false"), calls)
                calls.clear()
                assertSame(failure, assertFailsWith<TransactionCommittedException> {
                    db.transaction {
                        db.onTransactionCompletion { calls += "body:$it" }
                        throw failure
                    }
                })
                assertEquals(listOf("body:false"), calls)
                calls.clear()
                var reported: Throwable? = null
                coroutineScope {
                    launch {
                        val caller = coroutineContext.job
                        transport.afterCommit = { caller.cancel() }
                        reported = runCatching {
                            db.transaction { db.onTransactionCompletion { calls += "cancelled:$it" } }
                        }.exceptionOrNull()
                    }
                }
                assertSame(failure, reported)
                assertEquals(listOf("cancelled:true"), calls)
            } finally {
                rollbackDb.shutdown()
            }
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun testConsecutiveTransactionsAreIsolated() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            insert(AutoincTable) {
                this[AutoincTable.id] = 1L
                this[AutoincTable.name] = "first"
            }
        }
        assertFailsWith<RuntimeException> {
            db.transaction {
                insert(AutoincTable) {
                    this[AutoincTable.id] = 2L
                    this[AutoincTable.name] = "second"
                }
                throw RuntimeException("fail")
            }
        }
        db.transaction {
            insert(AutoincTable) {
                this[AutoincTable.id] = 3L
                this[AutoincTable.name] = "third"
            }
        }
        val list = db.transaction {
            db.form(AutoincTable).selectAll().toList()
        }
        assertEquals(2, list.size, "First and third should persist; second was rolled back")
        val names = list.map { it[AutoincTable.name] }.sorted()
        assertEquals(listOf("first", "third"), names)
        db.close()
    }

    @Test
    fun testExecSQLInTransactionIsVisible() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            db.execSQL("INSERT INTO t_autoinc (id, name) VALUES (1, 'direct');")
        }
        val list = db.transaction {
            db.form(AutoincTable).selectAll().toList()
        }
        assertEquals(1, list.size)
        assertEquals("direct", list[0][AutoincTable.name])
        db.close()
    }

    @Test
    fun testTransactionScopeDeleteAll() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            insert(AutoincTable) {
                this[AutoincTable.id] = 1L
                this[AutoincTable.name] = "keep"
            }
        }
        var count = db.transaction {
            db.form(AutoincTable).selectAll().count()
        }
        assertTrue(count > 0, "TransactionScope insert should work")
        db.transaction { deleteAll(AutoincTable) }
        count = db.transaction {
            db.form(AutoincTable).selectAll().count()
        }
        assertEquals(0L, count, "TransactionScope deleteAll should clear the table")
        db.close()
    }

    @Test
    fun testTransactionsTrackNestingPerDatabase() = runOnEachDriver { driver ->
        val a = driver.openTransactionDb()
        try {
            val b = driver.openTransactionDb()
            try {
                withTimeout(5_000) {
                    assertFalse(a.isInTransaction())
                    assertFalse(b.isInTransaction())
                    val failure = assertFailsWith<IllegalStateException> {
                        a.transaction {
                            assertEquals(0, depth)
                            assertTrue(a.isInTransaction())
                            assertFalse(b.isInTransaction())
                            insert(AutoincTable) {
                                this[AutoincTable.id] = 1L
                                this[AutoincTable.name] = "a-outer"
                            }
                            b.transaction {
                                assertEquals(0, depth)
                                assertTrue(a.isInTransaction())
                                assertTrue(b.isInTransaction())
                                insert(AutoincTable) {
                                    this[AutoincTable.id] = 2L
                                    this[AutoincTable.name] = "b-committed"
                                }
                                a.transaction {
                                    assertEquals(1, depth)
                                    assertTrue(a.isInTransaction())
                                    assertTrue(b.isInTransaction())
                                    insert(AutoincTable) {
                                        this[AutoincTable.id] = 3L
                                        this[AutoincTable.name] = "a-nested"
                                    }
                                }
                                assertEquals(2L, a.form(AutoincTable).selectAll().count())
                                assertEquals(1L, b.form(AutoincTable).selectAll().count())
                            }
                            assertTrue(a.isInTransaction())
                            assertFalse(b.isInTransaction())
                            error("roll back only a")
                        }
                    }
                    assertEquals("roll back only a", failure.message)
                    assertFalse(a.isInTransaction())
                    assertFalse(b.isInTransaction())
                    assertEquals(0L, a.form(AutoincTable).selectAll().count())
                    assertEquals(
                        listOf("b-committed"),
                        b.form(AutoincTable).selectAll().toList().map { it[AutoincTable.name] },
                    )
                }
            } finally {
                b.close()
            }
        } finally {
            a.close()
        }
    }

    @Test
    fun transactionBodyTimeoutRollsBackAndLeavesConnectionUsable() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        try {
            assertFailsWith<TimeoutCancellationException> {
                db.transaction(timeout = 250.milliseconds) {
                    insert(AutoincTable) {
                        this[AutoincTable.id] = 1L
                        this[AutoincTable.name] = "timeout"
                    }
                    awaitCancellation()
                }
            }
            assertFalse(db.isInTransaction())
            assertEquals(0L, db.form(AutoincTable).selectAll().count())
            db.transaction {
                insert(AutoincTable) {
                    this[AutoincTable.id] = 2L
                    this[AutoincTable.name] = "outer"
                }
                assertFailsWith<TimeoutCancellationException> {
                    db.transaction(timeout = 250.milliseconds) {
                        insert(AutoincTable) {
                            this[AutoincTable.id] = 3L
                            this[AutoincTable.name] = "savepoint-timeout"
                        }
                        awaitCancellation()
                    }
                }
                assertTrue(db.isInTransaction())
                insert(AutoincTable) {
                    this[AutoincTable.id] = 4L
                    this[AutoincTable.name] = "after-savepoint"
                }
            }
            assertEquals(listOf(2L, 4L), db.form(AutoincTable).selectAll().orderBy(AutoincTable.id).toList().map { it[AutoincTable.id] })
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun unsupportedAndNestedTransactionOptionsFailBeforeRunningTheBody() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        try {
            assertFailsWith<IllegalArgumentException> {
                db.transaction(options = TransactionOptions(isolation = TransactionIsolation.READ_COMMITTED)) {
                    error("Unsupported isolation must be rejected before running the body")
                }
            }
            db.transaction {
                assertFailsWith<IllegalArgumentException> {
                    db.transaction(options = TransactionOptions(immediate = false)) {
                        error("A savepoint cannot change the outer transaction options")
                    }
                }
                assertTrue(db.isInTransaction())
            }
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun testCreateTableInsideTransactionIsPersisted() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1)
        db.transaction {
            db.execSQL("CREATE TABLE t_tx_ddl (id INTEGER PRIMARY KEY);")
        }
        val count = db.prepare(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='t_tx_ddl';"
        ).use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(1L, count, "CREATE TABLE inside a committed transaction must persist")
        db.close()
    }

    @Test
    fun testCreateTableInsideTransactionRollsBack() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1)
        assertFailsWith<IllegalStateException> {
            db.transaction {
                db.execSQL("CREATE TABLE t_tx_ddl_rollback (id INTEGER PRIMARY KEY);")
                error("force rollback")
            }
        }
        val count = db.prepare(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='t_tx_ddl_rollback';"
        ).use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(0L, count, "CREATE TABLE must be rolled back with the transaction")
        db.close()
    }

    @Test
    fun testTransactionScopeWriteApiParity() = runOnEachDriver { driver ->
        val db = driver.openTransactionDb()
        db.transaction {
            deleteAll(AutoincTable)
            insertInto(AutoincTable)
                .values { this[AutoincTable.id] = 1L; this[AutoincTable.name] = "via-insert-into" }
                .execute()
            update(AutoincTable).set {
                this[AutoincTable.name] = "updated"
            }.where { AutoincTable.id eq 1L }.execute()
            upsert(AutoincTable).set {
                this[AutoincTable.id] = 2L
                this[AutoincTable.name] = "upserted"
            }.onConflict(AutoincTable.id).execute()
            batchInsert(
                AutoincTable,
                listOf(
                    mapOf("id" to 3L, "name" to "batch-a"),
                    mapOf("id" to 4L, "name" to "batch-b"),
                ),
            )
            updateAll(AutoincTable) { this[AutoincTable.name] = "bulk" }
            val deleted = delete(AutoincTable).where { AutoincTable.id eq 2L }.execute()
            assertEquals(1L, deleted)
            assertTrue(AutoincTable.tableName in dirtyTables)
        }
        val names = db.transaction {
            db.form(AutoincTable).selectAll().toList().map { it[AutoincTable.name] }.sorted()
        }
        assertEquals(listOf("bulk", "bulk", "bulk"), names)
        db.close()
    }
}
