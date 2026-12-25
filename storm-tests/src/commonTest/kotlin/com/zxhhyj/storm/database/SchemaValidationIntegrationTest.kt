@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.database

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.index
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.timestamp
import com.zxhhyj.storm.schema.uuid
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SchemaValidationIntegrationTest : MultiDriverTest() {

    private object TypedTable : Table("typed_schema") {
        val id = int("id").primaryKey()
        val flag = boolean("flag")
        val document = jsonb("document")
        val identifier = uuid("identifier")
        val amount = decimal("amount")
        val at = timestamp("at")
        val doubled = int("doubled").generatedAs("id * 2")
        val stored = int("stored").generatedAs("id + 1", stored = true)
    }

    @Test
    fun sqliteSchemaUsesPhysicalTypesAndIncludesGeneratedColumns() = runOnEachDriver { driver ->
        val db = driver.openDb()
        try {
            db.createTable(TypedTable, withoutRowId = true, strict = true)
            db.validateSchema(TypedTable)
            assertTrue(db.planSchemaUpdate(TypedTable).isEmpty)
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteAffinityDoesNotConfuseNumericAndTextStorage() = runOnEachDriver { driver ->
        val table = object : Table("affinity_schema") {
            val id = int("id")
            val flag = boolean("flag")
            val document = jsonb("document")
            val amount = decimal("amount")
        }
        val db = driver.openDb()
        try {
            db.execSQL("CREATE TABLE affinity_schema (id UNSIGNED BIG INT NOT NULL, flag SMALLINT NOT NULL, document CLOB NOT NULL, amount NUMERIC NOT NULL);")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }
            assertTrue("amount:" in failure.message.orEmpty())
            val plan = db.planSchemaUpdate(table)
            assertEquals(1, plan.warnings.size)
            assertTrue("amount" in plan.warnings.single())
            assertTrue(plan.statements.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun implicitIntegerPrimaryKeyIsNonNullButPrimaryKeyDescIsNot() = runOnEachDriver { driver ->
        val table = object : Table("rowid_schema") { val id = int("id").primaryKey() }
        val db = driver.openDb()
        try {
            db.execSQL("CREATE TABLE rowid_schema (id INTEGER PRIMARY KEY);")
            db.validateSchema(table)
            db.execSQL("DROP TABLE rowid_schema;")
            db.execSQL("CREATE TABLE rowid_schema (id INTEGER PRIMARY KEY DESC);")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }
            assertTrue("nullability id" in failure.message.orEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun driftsInKeysNullabilityGeneratedKindAndIndexShapeAreReportedTogether() = runOnEachDriver { driver ->
        val parent = object : Table("schema_parent") { val id = int("id").primaryKey() }
        val table = object : Table("schema_child") {
            val a = int("a").primaryKey()
            val b = int("b").primaryKey()
            val parentId = int("parent_id").references(parent, onDelete = ForeignKeyAction.CASCADE)
            val label = varchar("label").unique().nullable()
            val computed = int("computed").generatedAs("a + b", stored = true)
            val lookup = index("idx_schema_lookup").column(a).column(b, IndexOrder.DESC)
        }
        val db = driver.openDb()
        try {
            db.createTable(parent)
            db.createTableAndIndex(table)
            db.validateSchema(table)
            assertTrue(db.planSchemaUpdate(table).isEmpty)
            db.dropTable(table)
            db.execSQL("CREATE TABLE schema_child (a INTEGER NOT NULL, b INTEGER, parent_id INTEGER NOT NULL " +
                    "REFERENCES schema_parent(id) ON DELETE RESTRICT, label TEXT, " +
                    "computed INTEGER GENERATED ALWAYS AS (a + b) VIRTUAL NOT NULL, PRIMARY KEY (b, a));")
            db.execSQL("CREATE INDEX idx_schema_lookup ON schema_child(b, a);")
            db.execSQL("CREATE UNIQUE INDEX idx_schema_partial ON schema_child(label) WHERE label = 'special';")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }.message.orEmpty()
            for (expected in listOf("primary key", "nullability b", "generated column computed", "unique constraint missing on label", "index idx_schema_lookup", "foreign key")) {
                assertTrue(expected in failure, failure)
            }
            val plan = db.planSchemaUpdate(table)
            assertTrue(plan.statements.isEmpty(), plan.toString())
            assertTrue(plan.warnings.size >= 6, plan.toString())
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteImplicitForeignKeyTargetAndNonUniqueIndexPlanning() = runOnEachDriver { driver ->
        val parent = object : Table("implicit_parent") { val id = int("id").primaryKey() }
        val table = object : Table("implicit_child") {
            val id = int("id").primaryKey()
            val parentId = int("parent_id").references(parent)
            val lookup = index("idx_implicit_child").column(parentId)
        }
        val db = driver.openDb()
        try {
            db.createTable(parent)
            db.execSQL("CREATE TABLE implicit_child (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES implicit_parent);")
            val initial = db.planSchemaUpdate(table)
            assertEquals(listOf("CREATE INDEX \"idx_implicit_child\" ON \"implicit_child\" (\"parent_id\");"), initial.statements)
            assertTrue(initial.warnings.isEmpty(), initial.toString())
            assertFailsWith<IllegalStateException> { db.validateSchema(table) }
            table.lookup.column(table.id, IndexOrder.DESC)
            val expanded = db.planSchemaUpdate(table)
            assertEquals(listOf("CREATE INDEX \"idx_implicit_child\" ON \"implicit_child\" (\"parent_id\", \"id\" DESC);"), expanded.statements)
            db.execSQL(expanded.statements.single())
            db.validateSchema(table)
        } finally {
            db.close()
        }
    }

    @Test
    fun unexpectedUniqueKeyRestrictsWritesButOrdinaryAndRedundantIndexesDoNot() = runOnEachDriver { driver ->
        val table = object : Table("schema_extra_indexes") {
            val id = int("id").primaryKey()
            val label = varchar("label")
            val group = int("group_id")
        }
        val db = driver.openDb()
        try {
            db.createTable(table)
            db.execSQL("CREATE INDEX idx_schema_extra_perf ON schema_extra_indexes(group_id);")
            db.execSQL("CREATE UNIQUE INDEX idx_schema_extra_redundant ON schema_extra_indexes(label, id);")
            db.validateSchema(table)
            db.execSQL("CREATE UNIQUE INDEX idx_schema_extra_unique ON schema_extra_indexes(label, group_id);")
            val error = assertFailsWith<IllegalStateException> { db.validateSchema(table) }.message.orEmpty()
            assertTrue("unexpected unique index idx_schema_extra_unique" in error, error)
            val plan = db.planSchemaUpdate(table)
            assertTrue(plan.statements.isEmpty(), plan.toString())
            assertEquals(1, plan.warnings.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun aViewIsNotMistakenForAMissingTable() = runOnEachDriver { driver ->
        val table = object : Table("schema_view") { val id = int("id") }
        val db = driver.openDb()
        try {
            db.execSQL("CREATE VIEW schema_view AS SELECT 1 AS id;")
            assertTrue("not a table" in assertFailsWith<IllegalStateException> { db.validateSchema(table) }.message.orEmpty())
            val plan = db.planSchemaUpdate(table)
            assertTrue(plan.statements.isEmpty())
            assertTrue(plan.warnings.any { "not a table" in it })
        } finally {
            db.close()
        }
    }

    @Test
    fun planningRejectedAndAcceptedColumnsDoesNotChangeTableOrDatabase() = runOnEachDriver { driver ->
        val table = object : Table("planned_schema") {
            val id = int("id").primaryKey()
            val required = varchar("required")
            val note = varchar("note").nullable()
        }
        val declaration = table.columns.toMap()
        val db = driver.openDb()
        try {
            db.execSQL("CREATE TABLE planned_schema (id INTEGER PRIMARY KEY);")
            val plan = db.planSchemaUpdate(table)
            assertEquals(listOf("ALTER TABLE \"planned_schema\" ADD COLUMN \"note\" TEXT;"), plan.statements)
            assertEquals(1, plan.warnings.size)
            assertTrue("required" in plan.warnings.single())
            assertEquals(declaration, table.columns)
            assertEquals(plan, db.planSchemaUpdate(table))
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }
            assertTrue("missing: required, note" in failure.message.orEmpty())
        } finally {
            db.close()
        }
    }
}
