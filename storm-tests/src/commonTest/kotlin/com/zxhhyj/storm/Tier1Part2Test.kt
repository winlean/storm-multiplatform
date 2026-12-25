@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.deleteAll
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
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
class Tier1Part2Test : MultiDriverTest() {

    private object ItemTable : Table("t_item") {
        val id = long("id").primaryKey().autoincrement()
        val title = varchar("title")
        val price = int("price")
    }

    private fun TestDriver.openItemDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(ItemTable createTable IfNotExists)
    })

    private suspend fun seed(db: ReadWriteDatabase) {
        db.transaction {
            db.insert(ItemTable) {
                this[ItemTable.id] = 1L; this[ItemTable.title] = "book"; this[ItemTable.price] = 10
            }
            db.insert(ItemTable) {
                this[ItemTable.id] = 2L; this[ItemTable.title] = "shirt"; this[ItemTable.price] = 25
            }
            db.insert(ItemTable) {
                this[ItemTable.id] = 3L; this[ItemTable.title] = "phone"; this[ItemTable.price] =
                999
            }
            db.insert(ItemTable) {
                this[ItemTable.id] = 4L; this[ItemTable.title] = "lamp"; this[ItemTable.price] = 50
            }
        }
    }

    @Test
    fun testBetween() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        val rows = db.transaction {
            db.form(ItemTable).selectAll()
                .where { ItemTable.price.between(20 to 100) }
                .toList()
        }
        assertEquals(2, rows.size, "items priced 20..100")
        assertTrue(rows.all { it[ItemTable.price] in 20..100 })
        db.close()
    }

    @Test
    fun testNotEqual() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        val rows = db.transaction {
            db.form(ItemTable).selectAll().where { ItemTable.title neq "phone" }.toList()
        }
        assertEquals(3, rows.size)
        assertTrue(rows.none { it[ItemTable.title] == "phone" })
        db.close()
    }

    @Test
    fun testDeleteByWhere() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        val deleted = db.delete(ItemTable).where { ItemTable.price gt 100 }.execute()
        assertTrue(deleted >= 1)
        val rows = db.transaction {
            db.form(ItemTable).selectAll().toList()
        }
        assertEquals(3, rows.size)
        assertTrue(rows.none { it[ItemTable.title] == "phone" })
        db.close()
    }

    @Test
    fun testDeleteAll() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        db.transaction { db.deleteAll(ItemTable) }
        val count = db.transaction {
            db.form(ItemTable).selectAll().count()
        }
        assertEquals(0L, count)
        db.close()
    }

    @Test
    fun testUpdateAll() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        db.update(ItemTable).set { this[ItemTable.price] = 0 }.execute()
        val rows = db.transaction {
            db.form(ItemTable).selectAll().toList()
        }
        assertEquals(4, rows.size)
        assertTrue(rows.all { it[ItemTable.price] == 0 })
        db.close()
    }

    @Test
    fun testEmptyTableAggregatesAreZero() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        val count = db.transaction {
            db.form(ItemTable).selectAll().count()
        }
        assertEquals(0L, count)
        val sum = db.transaction {
            db.form(ItemTable).selectAll().sum(ItemTable.price)
        }
        assertEquals(0.0, sum, 0.001)
        db.close()
    }

    @Test
    fun testFilterByEq() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seed(db)
        val rows = db.transaction {
            db.form(ItemTable).selectAll().where { ItemTable.title eq "phone" }.toList()
        }
        assertEquals(1, rows.size)
        assertEquals(999, rows[0][ItemTable.price])
        db.close()
    }
}
