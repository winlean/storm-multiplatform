package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * SQLite 写入时锁住整个数据库，也没有 `FOR UPDATE`，因此 DSL 必须明确报错，
 * 而不是生成后端无法解析的 SQL。
 *
 * SQLite locks the whole database on write and has no `FOR UPDATE`, so the DSL must
 * say so instead of emitting SQL the backend cannot parse.
 */
class RowLockingTest : MultiDriverTest() {

    private object Item : Table("t_lock_item") {
        val id = long("id").primaryKey()
        val name = varchar("name").notNull()
    }

    @Test
    fun forUpdateIsRejectedOnSqlite() = runOnEachDriver { driver ->
        val db = driver.openDb(
            version = 1,
            onDatabaseCreate = { createTable(Item, ifNotExists = true) },
        )
        try {
            val error = assertFailsWith<IllegalStateException> {
                db.transaction {
                    db.form(Item).selectAll().forUpdate().toList()
                }
            }
            assertTrue(
                error.message!!.contains("does not support"),
                "expected a dialect capability message, got: ${error.message}",
            )
        } finally {
            db.close()
        }
    }
}
