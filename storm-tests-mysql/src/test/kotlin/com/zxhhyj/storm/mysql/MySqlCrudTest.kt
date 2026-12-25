package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.crud.upsert
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.planSchemaUpdate
import com.zxhhyj.storm.database.validateSchema
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.timestamp
import com.zxhhyj.storm.schema.uuid
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * 在真实兼容 MySQL 的服务器（MariaDB 11）上跑整套 DSL。
 *
 * The whole DSL against a real MySQL-compatible server (MariaDB 11).
 */
@OptIn(ExperimentalStormApi::class)
class MySqlCrudTest {

    private object Doc : Table("t_my_doc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val active = boolean("active").notNull()
        val uid = uuid("uid").notNull()
        val at = timestamp("at").nullable()
        val price = decimal("price").nullable()
        val meta = jsonb("meta").nullable()
    }

    @Before
    fun setUp() {
        MySqlEnv.assumeAvailable()
        runBlocking {
            val db = MySqlEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};")
            db.createTable(Doc)
            db.close()
        }
    }

    @Test
    fun verifyOnlyAndOffRespectPersistedSchema() = runBlocking {
        fun verify(target: Int) = MySqlEnv.open {
            schemaManagement = SchemaManagement.VERIFY_ONLY
            version = target
            validationTables = listOf(Doc)
            onCreate { error("VerifyOnly must skip onCreate") }
        }
        verify(1).shutdown()
        val message = assertFailsWith<IllegalStateException> { verify(2).shutdown() }.message.orEmpty()
        assertTrue("at schema version v1" in message && "expects v2" in message, message)

        val off = MySqlEnv.open {
            schemaManagement = SchemaManagement.OFF
            version = 2
            validationTables = listOf(object : Table(Doc.tableName) { val missing = long("missing_column") })
            onCreate { error("Off must skip onCreate") }
        }
        try {
            assertEquals(1L, off.fetch("SELECT `value` FROM `storm_meta` WHERE `key` = 'schema_version';").first().value(0))
        } finally {
            off.shutdown()
        }
    }

    @Test
    fun crudRoundTrip() = runBlocking {
        val db = MySqlEnv.open()
        try {
            val uid = Uuid.random()
            val id = db.insert(Doc) {
                this[Doc.name] = "first"
                this[Doc.active] = true
                this[Doc.uid] = uid
                this[Doc.meta] = """{"k":1}"""
            }
            assertNotNull(id)

            val row = db.form(Doc).selectAll().firstOrNull()
            assertEquals(id, row!![Doc.id])
            assertEquals("first", row[Doc.name])
            assertEquals(true, row[Doc.active])
            assertEquals(uid, row[Doc.uid])
            assertEquals("""{"k":1}""", row[Doc.meta])

            db.update(Doc).set { this[Doc.active] = false }.where { Doc.id eq id }.execute()
            assertEquals(false, db.form(Doc).selectAll().first()!![Doc.active])

            db.delete(Doc).where { Doc.id eq id }.execute()
            assertNull(db.form(Doc).selectAll().firstOrNull())
        } finally {
            db.close()
        }
    }

    @Test
    fun timestampRoundTrips() = runBlocking {
        val db = MySqlEnv.open()
        try {
            val at = Instant.parse("2026-12-01T10:15:30.123456Z")
            db.insert(Doc) {
                this[Doc.name] = "ts"
                this[Doc.active] = true
                this[Doc.uid] = Uuid.random()
                this[Doc.at] = at
                this[Doc.meta] = null
            }

            assertEquals(at, db.form(Doc).selectAll().first()!![Doc.at])
        } finally {
            db.close()
        }
    }

    @Test
    fun duplicateKeyIsClassified() = runBlocking {
        val db = MySqlEnv.open()
        try {
            val uid = Uuid.random()
            db.insert(Doc) {
                this[Doc.name] = "a"
                this[Doc.active] = true
                this[Doc.uid] = uid
                this[Doc.meta] = null
            }

            // 插入第二行使用相同的 uuid：MySQL 在 SQLSTATE 23000 下报 1062。
            // A second row with the same uuid: MySQL reports 1062 under SQLSTATE 23000.
            db.execSQL(
                "CREATE UNIQUE INDEX ux_my_doc_uid ON ${Doc.tableName} (uid);"
            )
            kotlin.test.assertFailsWith<com.zxhhyj.storm.error.UniqueConstraintViolation> {
                db.insert(Doc) {
                    this[Doc.name] = "b"
                    this[Doc.active] = true
                    this[Doc.uid] = uid
                    this[Doc.meta] = null
                }
            }
            Unit
        } finally {
            db.close()
        }
    }

    @Test
    fun upsertUsesOnDuplicateKeyUpdate() = runBlocking {
        val db = MySqlEnv.open()
        try {
            val uid = Uuid.random()
            db.insert(Doc) {
                this[Doc.name] = "before"
                this[Doc.active] = true
                this[Doc.uid] = uid
                this[Doc.at] = null
                this[Doc.meta] = null
            }

            // MySQL 没有 ON CONFLICT；方言会渲染成 ON DUPLICATE KEY UPDATE，
            // 任意唯一键都会触发它（冲突目标被忽略）。
            // MySQL has no ON CONFLICT; the dialect renders ON DUPLICATE KEY UPDATE,
            // and any unique key triggers it (the conflict target is ignored).
            db.execSQL("CREATE UNIQUE INDEX ux_my_doc_upsert_uid ON ${Doc.tableName} (uid);")
            db.upsert(Doc)
                .set {
                    this[Doc.uid] = uid
                    this[Doc.name] = "after"
                    this[Doc.active] = false
                }
                .onConflict(Doc.uid)
                .execute()

            assertEquals("after", db.form(Doc).selectAll().first()!![Doc.name])
        } finally {
            db.close()
        }
    }

    @Test
    fun decimalRoundTripsExactly() = runBlocking {
        val db = MySqlEnv.open()
        try {
            val price = Decimal.parse("123456.789012")
            db.insert(Doc) {
                this[Doc.name] = "money"
                this[Doc.active] = true
                this[Doc.uid] = Uuid.random()
                this[Doc.at] = null
                this[Doc.meta] = null
                this[Doc.price] = price
            }

            assertEquals(price, db.form(Doc).selectAll().first()!![Doc.price])
        } finally {
            db.close()
        }
    }

    @Test
    fun alignedSchemaPlansNothing() = runBlocking {
        val db = MySqlEnv.open()
        try {
            db.validateSchema(Doc)
            val plan = db.planSchemaUpdate(Doc)
            assertTrue(plan.isEmpty, "expected no schema drift, got $plan")
        } finally {
            db.close()
        }
    }
}
