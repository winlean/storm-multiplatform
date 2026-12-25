@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import androidx.sqlite.driver.AndroidSQLiteDriver
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.zxhhyj.storm.database.rawQuery
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidXFrameworkDdlTransactionTest {

    object TestTable : Table("test_table") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
    }

    private fun openDbPath() = File(
        System.getProperty("java.io.tmpdir"),
        "storm_androidx_${System.nanoTime()}.db"
    ).also { it.delete() }

    @Test
    fun `onDatabaseCreate outside init transaction creates table on AndroidX framework driver`() {
        val dbPath = openDbPath()
        val db = ReadWriteDatabase(
            connection = AndroidXSQLiteConnection(AndroidSQLiteDriver().open(dbPath.absolutePath)),
            version = 1,
            onDatabaseCreate = {
                createTable(TestTable, ifNotExists = true)
            },
            onCreate = {},
            onClose = {},
        )

        val count = runBlocking { db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='test_table';").first().values.values.first() as Long }
        assertEquals(
            1L,
            count,
            "onDatabaseCreate must create the table outside the init transaction"
        )
        db.close(); dbPath.delete()
    }

    @Test
    fun `onClose callback runs after close`() {
        val dbPath = openDbPath()
        val closed = AtomicBoolean(false)
        val db = ReadWriteDatabase(
            connection = AndroidXSQLiteConnection(AndroidSQLiteDriver().open(dbPath.absolutePath)),
            version = 1,
            onDatabaseCreate = {},
            onCreate = {},
            onClose = { closed.set(true) },
        )

        assertEquals(false, closed.get(), "onClose must not run before close()")
        db.close()
        assertEquals(true, closed.get(), "onClose must run after close()")
        dbPath.delete()
    }

    @Test
    fun `onCreate inside builder should create table outside init transaction`() {
        val dbPath = openDbPath()
        val db = ReadWriteDatabase(
            connection = AndroidXSQLiteConnection(AndroidSQLiteDriver().open(dbPath.absolutePath)),
            version = 1,
            onDatabaseCreate = {},
            onCreate = {
                createTable(TestTable, ifNotExists = true)
            },
            onClose = {},
        )

        val count = runBlocking { db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='test_table';").first().values.values.first() as Long }
        assertEquals(1L, count, "onCreate must create the table")
        db.close(); dbPath.delete()
    }
}