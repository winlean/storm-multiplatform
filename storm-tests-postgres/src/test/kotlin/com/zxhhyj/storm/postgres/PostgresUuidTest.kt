package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.uuid
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/**
 * PostgreSQL 有原生 `UUID` 类型；Kotlin 侧对应 `kotlin.uuid.Uuid`。
 *
 * PostgreSQL has a native `UUID` type; the Kotlin side is `kotlin.uuid.Uuid`.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresUuidTest {

    private object Item : Table("t_pg_uuid_item") {
        val id = uuid("id").primaryKey()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            db.createTable(Item)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};") }
            db.close()
        }
    }

    @Test
    fun columnIsNativeUuidAndRoundTrips() = runBlocking {
        val id = Uuid.parse("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        db.insert(Item) { this[Item.id] = id }

        val type = db.rawQuery(
            "SELECT data_type FROM information_schema.columns " +
                "WHERE table_name = '${Item.tableName}' AND column_name = 'id';"
        ).first().values.values.first()
        assertEquals("uuid", type)

        assertEquals(id, db.form(Item).selectAll().first()!![Item.id])
    }
}
