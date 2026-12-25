package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.timestamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * 时刻列在客户端保持 Kotlin 类型，底层以 ISO 文本存储。
 *
 * An instant column keeps its Kotlin type on the client, where it is stored as ISO text.
 */
class TimestampColumnTest : MultiDriverTest() {

    private object Event : Table("t_ts_event") {
        val id = long("id").primaryKey().autoincrement()
        val at = timestamp("at").notNull()
    }

    @Test
    fun minAndMaxPreserveInstantType() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(Event) })
        try {
            val early = Instant.parse("2026-12-01T10:15:30.123Z")
            val late = Instant.parse("2026-12-02T10:15:30.123Z")
            db.insert(Event) { this[Event.at] = late }
            db.insert(Event) { this[Event.at] = early }
            val query = db.form(Event).selectAll()
            assertEquals(early, query.min(Event.at))
            assertEquals(late, query.max(Event.at))
        } finally {
            db.close()
        }
    }

    @Test
    fun instantRoundTrips() = runOnEachDriver { driver ->
        val db = driver.openDb(
            version = 1,
            onDatabaseCreate = { createTable(Event, ifNotExists = true) },
        )
        try {
            val at = Instant.parse("2026-12-01T10:15:30.123Z")
            db.insert(Event) { this[Event.at] = at }

            val row = db.form(Event).selectAll().firstOrNull()
            assertEquals(at, row!![Event.at])
        } finally {
            db.close()
        }
    }
}
