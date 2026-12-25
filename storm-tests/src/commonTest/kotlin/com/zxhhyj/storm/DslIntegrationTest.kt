@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.deleteAll
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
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
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class DslIntegrationTest : MultiDriverTest() {

    private object DslTable : Table("t_dsl") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val category = varchar("category")
        val score = int("score")
        val refId = long("ref_id")
    }

    private object JoinRefTable : Table("t_join_ref") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val category = varchar("category")
        val score = int("score")
        val refId = long("ref_id")
    }

    private fun TestDriver.openDslDb() = openDb(
        version = 1,
        onDatabaseCreate = {
            execSQL(DslTable createTable IfNotExists)
            execSQL(JoinRefTable createTable IfNotExists)
        }
    )

    @Test
    fun testSelectDistinct() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "y"
                this[DslTable.score] = 3
                this[DslTable.refId] = 0
            }
        }
        val distinct = database.transaction {
            database.form(DslTable).select(DslTable.category, distinct = true)
                .toList().map { it[DslTable.category] }.sorted()
        }
        assertEquals(listOf("x", "y"), distinct)
        database.close()
    }

    @Test
    fun testCrossJoin() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction {
            database.deleteAll(DslTable)
            database.deleteAll(JoinRefTable)
        }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 10
            }
            database.insert(JoinRefTable) {
                this[JoinRefTable.id] = 2
                this[JoinRefTable.name] = "b"
                this[JoinRefTable.category] = "y"
                this[JoinRefTable.score] = 2
                this[JoinRefTable.refId] = 20
            }
        }
        val count = database.transaction {
            database.form(DslTable).crossJoin(JoinRefTable).count()
        }
        assertEquals(1L, count, "CROSS JOIN of 1x1 = 1")
        database.close()
    }

    @Test
    fun testDeleteAll() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
        }
        val deleted = database.transaction { database.deleteAll(DslTable) }
        assertTrue(deleted >= 2, "deleteAll should return affected count >= 2")
        val count = database.transaction { database.form(DslTable).selectAll().count() }
        assertEquals(0L, count)
        database.close()
    }

    @Test
    fun testUpdateBuilderWithWhere() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "old"
                this[DslTable.category] = "x"
                this[DslTable.score] = 0
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "keep"
                this[DslTable.category] = "y"
                this[DslTable.score] = 0
                this[DslTable.refId] = 0
            }
        }
        val updated =
            database.update(DslTable).set { this[DslTable.name] = "new" }.where { DslTable.id eq 1 }
                .execute()
        assertTrue(updated >= 1)
        val name = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.id eq 1 }.first()[DslTable.name]
        }
        assertEquals("new", name)
        database.close()
    }

    @Test
    fun testDeleteBuilderWithWhere() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "delete_me"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "keep_me"
                this[DslTable.category] = "y"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
        }
        val deleted = database.delete(DslTable).where { DslTable.name eq "delete_me" }.execute()
        assertTrue(deleted >= 1)
        val count = database.transaction { database.form(DslTable).selectAll().count() }
        assertEquals(1L, count)
        database.close()
    }

    @Test
    fun testGroupBy() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 10
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 20
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "y"
                this[DslTable.score] = 100
                this[DslTable.refId] = 0
            }
        }
        val rows = database.transaction {
            database.form(DslTable).selectAll().groupBy(DslTable.category).toList()
        }
        assertEquals(2, rows.size, "GROUP BY category should produce 2 rows")
        database.close()
    }

    @Test
    fun testSortOrderAsc() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 3
                this[DslTable.refId] = 0
            }
        }
        val names = database.transaction {
            database.form(DslTable).selectAll().orderBy(DslTable.name, SortOrder.ASC)
                .toList().map { it[DslTable.name] }
        }
        assertEquals(listOf("a", "b", "c"), names)
        database.close()
    }

    @Test
    fun testSortOrderDesc() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 3
                this[DslTable.refId] = 0
            }
        }
        val names = database.transaction {
            database.form(DslTable).selectAll().orderBy(DslTable.name, SortOrder.DESC)
                .toList().map { it[DslTable.name] }
        }
        assertEquals(listOf("c", "b", "a"), names)
        database.close()
    }

    @Test
    fun testCountWithWhere() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 10
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 20
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 30
                this[DslTable.refId] = 0
            }
        }
        val count = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.score gt 15 }.count()
        }
        assertEquals(2L, count)
        database.close()
    }

    @Test
    fun testSumAvgMinMaxWithWhere() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 10
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 20
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 30
                this[DslTable.refId] = 0
            }
        }
        val sum = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.score gt 10 }.sum(DslTable.score)
        }
        assertEquals(50.0, sum, 0.001)
        val avg = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.score gt 10 }.avg(DslTable.score)
        }
        assertEquals(25.0, avg, 0.001)
        val min = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.score gt 10 }.min(DslTable.score)
        }
        assertEquals(20, min)
        val max = database.transaction {
            database.form(DslTable).selectAll().where { DslTable.score gt 10 }.max(DslTable.score)
        }
        assertEquals(30, max)
        database.close()
    }

    @Test
    fun testLimitOffset() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 3
                this[DslTable.refId] = 0
            }
        }
        val rows = database.transaction {
            database.form(DslTable).selectAll().orderBy(DslTable.id, SortOrder.ASC).limit(2)
                .offset(1).toList()
        }
        assertEquals(2, rows.size)
        assertEquals(2L, rows[0][DslTable.id])
        database.close()
    }

    @Test
    fun testAggregateWithLimit() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 10
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 20
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 30
                this[DslTable.refId] = 0
            }
        }
        val sumWithLimit = database.transaction {
            database.form(DslTable).selectAll()
                .orderBy(DslTable.id, SortOrder.ASC)
                .limit(2).sum(DslTable.score)
        }
        assertEquals(30.0, sumWithLimit, 0.001, "sum of first 2 rows score should be 30")
        val countWithLimit = database.transaction {
            database.form(DslTable).selectAll()
                .orderBy(DslTable.id, SortOrder.ASC)
                .limit(2).count()
        }
        assertEquals(2L, countWithLimit, "count with limit 2 should be 2")
        database.close()
    }

    @Test
    fun testAggregateWithOffset() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "a"
                this[DslTable.category] = "x"
                this[DslTable.score] = 10
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "b"
                this[DslTable.category] = "x"
                this[DslTable.score] = 20
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 3
                this[DslTable.name] = "c"
                this[DslTable.category] = "x"
                this[DslTable.score] = 30
                this[DslTable.refId] = 0
            }
        }
        val sumWithOffset = database.transaction {
            database.form(DslTable).selectAll()
                .orderBy(DslTable.id, SortOrder.ASC)
                .limit(2).offset(1).sum(DslTable.score)
        }
        assertEquals(50.0, sumWithOffset, 0.001, "sum of rows 2-3 score should be 50")
        val countWithOffset = database.transaction {
            database.form(DslTable).selectAll()
                .orderBy(DslTable.id, SortOrder.ASC)
                .limit(2).offset(1).count()
        }
        assertEquals(2L, countWithOffset, "count with limit 2 offset 1 should be 2")
        database.close()
    }

    @Test
    fun testWhereClauseAppliesToQuery() = runOnEachDriver { driver ->
        val database = driver.openDslDb()
        database.transaction { database.deleteAll(DslTable) }
        database.transaction {
            database.insert(DslTable) {
                this[DslTable.id] = 1
                this[DslTable.name] = "first"
                this[DslTable.category] = "x"
                this[DslTable.score] = 1
                this[DslTable.refId] = 0
            }
            database.insert(DslTable) {
                this[DslTable.id] = 2
                this[DslTable.name] = "second"
                this[DslTable.category] = "y"
                this[DslTable.score] = 2
                this[DslTable.refId] = 0
            }
        }
        val firstResult = database.transaction {
            database.form(DslTable).selectAll()
                .where { DslTable.name eq "first" }
                .firstOrNull()
        }
        assertEquals("first", firstResult!![DslTable.name])

        val secondResult = database.transaction {
            database.form(DslTable).selectAll()
                .where { DslTable.name eq "second" }
                .firstOrNull()
        }
        assertEquals("second", secondResult!![DslTable.name])

        val compound = database.transaction {
            database.form(DslTable).selectAll()
                .where { (DslTable.name eq "first") and (DslTable.score eq 1) }
                .firstOrNull()
        }
        assertEquals("first", compound!![DslTable.name])

        val qb = database.form(DslTable).selectAll()
        qb.where { DslTable.name eq "first" }
        assertFailsWith<IllegalStateException> {
            qb.where { DslTable.score eq 1 }
        }
        database.close()
    }
}
