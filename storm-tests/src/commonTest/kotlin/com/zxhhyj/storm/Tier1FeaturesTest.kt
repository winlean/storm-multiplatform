@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.like
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class Tier1FeaturesTest : MultiDriverTest() {

    private object PersonTable : Table("t_person") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val age = int("age")
        val email = varchar("email").nullable()
    }

    private fun TestDriver.openPersonDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(PersonTable createTable IfNotExists)
    })

    @Test
    fun testInsertAndRead() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "alice"
                this[PersonTable.age] = 30
                this[PersonTable.email] = "alice@example.com"
            }
        }
        val alice = db.transaction {
            db.form(PersonTable).selectAll().first()
        }
        assertEquals("alice", alice[PersonTable.name])
        assertEquals(30, alice[PersonTable.age])
        db.close()
    }

    @Test
    fun testUpdateWhere() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "alice"
                this[PersonTable.age] = 30
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 2L
                this[PersonTable.name] = "bob"
                this[PersonTable.age] = 25
                this[PersonTable.email] = null
            }
        }
        val updated = db.transaction {
            db.update(PersonTable)
                .set { this[PersonTable.age] = 31 }
                .where { PersonTable.name eq "alice" }
                .execute()
        }
        assertTrue(updated >= 1)
        val alice = db.transaction {
            db.form(PersonTable).selectAll().where { PersonTable.name eq "alice" }.first()
        }
        assertEquals(31, alice[PersonTable.age])
        db.close()
    }

    @Test
    fun testFilterByWhere() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "young"
                this[PersonTable.age] = 20
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 2L
                this[PersonTable.name] = "old"
                this[PersonTable.age] = 60
                this[PersonTable.email] = null
            }
        }
        val over30 = db.transaction {
            db.form(PersonTable).selectAll().where { PersonTable.age gt 30 }.toList()
        }
        assertEquals(1, over30.size)
        assertEquals("old", over30[0][PersonTable.name])
        db.close()
    }

    @Test
    fun testLikeClause() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "alice"
                this[PersonTable.age] = 30
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 2L
                this[PersonTable.name] = "bob"
                this[PersonTable.age] = 25
                this[PersonTable.email] = null
            }
        }
        val matches = db.transaction {
            db.form(PersonTable).selectAll().where { PersonTable.name.like("a%") }.toList()
        }
        assertEquals(1, matches.size)
        assertEquals("alice", matches[0][PersonTable.name])
        db.close()
    }

    @Test
    fun testOrderBy() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "c"
                this[PersonTable.age] = 30
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 2L
                this[PersonTable.name] = "a"
                this[PersonTable.age] = 25
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 3L
                this[PersonTable.name] = "b"
                this[PersonTable.age] = 35
                this[PersonTable.email] = null
            }
        }
        val asc = db.transaction {
            db.form(PersonTable).selectAll().orderBy(PersonTable.name, SortOrder.ASC).toList()
        }
        assertEquals(listOf("a", "b", "c"), asc.map { it[PersonTable.name] })
        val desc = db.transaction {
            db.form(PersonTable).selectAll().orderBy(PersonTable.name, SortOrder.DESC).toList()
        }
        assertEquals(listOf("c", "b", "a"), desc.map { it[PersonTable.name] })
        db.close()
    }

    @Test
    fun testNullableColumns() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "alice"
                this[PersonTable.age] = 30
                this[PersonTable.email] = null
            }
        }
        val row = db.transaction {
            db.form(PersonTable).selectAll().first()
        }
        assertNull(row[PersonTable.email])
        db.close()
    }

    @Test
    fun testCountAggregate() = runOnEachDriver { driver ->
        val db = driver.openPersonDb()
        db.transaction {
            insert(PersonTable) {
                this[PersonTable.id] = 1L
                this[PersonTable.name] = "alice"
                this[PersonTable.age] = 30
                this[PersonTable.email] = null
            }
            insert(PersonTable) {
                this[PersonTable.id] = 2L
                this[PersonTable.name] = "bob"
                this[PersonTable.age] = 25
                this[PersonTable.email] = null
            }
        }
        val count = db.transaction {
            db.form(PersonTable).selectAll().count()
        }
        assertEquals(2L, count)
        db.close()
    }

    private object ItemTable : Table("t_item") {
        val id = long("id").primaryKey().autoincrement()
        val title = varchar("title")
        val price = int("price")
    }

    private fun TestDriver.openItemDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(ItemTable createTable IfNotExists)
    })

    private suspend fun seedItems(db: ReadWriteDatabase) {
        db.transaction {
            insert(ItemTable) {
                this[ItemTable.id] = 1L
                this[ItemTable.title] = "book"
                this[ItemTable.price] = 10
            }
            insert(ItemTable) {
                this[ItemTable.id] = 2L
                this[ItemTable.title] = "shirt"
                this[ItemTable.price] = 25
            }
            insert(ItemTable) {
                this[ItemTable.id] = 3L
                this[ItemTable.title] = "phone"
                this[ItemTable.price] = 999
            }
            insert(ItemTable) {
                this[ItemTable.id] = 4L
                this[ItemTable.title] = "lamp"
                this[ItemTable.price] = 50
            }
        }
    }

    @Test
    fun testBetween() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seedItems(db)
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
        seedItems(db)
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
        seedItems(db)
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
        seedItems(db)
        db.transaction { deleteAll(ItemTable) }
        val count = db.transaction {
            db.form(ItemTable).selectAll().count()
        }
        assertEquals(0L, count)
        db.close()
    }

    @Test
    fun testUpdateAll() = runOnEachDriver { driver ->
        val db = driver.openItemDb()
        seedItems(db)
        db.transaction {
            db.update(ItemTable).set { this[ItemTable.price] = 0 }.execute()
        }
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
        seedItems(db)
        val rows = db.transaction {
            db.form(ItemTable).selectAll().where { ItemTable.title eq "phone" }.toList()
        }
        assertEquals(1, rows.size)
        assertEquals(999, rows[0][ItemTable.price])
        db.close()
    }
}
