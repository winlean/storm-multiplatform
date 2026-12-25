@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.connection
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.Attributes
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.InterceptingDriver
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.SqlCall
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.driver.SqlPlan
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.error.SqlFailureContext
import com.zxhhyj.storm.error.StormException
import com.zxhhyj.storm.logging.SqlLogEvent
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.single
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 日志挂在驱动边界上，因此能看到每一条语句：模式初始化、DSL 的读写以及裸 `execSQL`。
 * 事件通过 channel 传递：日志逻辑运行在驱动的 I/O 调度器上，
 * 所以用普通的可变列表会造成数据竞争。
 *
 * Logging is attached at the driver boundary, so it sees every statement:
 * schema setup, the DSL's writes and reads, and raw `execSQL`.
 *
 * Events are handed over through a channel: the logger runs on the driver's I/O
 * dispatcher, so a plain mutable list would be a data race.
 */
class SqlLoggingTest : MultiDriverTest() {

    private object Item : Table("t_log_item") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    private class Recorder {
        private val channel = Channel<SqlLogEvent>(Channel.UNLIMITED)
        val logger = com.zxhhyj.storm.logging.SqlLogger { channel.trySend(it) }

        /**
         * 取走目前为止已记录的日志；语句都已 await，因此这里是完整的。
         *
         * Drains what has been logged so far; statements are awaited, so this is complete.
         */
        fun drain(): List<SqlLogEvent> = buildList {
            while (true) {
                val next = channel.tryReceive().getOrNull() ?: break
                add(next)
            }
        }
    }

    private fun openLogged(recorder: Recorder, driver: TestDriver) =
        ReadWriteDatabase {
            connection = driver.openConnection(":memory:")
            version = 1
            logger(recorder.logger)
            onDatabaseCreate { createTable(Item, ifNotExists = true) }
            onCreate { }
            onClose { }
        }

    @Test
    fun logsWritesReadsAndFailures() = runOnEachDriver { driver ->
        val recorder = Recorder()
        val db = openLogged(recorder, driver)
        try {
            recorder.drain()

            db.insert(Item) { this[Item.name] = "a" }
            val afterInsert = recorder.drain()

            db.form(Item).selectAll().toList()
            val afterSelect = recorder.drain()

            assertFailsWith<Throwable> {
                db.execSQL("INSERT INTO t_log_missing_table VALUES (1);")
            }
            val afterFailure = recorder.drain()

            val insert = afterInsert.last { it.sql.startsWith("INSERT INTO \"t_log_item\"") }
            assertEquals(1L, insert.rowsAffected)
            assertEquals(false, insert.failed)
            assertTrue(insert.durationMillis >= 0)

            val select = afterSelect.last { it.sql.startsWith("SELECT") && it.sql.contains("t_log_item") }
            assertEquals(1L, select.rowsAffected, "a query reports the rows it streamed")
            assertEquals(false, select.failed)

            val failure = afterFailure.last { it.failed }
            assertTrue(failure.sql.contains("t_log_missing_table"), failure.sql)
        } finally {
            db.close()
        }
    }

    @Test
    fun keyRetrievalUsesOneWritePlanEvenWhenTheTransportHasNoKey() = runOnEachDriver { backend ->
        val keyless = object : Table("t_no_key") { val value = long("value") }
        for (returning in listOf(false, true)) {
            val terminal = SQLiteDriver(backend.openConnection(":memory:"))
            val reads = mutableListOf<Set<String>>()
            val transport = object : StormDriver by terminal {
                override fun fetch(sql: String, args: List<Any?>, referencedTables: Set<String>): Flow<SqlRow> {
                    reads.add(referencedTables)
                    return terminal.fetch(sql, args, referencedTables)
                }

                override val dialect = object : Dialect by SqliteDialect {
                    override fun supports(feature: SqlFeature) =
                        if (feature == SqlFeature.Returning) returning else SqliteDialect.supports(feature)
                }
                override suspend fun executeInsert(
                    sql: String, args: List<Any?>, keySource: InsertKeySource, affectedTables: Set<String>,
                ): InsertResult = super<StormDriver>.executeInsert(sql, args, keySource, affectedTables)
            }
            val writes = mutableListOf<Pair<SqlPlan, Long>>()
            val interceptor = object : SqlInterceptor {
                override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long =
                    next(call.plan).also { writes.add(call.plan to it) }
            }
            val log = Recorder()
            val db = ReadWriteDatabase {
                driver = InterceptingDriver(transport, listOf(interceptor), Attributes())
                logger(log.logger)
                onDatabaseCreate { createTable(Item); createTable(keyless) }
            }
            try {
                writes.clear()
                log.drain()
                val id = db.insert(Item) { this[Item.id] = 0L; this[Item.name] = "zero" }
                assertEquals(if (returning) 0L else null, id)
                assertEquals(null, db.insert(keyless) { this[keyless.value] = 17L })
                assertEquals(listOf(setOf(Item.tableName), setOf(keyless.tableName)), writes.map { it.first.referencedTables })
                assertEquals(returning, "RETURNING" in writes.first().first.sql)
                assertEquals(listOf(1L, 1L), writes.map { it.second })
                assertEquals(listOf(1L, 1L), log.drain().map { it.rowsAffected })
                reads.clear()
                assertEquals(1L, db.form(Item).selectAll().count())
                assertEquals(1L, db.form(keyless).selectAll().count())
                assertEquals(listOf(setOf(Item.tableName), setOf(keyless.tableName)), reads)
            } finally {
                db.shutdown()
            }
        }
    }

    private suspend fun TestDriver.withPipelinePlans(block: suspend (StormDriver, List<SqlPlan>) -> Unit) {
        val plans = mutableListOf<SqlPlan>()
        val interceptor = object : SqlInterceptor {
            override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long {
                plans += call.plan
                return next(call.plan)
            }

            override fun fetch(call: SqlCall, next: (SqlPlan) -> Flow<SqlRow>): Flow<SqlRow> {
                plans += call.plan
                return next(call.plan)
            }
        }
        val driver = InterceptingDriver(SQLiteDriver(openConnection(":memory:")), listOf(interceptor), Attributes())
        try {
            block(driver, plans)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun plansTrackTransactionsMigrationsAndSavepoints() = runOnEachDriver { backend ->
        backend.withPipelinePlans { driver, plans ->
            driver.execute("CREATE TABLE items(value INTEGER)")
            val update = "UPDATE items SET value = value + 1"
            val insert = "INSERT INTO items VALUES (1)"
            val select = "SELECT count(*) FROM items"
            suspend fun checkPlans(expected: Boolean) {
                val start = plans.size
                driver.execute(update)
                driver.executeInsert(insert)
                driver.fetch(select).single()
                assertEquals(listOf(update, insert, select).map { it to expected }, plans.drop(start).map { it.sql to it.inTransaction })
            }

            checkPlans(false)
            driver.transaction {
                checkPlans(true)
                driver.savepoint("nested") { checkPlans(true) }
                checkPlans(true)
            }
            driver.transaction(TransactionOptions(immediate = false)) { checkPlans(true) }
            driver.migrationTransaction { checkPlans(true) }
            driver.savepoint("standalone") { checkPlans(true) }
            checkPlans(false)
        }
    }

    @Test
    fun fetchPlansUseTheCollectingTransactionAndOnlyItsDriver() = runOnEachDriver { backend ->
        backend.withPipelinePlans { driver, plans ->
            backend.withPipelinePlans { other, otherPlans ->
                val outside = driver.fetch("SELECT 1")
                val inside = driver.transaction {
                    outside.single()
                    other.execute("CREATE TABLE items(value INTEGER)")
                    other.executeInsert("INSERT INTO items VALUES (1)")
                    other.fetch("SELECT value FROM items").single()
                    driver.fetch("SELECT 2")
                }
                inside.single()
                outside.single()
                assertEquals(listOf("SELECT 1" to true, "SELECT 2" to false, "SELECT 1" to false), plans.map { it.sql to it.inTransaction })
                assertEquals(listOf(false, false, false), otherPlans.map { it.inTransaction })
            }
        }
    }

    @Test
    fun loggerFailuresCannotChangeDatabaseOutcomes() = runOnEachDriver { driver ->
        val db = ReadWriteDatabase {
            connection = driver.openConnection(":memory:")
            logger { error("logger failed") }
            onDatabaseCreate { createTable(Item) }
        }
        try {
            db.insert(Item) { this[Item.name] = "standalone" }
            db.transaction { insert(Item) { this[Item.name] = "transaction" } }
            assertEquals(2L, db.form(Item).selectAll().count())
            val failure = assertFailsWith<Throwable> {
                db.execSQL("INSERT INTO t_log_missing_table VALUES (1);")
            }
            assertFalse(failure.message.orEmpty().contains("logger failed"))
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun earlyQueryTerminationIsLoggedAndBoundValuesAreRedacted() = runOnEachDriver { driver ->
        val recorder = Recorder()
        val db = openLogged(recorder, driver)
        try {
            recorder.drain()
            db.insert(Item) { this[Item.name] = "private-value" }
            val insert = recorder.drain().single()
            assertEquals(listOf("private-value"), insert.args)
            assertFalse(insert.toString().contains("private-value"))
            val failure = StormException("database error", context = SqlFailureContext(insert.sql, insert.args))
            assertFalse(failure.toString().contains("private-value"))

            assertEquals("private-value", db.form(Item).selectAll().first()[Item.name])
            val query = recorder.drain().single()
            assertEquals(1L, query.rowsAffected)
            assertFalse(query.failed)
            assertTrue(query.cancelled)
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun schemaSetupIsLoggedToo() = runOnEachDriver { driver ->
        val recorder = Recorder()
        // 仅初始化本身就必须可观测：迁移正是在那里执行的。
        // Initialisation alone must be observable: that is where migrations run.
        openLogged(recorder, driver).close()

        val events = recorder.drain()
        assertTrue(
            events.any { it.sql.contains("storm_meta") },
            "expected the meta table statements to be logged: ${events.map { it.sql }}",
        )
        assertTrue(events.any { it.sql.contains("t_log_item") })
    }
}
