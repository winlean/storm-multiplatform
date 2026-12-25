@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in` as inList

class SqlInjectionRegressionTest : MultiDriverTest() {

    private object InjectTable : Table("t_inject") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val tag = varchar("tag").nullable()
    }

    private fun makeTable() = InjectTable

    @Test
    fun injected_value_is_stored_as_literal() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        val payload = "alice'; DROP TABLE t_inject; --"

        db.insert(tbl) {
            this[tbl.name] = payload
            this[tbl.tag] = "ok"
        }

        val rows = db.form(tbl).selectAll().toList()
        assertEquals(1, rows.size, "row should be stored as a literal value")
        val stored = rows.first().values[tbl.name.fieldName] as String
        assertEquals(
            payload,
            stored,
            "stored value must be the literal payload, not a SQL fragment"
        )
        db.close()
    }

    @Test
    fun injected_eq_does_not_match_anything() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        db.insert(tbl) {
            this[tbl.name] = "alice"
            this[tbl.tag] = "u"
        }

        val rows = db.form(tbl).selectAll()
            .where { tbl.name eq "alice'; DROP TABLE t_inject; --" }
            .toList()
        assertEquals(0, rows.size, "no row should match an injected literal")

        val safeRows = db.form(tbl).selectAll().toList()
        assertEquals(1, safeRows.size, "table must be intact after injection attempt")
        db.close()
    }

    @Test
    fun injected_neq_does_not_match_everything() = runOnEachDriver { driver ->

        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        db.insert(tbl) {
            this[tbl.name] = "alice"
            this[tbl.tag] = "u"
        }

        val rows = db.form(tbl).selectAll()
            .where { tbl.name neq "alice'; DROP TABLE t_inject; --" }
            .toList()
        assertEquals(1, rows.size, "row should be returned (the literal is not equal)")
        db.close()
    }

    @Test
    fun injected_in_clause_value_is_treated_as_value() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        db.insert(tbl) {
            this[tbl.name] = "u1"
            this[tbl.tag] = "u"
        }
        db.insert(tbl) {
            this[tbl.name] = "u2"
            this[tbl.tag] = "u"
        }
        db.insert(tbl) {
            this[tbl.name] = "u3"
            this[tbl.tag] = "u"
        }

        val rows = db.form(tbl).selectAll()
            .where { tbl.name.inList(listOf("u1'); DROP TABLE t_inject; --", "u2", "u3")) }
            .toList()
        assertEquals(2, rows.size, "only u2 and u3 should match (the literal IN values)")
        db.close()
    }

    @Test
    fun injected_delete_where_target_is_preserved() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        db.insert(tbl) {
            this[tbl.name] = "alice"
            this[tbl.tag] = "before"
        }
        db.insert(tbl) {
            this[tbl.name] = "bob"
            this[tbl.tag] = "before"
        }

        db.delete(tbl).where { tbl.tag eq "before'; DROP TABLE t_inject; --" }.execute()

        val rows = db.form(tbl).selectAll().toList()
        assertEquals(2, rows.size, "delete should affect zero rows; table intact")
        assertTrue(rows.all { it.values[tbl.tag.fieldName] == "before" })
        db.close()
    }

    @Test
    fun negative_id_value_does_not_break_where_clause() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(makeTable() createTable IfNotExists)
        })
        val tbl = makeTable()
        db.insert(tbl) {
            this[tbl.name] = "real"
            this[tbl.tag] = "u"
        }
        val rows = db.form(tbl).selectAll()
            .where { tbl.id eq -1L }
            .toList()
        assertEquals(0, rows.size)
        db.close()
    }
}
