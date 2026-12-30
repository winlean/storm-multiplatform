@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalStormApi::class, FlowPreview::class)
class ReactiveQueryTest : MultiDriverTest() {

    private object QTable : Table("t_reactive") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val score = int("score")
    }

    private object OtherTable : Table("t_reactive_other") {
        val id = long("id").primaryKey().autoincrement()
    }

    private object CteTable : Table("reactive_cte") {
        val id = long("id")
    }

    @Test
    fun testObserveFollowsEntitiesInsideCteAndSubquery() = runOnEachObservedDatabase(QTable, OtherTable) { db ->
        db.insert(QTable) {
            this[QTable.id] = 1L
            this[QTable.name] = "candidate"
            this[QTable.score] = 1
        }
        val query = db.form(QTable).selectAll()
            .withCte(CteTable.tableName, db.form(OtherTable).select(OtherTable.id))
            .where { QTable.id `in` db.form(CteTable).select(CteTable.id) }
        assertEquals(setOf(QTable.tableName, OtherTable.tableName), query.referencedTableNames)
        withTimeout(5_000) {
            val results = query.observe().produceIn(this)
            try {
                assertEquals(0, results.receive().size)
                db.invalidateTables(CteTable)
                assertNull(withTimeoutOrNull(250) { results.receive() }, "the CTE name is not an entity table")
                db.insert(OtherTable) { this[OtherTable.id] = 1L }
                assertEquals(listOf("candidate"), results.receive().map { it[QTable.name] })
                db.delete(OtherTable).where { OtherTable.id eq 1L }.execute()
                assertEquals(0, results.receive().size)
            } finally {
                results.cancel()
            }
        }
    }

    @Test
    fun testObserveSnapshotsBuilderAtCreation() =
        runOnEachObservedDatabase(QTable, OtherTable) { db ->
            db.insert(QTable) {
                this[QTable.id] = 1L
                this[QTable.name] = "candidate"
                this[QTable.score] = 1
            }
            val query = db.form(QTable).selectAll()
            assertEquals(setOf(QTable.tableName), query.referencedTableNames)
            val originalRows = query.observe()
            val originalCount = query.observe { it.count() }
            query.where { QTable.id `in` db.form(OtherTable).select(OtherTable.id) }
            assertEquals(setOf(QTable.tableName, OtherTable.tableName), query.referencedTableNames)
            withTimeout(5_000) {
                val rows = originalRows.produceIn(this)
                val count = originalCount.produceIn(this)
                val filtered = query.observe().produceIn(this)
                try {
                    assertEquals(1, rows.receive().size)
                    assertEquals(1L, count.receive())
                    assertEquals(0, filtered.receive().size)
                    db.insert(OtherTable) { this[OtherTable.id] = 1L }
                    assertEquals(1, filtered.receive().size)
                    assertNull(withTimeoutOrNull(250) { rows.receive() })
                    assertNull(withTimeoutOrNull(250) { count.receive() })
                } finally {
                    rows.cancel()
                    count.cancel()
                    filtered.cancel()
                }
            }
            val failure = assertFailsWith<IllegalStateException> {
                withTimeout(5_000) {
                    query.observe { it.limit(1).toList() }.first()
                }
            }
            assertEquals("Observed queries are snapshots; modify the original builder before calling observe().", failure.message)
        }

    @Test
    fun testInitialEmit() = runOnEachObservedDatabase(QTable) { db ->
        db.transaction {
            insert(QTable) {
                this[QTable.name] = "alice"
                this[QTable.score] = 1
            }
        }
        val query = db.form(QTable).selectAll().where { QTable.name eq "alice" }
        val first = withTimeout(2_000) { query.observe().first() }
        assertEquals(1, first.size)
    }

    @Test
    fun testEmitAfterInsert() = runOnEachObservedDatabase(QTable) { db ->
        withTimeout(5_000) {
            val flow = db.form(QTable).selectAll().observe()
            val subscribed = CompletableDeferred<Unit>()
            val emits = async {
                withTimeoutOrNull(2000) {
                    flow.onEach { if (!subscribed.isCompleted) subscribed.complete(Unit) }
                        .take(2)
                        .toList()
                }
            }
            subscribed.await()
            db.transaction {
                insert(QTable) {
                    this[QTable.name] = "before"
                    this[QTable.score] = 1
                }
            }
            db.transaction {
                insert(QTable) {
                    this[QTable.name] = "after"
                    this[QTable.score] = 2
                }
            }
            val result = emits.await()
            assertNotNull(result, "should see two emits")
            assertEquals(2, result.size)
        }
    }

    @Test
    fun testBatchingMultipleWritesInOneTransaction() = runOnEachObservedDatabase(QTable) { db ->
        withTimeout(5_000) {
            val flow = db.form(QTable).selectAll().observe()
            val subscribed = CompletableDeferred<Unit>()
            val emits = async {
                withTimeoutOrNull(2000) {
                    flow.onEach { if (!subscribed.isCompleted) subscribed.complete(Unit) }
                        .take(2)
                        .toList()
                }
            }
            subscribed.await()
            db.transaction {
                insert(QTable) {
                    this[QTable.name] = "a"
                    this[QTable.score] = 1
                }
                insert(QTable) {
                    this[QTable.name] = "b"
                    this[QTable.score] = 2
                }
                insert(QTable) {
                    this[QTable.name] = "c"
                    this[QTable.score] = 3
                }
            }
            val result = emits.await()
            assertNotNull(result)
            assertEquals(2, result.size)
            assertEquals(
                3,
                result.last().size,
                "all three rows from one transaction should be visible"
            )
        }
    }

    @Test
    fun testNoEmitOnRollback() = runOnEachObservedDatabase(QTable) { db ->
        withTimeout(5_000) {
            val flow = db.form(QTable).selectAll().observe()
            val subscribed = CompletableDeferred<Unit>()
            val emits = async {
                withTimeoutOrNull(800) {
                    flow.onEach { if (!subscribed.isCompleted) subscribed.complete(Unit) }
                        .take(2)
                        .toList()
                }
            }
            subscribed.await()
            try {
                db.transaction {
                    insert(QTable) {
                        this[QTable.name] = "rollback"
                        this[QTable.score] = 1
                    }
                    throw IllegalStateException("rollback!")
                }
            } catch (_: IllegalStateException) {
            }
            val result = emits.await()
            assertNull(result, "no second emit after a rolled-back transaction")
        }
    }

    @Test
    fun testDirectWritesNotifyOnlyOnCommit() =
        runOnEachObservedDatabase(QTable) { db ->
            withTimeout(10_000) {
                // 即使写入方正持有连接，不带 SQL 的回调也能察觉到提前通知。
                // A callback without SQL can detect an early notification even while the writer holds the connection.
                val invalidations = db.observe(QTable) { Unit }.produceIn(this)
                val snapshots = db.form(QTable).selectAll().observe().produceIn(this)
                try {
                    invalidations.receive()
                    assertEquals(0, snapshots.receive().size)

                    suspend fun commitAndAssert(expectedNames: List<String>, write: suspend () -> Unit) {
                        db.transaction {
                            write()
                            assertEquals(setOf(QTable.tableName), dirtyTables)
                            assertNull(
                                withTimeoutOrNull(250) { invalidations.receive() },
                                "direct writes must not invalidate before commit",
                            )
                        }
                        invalidations.receive()
                        assertEquals(expectedNames, snapshots.receive().map { it[QTable.name] })
                        assertNull(withTimeoutOrNull(250) { invalidations.receive() }, "one invalidation per commit")
                    }

                    commitAndAssert(listOf("inserted")) {
                        db.insert(QTable) {
                            this[QTable.name] = "inserted"
                            this[QTable.score] = 1
                        }
                    }
                    commitAndAssert(listOf("updated")) {
                        db.update(QTable).set { this[QTable.name] = "updated" }
                            .where { QTable.name eq "inserted" }.execute()
                    }
                    val failure = assertFailsWith<IllegalStateException> {
                        db.transaction {
                            db.insert(QTable) {
                                this[QTable.name] = "rollback-added"
                                this[QTable.score] = 2
                            }
                            db.update(QTable).set { this[QTable.name] = "rollback-updated" }
                                .where { QTable.name eq "updated" }.execute()
                            db.delete(QTable).where { QTable.name eq "rollback-updated" }.execute()
                            error("roll back direct writes")
                        }
                    }
                    assertEquals("roll back direct writes", failure.message)
                    assertNull(
                        withTimeoutOrNull(250) { invalidations.receive() },
                        "rolled-back direct writes must not invalidate",
                    )
                    assertEquals(listOf("updated"), db.form(QTable).selectAll().toList().map { it[QTable.name] })
                    commitAndAssert(emptyList()) {
                        db.delete(QTable).where { QTable.name eq "updated" }.execute()
                    }
                } finally {
                    snapshots.cancel()
                    invalidations.cancel()
                }
            }
        }

    @Test
    fun testRawSqlInvalidationRespectsTransactionOutcome() =
        runOnEachObservedDatabase(QTable, OtherTable) { db ->
            withTimeout(5_000) {
                val declared = db.observe(QTable) { Unit }.produceIn(this)
                val explicit = db.observe(OtherTable) { Unit }.produceIn(this)
                try {
                    declared.receive()
                    explicit.receive()
                    db.execSQL("INSERT INTO t_reactive (id, name, score) VALUES (?, ?, ?);", listOf(1L, "raw", 1))
                    assertNull(withTimeoutOrNull(250) { declared.receive() }, "raw SQL does not infer affected tables")
                    db.invalidateTables(QTable)
                    declared.receive()
                    db.transaction {
                        db.execSQL(
                            "UPDATE t_reactive SET name = ? WHERE id = ?;",
                            args = listOf("committed", 1L),
                            affectedTables = listOf(QTable),
                        )
                        db.execSQL("INSERT INTO t_reactive_other (id) VALUES (1);")
                        db.invalidateTables(OtherTable)
                        assertEquals(setOf(QTable.tableName, OtherTable.tableName), dirtyTables)
                        assertNull(withTimeoutOrNull(250) { declared.receive() })
                        assertNull(withTimeoutOrNull(250) { explicit.receive() })
                    }
                    declared.receive()
                    explicit.receive()
                    val failure = assertFailsWith<IllegalStateException> {
                        db.transaction {
                            db.execSQL("DELETE FROM t_reactive;", affectedTables = listOf(QTable))
                            db.execSQL("DELETE FROM t_reactive_other;")
                            db.invalidateTables(OtherTable)
                            error("roll back raw SQL")
                        }
                    }
                    assertEquals("roll back raw SQL", failure.message)
                    assertNull(withTimeoutOrNull(250) { declared.receive() }, "rolled-back raw SQL must not invalidate")
                    assertNull(withTimeoutOrNull(250) { explicit.receive() }, "explicit invalidation is also deferred")
                    assertEquals(listOf("committed"), db.form(QTable).selectAll().toList().map { it[QTable.name] })
                    assertEquals(1L, db.form(OtherTable).selectAll().count())
                } finally {
                    declared.cancel()
                    explicit.cancel()
                }
            }
        }

    @Test
    fun testOnlySuccessfulSavepointsContributeInvalidations() =
        runOnEachObservedDatabase(QTable, OtherTable) { db ->
            withTimeout(5_000) {
                val successful = db.observe(QTable) { Unit }.produceIn(this)
                val failed = db.observe(OtherTable) { Unit }.produceIn(this)
                try {
                    successful.receive()
                    failed.receive()
                    db.transaction {
                        db.transaction {
                            insert(QTable) {
                                this[QTable.name] = "from-savepoint"
                                this[QTable.score] = 1
                            }
                        }
                        assertEquals(setOf(QTable.tableName), dirtyTables)
                        val failure = assertFailsWith<IllegalStateException> {
                            db.transaction {
                                db.insert(OtherTable) { this[OtherTable.id] = 1L }
                                error("roll back savepoint")
                            }
                        }
                        assertEquals("roll back savepoint", failure.message)
                        assertEquals(setOf(QTable.tableName), dirtyTables)
                        assertNull(
                            withTimeoutOrNull(250) { successful.receive() },
                            "releasing a savepoint must not invalidate before the outer commit",
                        )
                    }
                    successful.receive()
                    assertNull(withTimeoutOrNull(250) { failed.receive() }, "failed savepoint polluted the parent")
                    assertNull(withTimeoutOrNull(250) { successful.receive() }, "one invalidation per commit")
                    assertEquals(listOf("from-savepoint"), db.form(QTable).selectAll().toList().map { it[QTable.name] })
                    assertEquals(0L, db.form(OtherTable).selectAll().count())
                } finally {
                    successful.cancel()
                    failed.cancel()
                }
            }
        }

    @Test
    fun testCancellationDiscardsSuccessfulNestedInvalidations() =
        runOnEachObservedDatabase(QTable) { db ->
            withTimeout(5_000) {
                val invalidations = db.observe(QTable) { Unit }.produceIn(this)
                try {
                    invalidations.receive()
                    val nestedDone = CompletableDeferred<Unit>()
                    val writer = launch {
                        db.transaction {
                            db.transaction {
                                db.insert(QTable) {
                                    this[QTable.name] = "cancelled"
                                    this[QTable.score] = 1
                                }
                            }
                            nestedDone.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    nestedDone.await()
                    writer.cancelAndJoin()
                    assertNull(
                        withTimeoutOrNull(250) { invalidations.receive() },
                        "cancelling the outer transaction must discard successful nested invalidations",
                    )
                    assertEquals(0L, db.form(QTable).selectAll().count())
                    db.transaction {
                        insert(QTable) {
                            this[QTable.name] = "committed"
                            this[QTable.score] = 2
                        }
                    }
                    invalidations.receive()
                    assertEquals(listOf("committed"), db.form(QTable).selectAll().toList().map { it[QTable.name] })
                } finally {
                    invalidations.cancel()
                }
            }
        }

    @Test
    fun testCallbackCanReadDatabase() = runOnEachObservedDatabase(QTable) { db ->
        withTimeout(5_000) {
            val flow = db.observe(QTable) { reader -> reader.form(QTable).selectAll().toList() }
            val subscribed = CompletableDeferred<Unit>()
            val emits = async {
                withTimeoutOrNull(2000) {
                    flow.onEach { if (!subscribed.isCompleted) subscribed.complete(Unit) }
                        .take(2)
                        .toList()
                }
            }
            subscribed.await()
            db.transaction {
                insert(QTable) {
                    this[QTable.name] = "x"
                    this[QTable.score] = 1
                }
                insert(QTable) {
                    this[QTable.name] = "y"
                    this[QTable.score] = 2
                }
            }
            val result = emits.await()
            assertNotNull(result)
            assertEquals(2, result.size)
            assertEquals(2, result.last().size)
        }
    }

    @Test
    fun testCallbackCanReadAfterInsert() = runOnEachObservedDatabase(QTable) { db ->
        withTimeout(5_000) {
            val flow = db.form(QTable).selectAll().observe { it.toList() }
            val subscribed = CompletableDeferred<Unit>()
            val emits = async {
                withTimeoutOrNull(2000) {
                    flow.onEach { if (!subscribed.isCompleted) subscribed.complete(Unit) }
                        .take(2)
                        .toList()
                }
            }
            subscribed.await()
            db.transaction {
                insert(QTable) {
                    this[QTable.name] = "row1"
                    this[QTable.score] = 1
                }
            }
            val result = emits.await()
            assertNotNull(result)
            assertEquals(2, result.size)
            assertEquals(1, result.last().size)
            assertEquals("row1", result.last()[0][QTable.name])
        }
    }
}
