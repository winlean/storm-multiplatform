package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.planSchemaUpdate
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 计划只生成、从不执行：调用方先审阅（或粘贴进迁移脚本），之后才可能发生破坏性操作。
 *
 * The plan is generated, never executed: callers review it (or paste it into a
 * migration) before anything destructive could happen.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresSchemaPlanTest {

    private object Doc : Table("t_pg_plan_doc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val note = varchar("note").nullable()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};")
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
    fun alignedSchemaNeedsNoStatements() = runBlocking {
        db.createTable(Doc)

        val plan = db.planSchemaUpdate(Doc)

        assertTrue(plan.isEmpty, "expected an empty plan, got $plan")
    }

    @Test
    fun missingTableBecomesACreateStatement() = runBlocking {
        val plan = db.planSchemaUpdate(Doc)

        assertEquals(1, plan.statements.size)
        assertTrue(plan.statements.single().startsWith("CREATE TABLE \"t_pg_plan_doc\""))
        assertTrue(plan.warnings.isEmpty())
    }

    @Test
    fun missingColumnBecomesAnAddColumnStatement() = runBlocking {
        db.createTable(Doc)
        db.execSQL("ALTER TABLE ${Doc.tableName} DROP COLUMN note;")

        val plan = db.planSchemaUpdate(Doc)

        assertEquals(1, plan.statements.size)
        assertTrue(plan.statements.single().contains("ADD COLUMN \"note\""), plan.statements.single())
        assertTrue(plan.warnings.isEmpty())
    }

    @Test
    fun extraAndMismatchedColumnsAreWarnings() = runBlocking {
        db.createTable(Doc)
        db.execSQL("ALTER TABLE ${Doc.tableName} ADD COLUMN surprise TEXT;")
        db.execSQL("ALTER TABLE ${Doc.tableName} ALTER COLUMN name TYPE BIGINT USING 0;")

        val plan = db.planSchemaUpdate(Doc)

        assertTrue(plan.statements.isEmpty(), plan.statements.toString())
        assertTrue(plan.warnings.any { "surprise" in it }, plan.warnings.toString())
        assertTrue(plan.warnings.any { "name" in it }, plan.warnings.toString())
    }
}
