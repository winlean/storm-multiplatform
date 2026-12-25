@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.upsert
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class UpsertTest : MultiDriverTest() {

    private object UpTable : Table("t_up") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val score = int("score")
        val refId = long("ref_id")
    }

    private fun TestDriver.openUpDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(UpTable createTable IfNotExists)
    })

    @Test
    fun testUpsertInsertsWhenMissing() = runOnEachDriver { driver ->
        val db = driver.openUpDb()
        db.transaction {
            db.upsert(UpTable)
                .set {
                    this[UpTable.id] = 1L
                    this[UpTable.name] = "first"
                    this[UpTable.score] = 10
                    this[UpTable.refId] = 0
                }
                .onConflict(UpTable.id)
                .execute()
        }
        val rows = db.transaction {
            db.form(UpTable).selectAll().toList()
        }
        assertEquals(1, rows.size)
        assertEquals("first", rows[0][UpTable.name])
        db.close()
    }

    @Test
    fun testUpsertUpdatesWhenConflict() = runOnEachDriver { driver ->
        val db = driver.openUpDb()
        db.transaction {
            insert(UpTable) {
                this[UpTable.id] = 1L
                this[UpTable.name] = "before"
                this[UpTable.score] = 1
                this[UpTable.refId] = 0
            }
        }
        db.transaction {
            db.upsert(UpTable)
                .set {
                    this[UpTable.id] = 1L
                    this[UpTable.name] = "after"
                    this[UpTable.score] = 99
                    this[UpTable.refId] = 7
                }
                .onConflict(UpTable.id)
                .execute()
        }
        val row = db.transaction {
            db.form(UpTable).selectAll().where { UpTable.id eq 1L }.first()
        }
        assertEquals("after", row[UpTable.name])
        assertEquals(99, row[UpTable.score])
        assertEquals(7L, row[UpTable.refId])
        db.close()
    }

    @Test
    fun testUpsertMultipleRows() = runOnEachDriver { driver ->
        val db = driver.openUpDb()
        db.transaction {
            db.upsert(UpTable)
                .set {
                    this[UpTable.id] = 1L
                    this[UpTable.name] = "a"
                    this[UpTable.score] = 1
                    this[UpTable.refId] = 0
                }
                .onConflict(UpTable.id)
                .execute()
            db.upsert(UpTable)
                .set {
                    this[UpTable.id] = 2L
                    this[UpTable.name] = "b"
                    this[UpTable.score] = 2
                    this[UpTable.refId] = 0
                }
                .onConflict(UpTable.id)
                .execute()
            db.upsert(UpTable)
                .set {
                    this[UpTable.id] = 1L
                    this[UpTable.name] = "a2"
                    this[UpTable.score] = 11
                    this[UpTable.refId] = 0
                }
                .onConflict(UpTable.id)
                .execute()
        }
        val rows = db.transaction {
            db.form(UpTable).selectAll().toList().sortedBy { it[UpTable.id] }
        }
        assertEquals(2, rows.size)
        assertEquals("a2", rows[0][UpTable.name])
        assertEquals("b", rows[1][UpTable.name])
        db.close()
    }

    @Test
    fun testUpsertWithCompositeConflictTarget() = runOnEachDriver { driver ->
        val db = driver.openUpDb()
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_up_name_refId ON ${UpTable.tableName}(name, ref_id)")
        db.transaction {
            db.upsert(UpTable)
                .set {
                    this[UpTable.name] = "row"
                    this[UpTable.score] = 1
                    this[UpTable.refId] = 5L
                }
                .onConflict(UpTable.name, UpTable.refId)
                .execute()
            db.upsert(UpTable)
                .set {
                    this[UpTable.name] = "row"
                    this[UpTable.score] = 2
                    this[UpTable.refId] = 5L
                }
                .onConflict(UpTable.name, UpTable.refId)
                .execute()
            db.upsert(UpTable)
                .set {
                    this[UpTable.name] = "row"
                    this[UpTable.score] = 3
                    this[UpTable.refId] = 6L
                }
                .onConflict(UpTable.name, UpTable.refId)
                .execute()
        }
        val rows = db.transaction {
            db.form(UpTable).selectAll().toList().sortedBy { it[UpTable.refId] }
        }
        assertEquals(2, rows.size, "composite conflict should allow distinct refIds")
        assertTrue(rows.any { it[UpTable.refId] == 5L && it[UpTable.score] == 2 })
        assertTrue(rows.any { it[UpTable.refId] == 6L && it[UpTable.score] == 3 })
        db.close()
    }
}
