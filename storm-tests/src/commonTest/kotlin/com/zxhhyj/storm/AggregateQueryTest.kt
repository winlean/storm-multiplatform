package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AggregateQueryTest : MultiDriverTest() {
    private object Item : Table("t_aggregate_item") {
        val id = long("id").primaryKey()
        val bucket = varchar("bucket")
        val score = int("score")
        val note = varchar("note").nullable()
    }

    private object Link : Table("t_aggregate_link") {
        val id = long("id").primaryKey()
        val itemId = long("item_id")
        val score = int("score")
    }

    private object Projected : Table("aggregate_cte_rows") {
        val score = int("score")
        val note = varchar("note").nullable()
    }

    private fun TestDriver.openAggregateDb() = openDb(onDatabaseCreate = {
        createTable(Item)
        createTable(Link)
    })

    private suspend fun seed(db: ReadWriteDatabase) {
        val items = listOf(
            Triple("a", 10, "one"),
            Triple("a", 10, "one"),
            Triple("b", 20, null),
            Triple("b", 30, "two"),
            Triple("c", 40, "three"),
        )
        db.transaction {
            items.forEachIndexed { index, (bucket, score, note) ->
                insert(Item) {
                    this[Item.id] = index.toLong() + 1
                    this[Item.bucket] = bucket
                    this[Item.score] = score
                    this[Item.note] = note
                }
            }
            repeat(3) { index ->
                insert(Link) {
                    this[Link.id] = index.toLong() + 11
                    this[Link.itemId] = index.toLong() + 1
                    this[Link.score] = (index + 1) * 100
                }
            }
        }
    }

    @Test
    fun aggregatesOperateOnDistinctAndGroupedResultRows() = runOnEachDriver { driver ->
        val db = driver.openAggregateDb()
        try {
            seed(db)
            val distinct = db.form(Item).select(Item.score, distinct = true)
            assertEquals(4L, distinct.count())
            assertEquals(4L, distinct.countColumn(Item.score))
            assertEquals(100.0, distinct.sum(Item.score))
            assertEquals(25.0, distinct.avg(Item.score))
            assertEquals(10, distinct.min(Item.score))
            assertEquals(40, distinct.max(Item.score))
            assertFailsWith<IllegalStateException> { distinct.countColumn(Item.note) }

            val grouped = db.form(Item).select(Item.bucket).groupBy(Item.bucket).having { Item.bucket neq "c" }
            assertEquals(2L, grouped.count())
            assertEquals(2L, grouped.countColumn(Item.bucket))
            assertEquals(setOf("a", "b"), grouped.groupConcat(Item.bucket, "|")!!.split("|").toSet())
            assertFailsWith<IllegalStateException> { grouped.sum(Item.score) }

            val distinctNotes = db.form(Item).select(Item.note, distinct = true)
            assertEquals(4L, distinctNotes.count())
            assertEquals(3L, distinctNotes.countColumn(Item.note))
        } finally {
            db.close()
        }
    }

    @Test
    fun aggregatePreservesCteAndSeparatorParameterOrder() = runOnEachDriver { driver ->
        val db = driver.openAggregateDb()
        try {
            seed(db)
            val query = db.form(Projected).selectAll().withCte(
                Projected.tableName,
                db.form(Item).select(Item.score, Item.note).where { Item.bucket eq "a" },
            )
            val separator = "'\\雪|"
            assertEquals(2L, query.count())
            assertEquals(20.0, query.sum(Projected.score))
            assertEquals(2L, query.countColumn(Projected.note))
            assertEquals("one${separator}one", query.groupConcat(Projected.note, separator))
        } finally {
            db.close()
        }
    }

    @Test
    fun aggregateQualifiesJoinColumnsAndAllowsOrdinaryUnprojectedColumns() = runOnEachDriver { driver ->
        val db = driver.openAggregateDb()
        try {
            seed(db)
            val joined = db.form(Item).select(Item.id, Item.score, Link.score)
                .innerJoin(Link) { Item.id eq Link.itemId }
            assertEquals(3L, joined.count())
            assertEquals(40.0, joined.sum(Item.score))
            assertEquals(600.0, joined.sum(Link.score))

            val paged = db.form(Item).select(Item.id).innerJoin(Link) { Item.id eq Link.itemId }
                .orderBy(Item.id).offset(1)
            assertEquals(2L, paged.count())
            assertEquals(500.0, paged.sum(Link.score))
            assertEquals(250.0, paged.avg(Link.score))
            assertEquals(200, paged.min(Link.score))
            assertEquals(300, paged.max(Link.score))
            assertEquals(listOf(2L, 3L), paged.toList().map { it[Item.id] })

            val ambiguous = db.form(Item).select(Item.score, Link.score, distinct = true)
                .innerJoin(Link) { Item.id eq Link.itemId }
            assertEquals(3L, ambiguous.count())
            assertFailsWith<IllegalStateException> { ambiguous.sum(Link.score) }
            val linkedScore = Link.score.`as`("linked_score")
            val aliased = db.form(Item).select(Item.score, linkedScore, distinct = true)
                .innerJoin(Link) { Item.id eq Link.itemId }
            assertEquals(600.0, aliased.sum(linkedScore))
        } finally {
            db.close()
        }
    }

    @Test
    fun compoundQueriesAggregateAndPageTheirWholeResult() = runOnEachDriver { driver ->
        val db = driver.openAggregateDb()
        try {
            seed(db)
            fun a() = db.form(Item).select(Item.score).where { Item.bucket eq "a" }
            fun b() = db.form(Item).select(Item.score).where { Item.bucket eq "b" }
            val union = a().union(b())
            assertEquals(3L, union.count())
            assertEquals(60.0, union.sum(Item.score))
            assertFailsWith<IllegalStateException> { union.sum(Item.id) }
            assertFailsWith<IllegalStateException> { union.union(b()) }

            val unionAll = a().unionAll(b())
            assertEquals(4L, unionAll.count())
            assertEquals(70.0, unionAll.sum(Item.score))
            val paged = a().unionAll(b()).orderBy(Item.score, SortOrder.DESC).limit(2).offset(1)
            assertEquals(listOf(20, 10), paged.toList().map { it[Item.score] })
            assertEquals(2L, paged.count())
            assertEquals(30.0, paged.sum(Item.score))

            val rightPaged = a().unionAll(b().orderBy(Item.score, SortOrder.DESC).limit(1))
            assertEquals(3L, rightPaged.count())
            assertEquals(50.0, rightPaged.sum(Item.score))
            val nested = a().unionAll(b().except(db.form(Item).select(Item.score).where { Item.score eq 20 }))
            assertEquals(3L, nested.count())
            assertEquals(50.0, nested.sum(Item.score))
            assertEquals(1L, a().intersect(db.form(Item).select(Item.score)).count())
            assertEquals(4L, db.form(Item).selectAll().where { Item.score `in` a().union(b()) }.count())
        } finally {
            db.close()
        }
    }

    @Test
    fun aggregateProjectionUsesTheDialectToDistinguishQuotedAliases() = runBlocking {
        val upper = Item.score.`as`("Score")
        val lower = Item.id.`as`("score")
        fun query(dialect: Dialect) = AggregateValueDatabase(4L, dialect).form(Item).select(upper, lower, distinct = true)
        val renamed = object : Dialect by PostgreSqlDialect { override val name = "warehouse" }

        assertFailsWith<IllegalStateException> { query(SqliteDialect).countColumn(upper) }
        assertEquals(4L, query(renamed).countColumn(upper))
    }

    private class AggregateValueDatabase(
        private val raw: Any?,
        override val dialect: Dialect = SqliteDialect,
    ) : Database {
        override val attributes = com.zxhhyj.storm.driver.Attributes()
        override val ioContext = EmptyCoroutineContext
        override fun fetch(sql: String, args: List<Any?>) = flowOf(object : SqlRow {
            override fun columnCount() = 1
            override fun columnName(index: Int) = "aggregate"
            override fun value(index: Int) = raw
        })
        override fun close() = Unit
    }

    @Test
    fun aggregateConversionsNeverHideInvalidNonNullValues() = runBlocking {
        val invalid = AggregateValueDatabase("not-a-number").form(Item).selectAll()
        assertFailsWith<IllegalStateException> { invalid.count() }
        assertFailsWith<IllegalStateException> { invalid.sum(Item.score) }
        assertFailsWith<IllegalStateException> { invalid.avg(Item.score) }
        val wrongType = AggregateValueDatabase(byteArrayOf(1)).form(Item).selectAll()
        assertFailsWith<IllegalStateException> { wrongType.groupConcat(Item.note) }
        val nullValue = AggregateValueDatabase(null).form(Item).selectAll()
        assertFailsWith<IllegalStateException> { nullValue.count() }
        assertEquals(0.0, nullValue.sum(Item.score))
        assertEquals(0.0, nullValue.avg(Item.score))
        assertNull(nullValue.min(Item.score))
        assertNull(nullValue.max(Item.score))
        assertNull(nullValue.groupConcat(Item.note))
    }
}
