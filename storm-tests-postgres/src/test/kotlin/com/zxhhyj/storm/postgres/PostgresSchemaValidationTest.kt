package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.createTableAndIndex
import com.zxhhyj.storm.database.planSchemaUpdate
import com.zxhhyj.storm.database.validateSchema
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.index
import com.zxhhyj.storm.schema.timestamp
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 在没有 `PRAGMA table_info` 的后端上使用 `validateSchema`：它退回到
 * `information_schema.columns`，这是服务端唯一可用的漂移检查手段。
 *
 * `validateSchema` on a backend without `PRAGMA table_info`: it falls back to
 * `information_schema.columns`, which is the only drift check a server has.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresSchemaValidationTest {

    private object Doc : Table("t_pg_check_doc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val active = boolean("active").notNull()
        val meta = jsonb("meta").nullable()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};")
            db.createTable(Doc)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};") }
            db.close()
        }
    }

    @Test
    fun matchingSchemaPasses() = runBlocking {
        db.validateSchema(Doc)
    }

    @Test
    fun extraColumnIsReported() = runBlocking {
        db.execSQL("ALTER TABLE ${Doc.tableName} ADD COLUMN surprise TEXT;")

        val failure = assertFailsWith<IllegalStateException> { db.validateSchema(Doc) }
        assertTrue("extra: surprise" in failure.message!!, failure.message)
    }

    @Test
    fun missingColumnIsReported() = runBlocking {
        db.execSQL("ALTER TABLE ${Doc.tableName} DROP COLUMN meta;")

        val failure = assertFailsWith<IllegalStateException> { db.validateSchema(Doc) }
        assertTrue("missing: meta" in failure.message!!, failure.message)
    }

    @Test
    fun sameTableNameInAnotherSchemaDoesNotAffectValidation() = runBlocking {
        val otherSchema = "t_pg_check_other_schema"
        db.execSQL("CREATE SCHEMA $otherSchema;")
        try {
            db.execSQL("CREATE TABLE $otherSchema.${Doc.tableName} (surprise TEXT);")
            db.validateSchema(Doc)
            db.execSQL("DROP TABLE ${Doc.tableName};")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(Doc) }
            assertTrue("table missing" in failure.message.orEmpty())
        } finally {
            db.execSQL("DROP TABLE IF EXISTS $otherSchema.${Doc.tableName};")
            db.execSQL("DROP SCHEMA $otherSchema;")
        }
    }

    @Test
    fun searchPathResolvesFirstExistingTableRatherThanMergingSchemas() = runBlocking {
        val first = "t_pg_check_path_first"
        val second = "t_pg_check_path_second"
        val table = object : Table("t_pg_path_doc") { val id = long("id").primaryKey() }
        db.execSQL("CREATE SCHEMA $first;")
        try {
            db.execSQL("CREATE SCHEMA $second;")
            try {
                db.execSQL("CREATE TABLE $second.${table.tableName} (id BIGINT PRIMARY KEY);")
                db.transaction {
                    db.execSQL("SET LOCAL search_path TO $first, $second;")
                    db.validateSchema(table)
                    db.execSQL("CREATE TABLE $first.${table.tableName} (surprise TEXT);")
                    val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }
                    assertTrue("missing: id" in failure.message.orEmpty())
                    assertTrue("extra: surprise" in failure.message.orEmpty())
                }
            } finally {
                db.execSQL("DROP TABLE IF EXISTS $second.${table.tableName};")
                db.execSQL("DROP TABLE IF EXISTS $first.${table.tableName};")
                db.execSQL("DROP SCHEMA $second;")
            }
        } finally {
            db.execSQL("DROP SCHEMA $first;")
        }
    }

    @Test
    fun physicalTypesConstraintsAndIndexDriftAreReported() = runBlocking {
        val table = object : Table("t_pg_check_detail") {
            val a = long("a").primaryKey()
            val b = long("b").primaryKey()
            val title = varchar("title").unique()
            val total = decimal("total")
            val at = timestamp("at")
            val parent = long("parent_id").references(Doc, onDelete = ForeignKeyAction.CASCADE)
            val computed = long("computed").generatedAs("a + b", stored = true)
            val lookup = index("idx_pg_check_detail").column(a).column(b, IndexOrder.DESC)
        }
        try {
            db.createTableAndIndex(table)
            db.validateSchema(table)
            assertTrue(db.planSchemaUpdate(table).isEmpty)
            db.execSQL("DROP TABLE ${table.tableName};")
            db.execSQL("CREATE TABLE ${table.tableName} (a BIGINT, b BIGINT, title VARCHAR(30), " +
                    "total NUMERIC(18,2) NOT NULL, at TIMESTAMPTZ(3) NOT NULL, " +
                    "parent_id BIGINT NOT NULL REFERENCES ${Doc.tableName}(id), computed BIGINT NOT NULL, PRIMARY KEY (b,a));")
            db.execSQL("CREATE INDEX idx_pg_check_detail ON ${table.tableName}(b,a);")
            db.execSQL("CREATE UNIQUE INDEX idx_pg_check_unmodelled ON ${table.tableName}(parent_id);")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }.message.orEmpty()
            for (expected in listOf("primary key", "type mismatch title", "nullability title", "type mismatch total", "type mismatch at",
                "unique constraint missing on title", "generated column computed", "index idx_pg_check_detail", "foreign key",
                "unexpected unique index idx_pg_check_unmodelled")) {
                assertTrue(expected in failure, failure)
            }
            val plan = db.planSchemaUpdate(table)
            assertTrue(plan.statements.isEmpty(), plan.toString())
            assertTrue(plan.warnings.size >= 10, plan.toString())
        } finally {
            db.execSQL("DROP TABLE IF EXISTS ${table.tableName};")
        }
    }

    @Test
    fun missingTableIsReported() = runBlocking {
        db.execSQL("DROP TABLE ${Doc.tableName};")

        val failure = assertFailsWith<IllegalStateException> { db.validateSchema(Doc) }
        assertTrue("table missing" in failure.message!!, failure.message)
    }
}
