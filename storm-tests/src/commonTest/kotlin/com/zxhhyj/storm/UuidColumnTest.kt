package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/**
 * UUID 列在客户端保持 Kotlin 类型，底层以文本存储。
 *
 * A UUID column keeps its Kotlin type on the client, where it is stored as text.
 */
class UuidColumnTest : MultiDriverTest() {

    private object Item : Table("t_uuid_item") {
        val id = uuid("id").primaryKey()
    }

    @Test
    fun uuidRoundTrips() = runOnEachDriver { driver ->
        val db = driver.openDb(
            version = 1,
            onDatabaseCreate = { createTable(Item, ifNotExists = true) },
        )
        try {
            val id = Uuid.parse("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
            db.insert(Item) { this[Item.id] = id }

            assertEquals(id, db.form(Item).selectAll().firstOrNull()!![Item.id])
        } finally {
            db.close()
        }
    }
}
