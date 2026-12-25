package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.plugin.observe.Observe
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalStormApi::class)
class MySqlAggregateQueryTest {
    private class Entry(name: String) : Table(name) {
        val id = long("id").primaryKey()
        val bucket = varchar("bucket")
        val score = int("score")
        val note = varchar("note").nullable()
    }

    private class Link(name: String) : Table(name) {
        val id = long("id").primaryKey()
        val score = int("score")
    }

    private object Projected : Table("aggregate_cte_rows") {
        val score = int("score")
        val note = varchar("note").nullable()
    }

    @Test
    fun aggregatesUseCurrentQueryRowsOnMariaDb() = runBlocking {
        MySqlEnv.assumeAvailable()
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val entry = Entry("t_my_agg_$suffix")
        val link = Link("t_my_link_$suffix")
        val db = MySqlEnv.open()
        try {
            db.createTable(entry)
            db.createTable(link)
            listOf(10, 10, 20, 30).forEachIndexed { i, score ->
                db.insert(entry) {
                    this[entry.id] = i.toLong() + 1
                    this[entry.bucket] = if (i < 2) "a" else "b"
                    this[entry.score] = score
                    this[entry.note] = if (i < 2) "one" else null
                }
                db.insert(link) {
                    this[link.id] = i.toLong() + 1
                    this[link.score] = (i + 1) * 100
                }
            }
            val distinct = db.form(entry).select(entry.score, distinct = true)
            assertEquals(3L, distinct.count())
            assertEquals(60.0, distinct.sum(entry.score))
            assertEquals(20.0, distinct.avg(entry.score))
            assertEquals(10, distinct.min(entry.score))
            assertEquals(30, distinct.max(entry.score))
            assertEquals(2L, db.form(entry).select(entry.bucket).groupBy(entry.bucket).count())

            val joined = db.form(entry).select(entry.score, link.score).innerJoin(link) { entry.id eq link.id }
            assertEquals(4L, joined.count())
            assertEquals(1000.0, joined.sum(link.score))
            val offsetOnly = db.form(entry).select(entry.id).innerJoin(link) { entry.id eq link.id }
                .orderBy(entry.id).offset(1)
            assertEquals(3L, offsetOnly.count())
            assertEquals(900.0, offsetOnly.sum(link.score))

            fun a() = db.form(entry).select(entry.score).where { entry.bucket eq "a" }
            fun b() = db.form(entry).select(entry.score).where { entry.bucket eq "b" }
            val compound = a().unionAll(b()).orderBy(entry.score, SortOrder.DESC).offset(1)
            assertEquals(listOf(20, 10, 10), compound.toList().map { it[entry.score] })
            assertEquals(3L, compound.count())
            assertEquals(40.0, compound.sum(entry.score))
            assertEquals(3L, a().union(b()).count())
            assertEquals(50.0, a().unionAll(b().orderBy(entry.score, SortOrder.DESC).limit(1)).sum(entry.score))

            val cte = db.form(Projected).selectAll().withCte(
                Projected.tableName,
                db.form(entry).select(entry.score, entry.note).where { entry.bucket eq "a" },
            )
            assertEquals(2L, cte.count())
            assertEquals(20.0, cte.sum(Projected.score))
            val separator = "'\\雪|"
            assertEquals("one${separator}one", cte.groupConcat(Projected.note, separator))
            assertEquals("oneone", cte.groupConcat(Projected.note, ""))
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${link.tableName}, ${entry.tableName};")
            } finally {
                db.shutdown()
            }
        }
    }

    @Test
    fun localObserveFailsBeforeExecutingQueries() = runBlocking {
        val statements = mutableListOf<String>()
        val driver = object : StormDriver {
            override val dialect = MySqlDialect
            override val ioContext = EmptyCoroutineContext
            override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> {
                statements += sql
                return emptyFlow()
            }
            override suspend fun execute(sql: String, args: List<Any?>): Long {
                statements += sql
                return 0L
            }
            override suspend fun <T> transaction(immediate: Boolean, block: suspend () -> T): T = block()
            override suspend fun <T> migrationTransaction(block: suspend () -> T): T = block()
            override suspend fun <T> savepoint(name: String, block: suspend () -> T): T = block()
            override fun close() = Unit
        }
        StormClient(driver) { install(Observe) }.use { client ->
            val db = client.open()
            statements.clear()
            val entry = Entry("unused")
            val query = db.form(entry).selectAll()

            fun assertRejected(block: () -> Unit) {
                val failure = assertFailsWith<IllegalStateException>(block = block)
                assertContains(failure.message.orEmpty(), "local observe")
            }
            assertRejected { query.observe() }
            assertRejected { query.observe { it.count() } }
            assertRejected { db.observe(entry) { database -> database.form(entry).selectAll().count() } }
            assertEquals(emptyList(), statements)
        }
    }
}
