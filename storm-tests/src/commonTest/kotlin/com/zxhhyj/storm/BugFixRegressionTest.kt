@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.deleteAll
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.driver.sqlite.disableCaseSensitiveLike
import com.zxhhyj.storm.driver.sqlite.enableCaseSensitiveLike
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(ExperimentalStormApi::class)
class BugFixRegressionTest : MultiDriverTest() {

    private object BugTable : Table("t_bugfix") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val score = int("score")
        val note = varchar("note").nullable()
    }

    private fun TestDriver.openBugDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(BugTable createTable IfNotExists)
    })

    @Test
    fun bug1_firstOrNullReturnsNull() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        val result = db.transaction {
            db.form(BugTable).selectAll().where { BugTable.name eq "no-such-row" }.firstOrNull()
        }
        assertEquals(null, result)
        db.close()
    }

    @Test
    fun bug2_whereClauseAppliesToQuery() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 1L
                this[BugTable.name] = "first"
                this[BugTable.score] = 1
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 2L
                this[BugTable.name] = "second"
                this[BugTable.score] = 2
                this[BugTable.note] = null
            }
        }

        val firstResult = db.transaction {
            db.form(BugTable).selectAll().where { BugTable.name eq "first" }.firstOrNull()
        }
        assertNotNull(firstResult)
        assertEquals("first", firstResult[BugTable.name])

        val secondResult = db.transaction {
            db.form(BugTable).selectAll().where { BugTable.name eq "second" }.firstOrNull()
        }
        assertNotNull(secondResult)
        assertEquals("second", secondResult[BugTable.name])

        val compound = db.transaction {
            db.form(BugTable).selectAll()
                .where { (BugTable.name eq "first") and (BugTable.score eq 1) }
                .firstOrNull()
        }
        assertNotNull(compound)
        assertEquals("first", compound[BugTable.name])

        val qb = db.form(BugTable).selectAll()
        qb.where { BugTable.name eq "first" }
        assertFailsWith<IllegalStateException> {
            qb.where { BugTable.score eq 1 }
        }
        db.close()
    }

    @Test
    fun bug3_aggregateRespectsLimitOffset() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 1L
                this[BugTable.name] = "a"
                this[BugTable.score] = 10
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 2L
                this[BugTable.name] = "b"
                this[BugTable.score] = 20
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 3L
                this[BugTable.name] = "c"
                this[BugTable.score] = 30
                this[BugTable.note] = null
            }
        }
        val sum = db.transaction {
            db.form(BugTable).selectAll().orderBy(BugTable.id, SortOrder.ASC)
                .limit(2).offset(1).sum(BugTable.score)
        }
        assertEquals(50.0, sum, 0.001, "sum of rows 2-3 should be 50")
        db.close()
    }

    @Test
    fun bug4_distinctOnEmptyTableReturnsEmpty() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        val rows = db.transaction {
            db.form(BugTable).select(BugTable.name, distinct = true).toList()
        }
        assertTrue(rows.isEmpty())
        db.close()
    }

    @Test
    fun bug5_aggregateLimit() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 1L
                this[BugTable.name] = "a"
                this[BugTable.score] = 10
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 2L
                this[BugTable.name] = "b"
                this[BugTable.score] = 20
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 3L
                this[BugTable.name] = "c"
                this[BugTable.score] = 30
                this[BugTable.note] = null
            }
        }
        val sumWithLimit = db.transaction {
            db.form(BugTable).selectAll().orderBy(BugTable.id, SortOrder.ASC)
                .limit(2).sum(BugTable.score)
        }
        assertEquals(30.0, sumWithLimit, 0.001, "sum of first 2 rows = 30")
        db.close()
    }

    @Test
    fun bug6_updateEmptyTableDoesNotThrow() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        val updated = db.transaction {
            db.update(BugTable)
                .set { this[BugTable.score] = 99 }
                .where { BugTable.name eq "ghost" }
                .execute()
        }
        assertEquals(0, updated)
        db.close()
    }

    @Test
    fun bug8_deleteAllIsFullyObservable() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 1L
                this[BugTable.name] = "a"
                this[BugTable.score] = 1
                this[BugTable.note] = null
            }
            insert(BugTable) {
                this[BugTable.id] = 2L
                this[BugTable.name] = "b"
                this[BugTable.score] = 2
                this[BugTable.note] = null
            }
        }
        db.transaction { db.deleteAll(BugTable) }
        val rows = db.transaction {
            db.form(BugTable).selectAll().toList()
        }
        assertTrue(rows.isEmpty(), "deleteAll should leave the table empty")
        db.close()
    }

    @Test
    fun bug10_counterConsistencyAcrossTransactionLifecycle() = runOnEachDriver { driver ->
        val db = driver.openBugDb()

        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        assertFailsWith<IllegalStateException> {
            db.transaction {
                db.enableCaseSensitiveLike()
            }
        }

        assertFailsWith<IllegalStateException> {
            db.transaction {
                db.enableCaseSensitiveLike()
                error("force rollback")
            }
        }
        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        repeat(5) {
            db.transaction { }
        }
        db.enableCaseSensitiveLike()

        db.close()
    }

    @Test
    fun bug11_failedTransactionLeavesCleanState() = runOnEachDriver { driver ->
        val db = driver.openBugDb()

        assertFailsWith<IllegalStateException> {
            db.transaction {
                insert(BugTable) {
                    this[BugTable.id] = 300L
                    this[BugTable.name] = "will-be-rolled-back"
                    this[BugTable.score] = 0
                    this[BugTable.note] = null
                }
                error("domain validation failure")
            }
        }
        var count = db.prepare("SELECT COUNT(*) FROM ${BugTable.tableName};").use {
            assertTrue(it.step())
            it.getLong(0)
        }
        assertEquals(0L, count, "Rolled-back INSERT must not be visible")

        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 301L
                this[BugTable.name] = "post-recovery"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }
        }
        count = db.prepare("SELECT COUNT(*) FROM ${BugTable.tableName};").use {
            assertTrue(it.step())
            it.getLong(0)
        }
        assertEquals(1L, count, "Post-recovery INSERT must be committed")

        db.close()
    }

    @Test
    fun bug12_caseSensitiveLikeRejectsInTransaction() = runOnEachDriver { driver ->
        val db = driver.openBugDb()

        try {
            db.transaction {
                db.enableCaseSensitiveLike()
            }
            fail(
                "BUG #12(a): enableCaseSensitiveLike() inside db.transaction " +
                        "must throw IllegalStateException but completed normally."
            )
        } catch (_: IllegalStateException) {

        } catch (t: Throwable) {
            fail("BUG #12(a): wrong exception type: ${t::class.simpleName}: $t")
        }

        try {
            db.transaction {
                db.enableCaseSensitiveLike()
                error("unreachable �?pragma check should have thrown first")
            }
            fail(
                "BUG #12(b): inner db.transaction should have thrown " +
                        "IllegalStateException but completed normally."
            )
        } catch (_: IllegalStateException) {

        }

        try {
            db.transaction {
                db.enableCaseSensitiveLike()
            }
            fail(
                "BUG #12(c): enableCaseSensitiveLike() inside empty db.transaction " +
                        "must throw IllegalStateException but completed normally."
            )
        } catch (_: IllegalStateException) {

        }

        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        db.close()
    }

    @Test
    fun bug13_nestedTransactionsUseSavepoints() = runOnEachDriver { driver ->
        val db = driver.openBugDb()

        db.transaction {
            assertEquals(0, depth, "outermost scope must report depth=0")
            assertEquals("", savepointName, "outermost scope must have empty savepointName")
            insert(BugTable) {
                this[BugTable.id] = 400L
                this[BugTable.name] = "outer-keeps-me"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }
            try {
                db.transaction {
                    assertEquals(1, depth, "first nested scope must report depth=1")
                    assertEquals("storm_sp_1", savepointName, "first nested scope uses storm_sp_1")
                    insert(BugTable) {
                        this[BugTable.id] = 401L
                        this[BugTable.name] = "inner-rolls-back"
                        this[BugTable.score] = 0
                        this[BugTable.note] = null
                    }
                    error("inner block fails")
                }
                fail("Inner db.transaction should have thrown but completed normally.")
            } catch (_: IllegalStateException) {

            }
        }
        var rows = db.transaction {
            db.form(BugTable).selectAll().toList()
        }
        assertEquals(1, rows.size, "Only the outer INSERT should survive the inner rollback")
        assertEquals("outer-keeps-me", rows[0][BugTable.name])
        db.transaction { db.deleteAll(BugTable) }

        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 500L
                this[BugTable.name] = "outer"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }
            db.transaction {
                assertEquals(1, depth, "inner scope depth=1")
                insert(BugTable) {
                    this[BugTable.id] = 501L
                    this[BugTable.name] = "inner"
                    this[BugTable.score] = 0
                    this[BugTable.note] = null
                }
            }

            assertEquals(0, depth, "after inner returns, outer scope depth=0 again")
        }
        rows = db.transaction {
            db.form(BugTable).selectAll().toList()
        }
        assertEquals(2, rows.size, "Both outer and inner rows must commit")
        val names = rows.map { it[BugTable.name] }.toSet()
        assertEquals(setOf("outer", "inner"), names)
        db.transaction { db.deleteAll(BugTable) }

        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 600L
                this[BugTable.name] = "level0"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }
            db.transaction {
                assertEquals(1, depth)
                assertEquals("storm_sp_1", savepointName)
                insert(BugTable) {
                    this[BugTable.id] = 601L
                    this[BugTable.name] = "level1"
                    this[BugTable.score] = 0
                    this[BugTable.note] = null
                }
                try {
                    db.transaction {
                        assertEquals(2, depth)
                        assertEquals("storm_sp_2", savepointName)
                        insert(BugTable) {
                            this[BugTable.id] = 602L
                            this[BugTable.name] = "level2-rolls-back"
                            this[BugTable.score] = 0
                            this[BugTable.note] = null
                        }
                        error("level2 fails")
                    }
                    fail("Level-2 db.transaction should have thrown but completed normally.")
                } catch (_: IllegalStateException) {

                }
            }
        }
        rows = db.transaction {
            db.form(BugTable).selectAll().toList()
        }
        assertEquals(
            setOf("level0", "level1"),
            rows.map { it[BugTable.name] }.toSet(),
            "Level-2 rollback must not touch level-0 / level-1 writes",
        )
        db.transaction { db.deleteAll(BugTable) }

        db.close()
    }

    @Test
    fun bug14_innerRollbackLeavesOuterTransactionAlive() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        db.transaction {
            insert(BugTable) {
                this[BugTable.id] = 700L
                this[BugTable.name] = "outer-pre-failure"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }

            assertFailsWith<IllegalStateException> {
                db.transaction {
                    insert(BugTable) {
                        this[BugTable.id] = 701L
                        this[BugTable.name] = "thrown-away-1"
                        this[BugTable.score] = 0
                        this[BugTable.note] = null
                    }
                    error("inner-1 fails")
                }
            }

            db.transaction {
                insert(BugTable) {
                    this[BugTable.id] = 702L
                    this[BugTable.name] = "inner-2-keeps"
                    this[BugTable.score] = 0
                    this[BugTable.note] = null
                }
            }

            insert(BugTable) {
                this[BugTable.id] = 703L
                this[BugTable.name] = "outer-post-failure"
                this[BugTable.score] = 0
                this[BugTable.note] = null
            }
        }
        val rows = db.transaction {
            db.form(BugTable).selectAll().toList()
        }
        assertEquals(
            setOf("outer-pre-failure", "inner-2-keeps", "outer-post-failure"),
            rows.map { it[BugTable.name] }.toSet(),
            "Only inner-1's row should be gone; outer + inner-2 must persist",
        )

        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        db.close()
    }

    @Test
    fun bug15_caseSensitiveLikeRejectsInNestedTransaction() = runOnEachDriver { driver ->
        val db = driver.openBugDb()
        try {
            db.transaction {
                db.transaction {
                    db.enableCaseSensitiveLike()
                }
                fail(
                    "BUG #15(a): enableCaseSensitiveLike() inside a nested " +
                            "db.transaction must throw IllegalStateException but completed normally."
                )
            }
        } catch (_: IllegalStateException) {

        } catch (t: Throwable) {
            fail("BUG #15(a): wrong exception type: ${t::class.simpleName}: $t")
        }

        try {
            db.transaction {
                db.transaction {
                    db.transaction {
                        db.enableCaseSensitiveLike()
                    }
                }
            }
            fail(
                "BUG #15(b): enableCaseSensitiveLike() at depth=2 must throw " +
                        "but completed normally."
            )
        } catch (_: IllegalStateException) {

        }

        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()

        db.close()
    }
}
