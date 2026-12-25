package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.timestamp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * PostgreSQL 原生存储时刻；Kotlin 侧保持不变。
 *
 * PostgreSQL stores the instant natively; the Kotlin side is unchanged.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresTimestampTest {

    private object Event : Table("t_pg_ts_event") {
        val id = long("id").primaryKey().autoincrement()
        val at = timestamp("at").notNull()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Event.tableName};")
            db.createTable(Event)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Event.tableName};") }
            db.close()
        }
    }

    @Test
    fun columnIsATimestamptzAndRoundTrips() = runBlocking {
        val at = Instant.parse("2026-12-01T10:15:30.123456Z")
        db.insert(Event) { this[Event.at] = at }

        val type = db.rawQuery(
            "SELECT data_type FROM information_schema.columns " +
                "WHERE table_name = '${Event.tableName}' AND column_name = 'at';"
        ).first().values.values.first()
        assertEquals("timestamp with time zone", type)

        assertEquals(at, db.form(Event).selectAll().first()!![Event.at])
    }
}
