@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.insertInto
import com.zxhhyj.storm.crud.insertResult
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalStormApi::class)
class CrudTest : MultiDriverTest() {

    private object CrudTable : Table("t_crud") {
        val id = int("id").primaryKey().autoincrement()
        val name = varchar("name")
        val location = varchar("location").nullable()
        val type = varchar("type")
    }

    @Test
    fun insertDistinguishesZeroFromMissingOrCompositeIntegerKeys() = runOnEachDriver { driver ->
        val single = object : Table("single_key") { val id = int("id").primaryKey() }
        val keyless = object : Table("keyless") { val value = int("value") }
        val text = object : Table("text_key") { val id = varchar("id").primaryKey() }
        val composite = object : Table("composite_key") {
            val a = int("a").primaryKey()
            val b = int("b").primaryKey()
        }
        val db = driver.openDb(onDatabaseCreate = {
            listOf(single, keyless, text, composite).forEach { execSQL(it createTable IfNotExists) }
        })
        try {
            assertEquals(0L, db.insert(single) { this[single.id] = 0 })
            assertNull(db.insert(keyless) { this[keyless.value] = 7 })
            assertNull(db.transaction { insert(text) { this[text.id] = "seven" } })
            assertNull(db.insertInto(composite).values { this[composite.a] = 2; this[composite.b] = 3 }.execute())
            for (table in listOf(single, keyless, text, composite)) {
                assertEquals(1L, db.form(table).selectAll().count())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun defaultRowsGetDistinctKeysAndAnIgnoredInsertRunsOnlyOnce() = runOnEachDriver { driver ->
        val items = object : Table("items") {
            val id = int("id").primaryKey().autoincrement()
            val label = varchar("label").default("default label")
        }
        val attempts = object : Table("attempts") { val label = varchar("label") }
        for (returning in listOf(false, true)) {
            val connection = object : SQLiteConnection by driver.openConnection(":memory:") {
                override val supportsReturning = returning
            }
            val db = ReadWriteDatabase {
                this.driver = SQLiteDriver(connection)
                onDatabaseCreate {
                    createTable(items)
                    createTable(attempts)
                    execSQL("""
                        CREATE TRIGGER ignore_item BEFORE INSERT ON items WHEN NEW.label = 'ignore'
                        BEGIN
                            INSERT INTO attempts (label) VALUES (NEW.label);
                            SELECT RAISE(IGNORE);
                        END;
                    """.trimIndent())
                }
            }
            try {
                val writes = mutableListOf<Set<String>>()
                db.attachTableChangeListener { writes.add(it) }
                assertEquals(1L, db.insert(items) {})
                assertEquals(InsertResult(1L, 2L), db.insertResult(items) {})
                assertEquals(InsertResult(0L, null), db.insertResult(items) { this[items.label] = "ignore" })

                val rows = db.form(items).selectAll().orderBy(items.id).toList()
                assertEquals(listOf(1 to "default label", 2 to "default label"), rows.map { it[items.id] to it[items.label] })
                assertEquals(listOf("ignore"), db.form(attempts).selectAll().toList().map { it[attempts.label] })
                assertEquals(listOf(setOf("items"), setOf("items")), writes)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun updateAndDeleteMatchTransformedPrimaryKeys() = runOnEachDriver { driver ->
        data class Key(val text: String)
        val items = object : Table("items") {
            val id = varchar("id").transform(save = Key::text, restore = ::Key).primaryKey()
            val label = varchar("label")
        }
        val db = driver.openDb(onDatabaseCreate = { createTable(items) })
        try {
            val changed = Key("first")
            val kept = Key("second")
            for (key in listOf(changed, kept)) {
                assertEquals(InsertResult(1L, null), db.insertResult(items) {
                    this[items.id] = key
                    this[items.label] = "old"
                })
            }
            assertEquals(1L, db.update(items).set { this[items.label] = "updated" }.where { id eq changed }.execute())
            val updated = db.form(items).selectAll().where { id eq changed }.toList().single()
            assertEquals("updated", updated[items.label])
            assertEquals(1L, db.delete(items).where { id eq changed }.execute())
            assertEquals(kept, db.form(items).selectAll().toList().single()[items.id])
        } finally {
            db.close()
        }
    }

    @Test
    fun withoutRowIdNeverReturnsAnotherTablesGeneratedKey() = runOnEachDriver { driver ->
        val key = object : Table("without_rowid") { val id = int("id").primaryKey() }
        val identity = object : Table("with_rowid") { val id = int("id").primaryKey().autoincrement() }
        for (returning in listOf(false, true)) {
            val connection = object : SQLiteConnection by driver.openConnection(":memory:") {
                override val supportsReturning = returning
            }
            val db = ReadWriteDatabase {
                this.driver = SQLiteDriver(connection)
                onDatabaseCreate { createTable(identity); createTable(key, withoutRowId = true) }
            }
            try {
                assertEquals(73L, db.insert(identity) { this[identity.id] = 73 })
                val writes = mutableListOf<Set<String>>()
                db.attachTableChangeListener { writes.add(it) }
                val returned = db.insertInto(key).values { this[key.id] = 0 }.execute()
                if (returning) assertEquals(0L, returned) else assertNull(returned)
                assertNull(db.insertReturningId("INSERT OR IGNORE INTO without_rowid VALUES (0)", emptyList(), key))
                assertEquals(listOf(setOf(key.tableName)), writes)
                assertEquals(0, db.form(key).selectAll().firstOrNull()!![key.id])
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun testCrudOperations() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(CrudTable createTable IfNotExists)
        })
        db.transaction {
            db.execSQL("DELETE FROM ${CrudTable.tableName};")
            this.insert(CrudTable) {
                this[CrudTable.id] = 1
                this[CrudTable.name] = "user 1"
                this[CrudTable.location] = "City 1"
                this[CrudTable.type] = "User"
            }
            db.update(CrudTable).set { this[CrudTable.name] = "ZXHHYJ" }
                .where { CrudTable.id eq 1 }.execute()
        }
        val resultSet = db.form(CrudTable).selectAll().toList().first()
        val name = resultSet[CrudTable.name]
        assertEquals("ZXHHYJ", name, "name should be updated to ZXHHYJ")
        db.close()
    }

    @Test
    fun testInsertAndQuery() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(CrudTable createTable IfNotExists)
        })
        db.transaction {
            this.insert(CrudTable) {
                this[CrudTable.id] = 1
                this[CrudTable.name] = "alice"
                this[CrudTable.location] = "NYC"
                this[CrudTable.type] = "User"
            }
        }
        val results = db.form(CrudTable).selectAll().toList()
        assertEquals(1, results.size)
        assertEquals("alice", results[0][CrudTable.name])
        db.close()
    }
}
