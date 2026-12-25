package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.blob
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PostgreSQL 路径的端到端行为：模式 DDL、行数据的往返、通过
 * `INSERT … RETURNING` 生成的 id，以及受影响行数。
 *
 * End-to-end behaviour of the PostgreSQL path: schema DDL, row round trips,
 * generated ids through `INSERT … RETURNING`, and affected-row counts.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresCrudTest {

    private object Item : Table("t_pg_item") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val note = varchar("note").nullable()
        val payload = blob("payload").nullable()
        val qty = int("qty").notNull()
        val active = boolean("active").notNull()
        val meta = jsonb("meta").nullable()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            db.createTable(Item)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};") }
            db.close()
        }
    }

    @Test
    fun verifyOnlyAndOffRespectPersistedSchema() = runBlocking {
        fun verify(target: Int) = PostgresEnv.open {
            schemaManagement = SchemaManagement.VERIFY_ONLY
            version = target
            validationTables = listOf(Item)
            onCreate { error("VerifyOnly must skip onCreate") }
        }
        verify(1).shutdown()
        val message = assertFailsWith<IllegalStateException> { verify(2).shutdown() }.message.orEmpty()
        assertTrue("at schema version v1" in message && "expects v2" in message, message)

        val off = PostgresEnv.open {
            schemaManagement = SchemaManagement.OFF
            version = 2
            validationTables = listOf(object : Table(Item.tableName) { val missing = long("missing_column") })
            onCreate { error("Off must skip onCreate") }
        }
        try {
            assertEquals(1L, off.fetch("SELECT value FROM storm_meta WHERE key = 'schema_version';").first().value(0))
        } finally {
            off.shutdown()
        }
    }

    @Test
    fun insertReturnsGeneratedIdThroughReturning() = runBlocking {
        val id = db.insert(Item) {
            this[Item.name] = "first"
            this[Item.qty] = 3
            this[Item.active] = true
        }

        assertTrue(assertNotNull(id) > 0, "insert() must return the generated id, got $id")

        val row = db.form(Item).selectAll().where { Item.id eq id }.firstOrNull()
        assertNotNull(row)
        assertEquals("first", row[Item.name])
        assertEquals(3, row[Item.qty])
    }

    @Test
    fun nullableAndBinaryColumnsRoundTrip() = runBlocking {
        db.insert(Item) {
            this[Item.name] = "with-blob"
            this[Item.note] = null
            this[Item.payload] = byteArrayOf(1, 2, 3)
            this[Item.qty] = 1
            this[Item.active] = false
        }

        val row = db.form(Item).selectAll().where { Item.name eq "with-blob" }.firstOrNull()
        assertNotNull(row)
        assertNull(row.getOrNull(Item.note))
        val payload = row[Item.payload]
        assertNotNull(payload)
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(payload))
    }

    @Test
    fun booleanColumnRoundTripsAsRealBoolean() = runBlocking {
        db.insert(Item) {
            this[Item.name] = "on"
            this[Item.qty] = 1
            this[Item.active] = true
        }
        db.insert(Item) {
            this[Item.name] = "off"
            this[Item.qty] = 2
            this[Item.active] = false
        }

        // 该列确实是 PostgreSQL 的 BOOLEAN，而不是整数标志位。
        // The column really is a PostgreSQL BOOLEAN, not an integer flag.
        val columnType = db.rawQuery(
            "SELECT data_type FROM information_schema.columns " +
                "WHERE table_name = '${Item.tableName}' AND column_name = 'active';"
        ).first().values.values.first()
        assertEquals("boolean", columnType)

        assertEquals(true, db.form(Item).selectAll().where { Item.name eq "on" }.first()?.get(Item.active))
        assertEquals(false, db.form(Item).selectAll().where { Item.name eq "off" }.first()?.get(Item.active))

        // 谓词同样能绑定 Kotlin 的 Boolean。
        // Predicates bind a Kotlin Boolean as well.
        assertEquals(1L, db.form(Item).selectAll().where { Item.active eq true }.count())
        assertEquals(1L, db.form(Item).selectAll().where { Item.active eq false }.count())
    }

    @Test
    fun jsonbColumnRoundTripsThroughCast() = runBlocking {
        db.insert(Item) {
            this[Item.name] = "with-json"
            this[Item.qty] = 1
            this[Item.active] = true
            this[Item.meta] = """{"kind":"album","count":2}"""
        }

        // 普通的 String 参数之所以能写入 JSONB 列，是因为 Storm 替它做了类型转换。
        // A plain String parameter reaches a JSONB column because Storm casts it.
        val columnType = db.rawQuery(
            "SELECT data_type FROM information_schema.columns " +
                "WHERE table_name = '${Item.tableName}' AND column_name = 'meta';"
        ).first().values.values.first()
        assertEquals("jsonb", columnType)

        val row = db.form(Item).selectAll().where { Item.name eq "with-json" }.first()
        val meta = row.getOrNull(Item.meta)
        assertNotNull(meta)
        assertTrue(meta.contains("\"kind\""), meta)
        assertTrue(meta.contains("album"), meta)

        // 更新走的是同一条类型转换路径。
        // Updates go through the same cast path.
        db.update(Item).set {
            this[Item.meta] = """{"kind":"single"}"""
        }.where { Item.name eq "with-json" }.execute()

        val updated = db.form(Item).selectAll().where { Item.name eq "with-json" }.first()
        assertTrue(updated.getOrNull(Item.meta)!!.contains("single"))
    }

    @Test
    fun updateAndDeleteReportAffectedRows() = runBlocking {
        db.insert(Item) {
            this[Item.name] = "target"
            this[Item.qty] = 1
            this[Item.active] = true
        }

        val updated = db.update(Item).set {
            this[Item.qty] = 9
        }.where { Item.name eq "target" }.execute()
        assertEquals(1L, updated)

        val row = db.form(Item).selectAll().where { Item.name eq "target" }.firstOrNull()
        assertEquals(9, row?.get(Item.qty))

        val deleted = db.delete(Item).where { Item.name eq "target" }.execute()
        assertEquals(1L, deleted)
        assertEquals(0L, db.form(Item).selectAll().count())
    }

    @Test
    fun aggregateAndOrderingWork() = runBlocking {
        repeat(3) { index ->
            db.insert(Item) {
                this[Item.name] = "row-$index"
                this[Item.qty] = index
                this[Item.active] = index % 2 == 0
            }
        }

        assertEquals(3L, db.form(Item).selectAll().count())
        assertEquals(3L, db.form(Item).selectAll().sum(Item.qty).toLong())

        val names = db.form(Item).selectAll()
            .orderBy(Item.name, com.zxhhyj.storm.dsl.SortOrder.DESC)
            .toList()
            .map { it[Item.name] }
        assertEquals(listOf("row-2", "row-1", "row-0"), names)
    }
}
