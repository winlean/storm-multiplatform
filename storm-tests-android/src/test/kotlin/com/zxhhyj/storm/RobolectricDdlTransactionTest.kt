@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.database.ReadWriteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.zxhhyj.storm.database.rawQuery

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobolectricDdlTransactionTest {

    private fun openDb(): Pair<ReadWriteDatabase, java.io.File> {
        val context = RuntimeEnvironment.getApplication()
        val path = context.getDatabasePath("robolectric-ddl.db").absolutePath
        return ReadWriteDatabase(
            connection = openConnection(path),
            version = 1,
            onDatabaseCreate = {},
            onCreate = {},
            onClose = {},
        ) to context.getDatabasePath("robolectric-ddl.db")
    }

    @Test
    fun createTableInsideTransactionIsPersisted() {
        val (db, _) = openDb()
        try {
            runBlocking {
                db.transaction {
                    db.execSQL("CREATE TABLE t_robo_tx (id INTEGER PRIMARY KEY);")
                }
            }
            val count = runBlocking { db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='t_robo_tx';").first().values.values.first() as Long }
            assertEquals(1L, count, "CREATE TABLE inside a committed transaction must persist")
        } finally {
            db.close()
        }
    }

    @Test
    fun createTableInsideTransactionRollsBack() {
        val (db, _) = openDb()
        try {
            runBlocking {
                try {
                    db.transaction {
                        db.execSQL("CREATE TABLE t_robo_tx_rollback (id INTEGER PRIMARY KEY);")
                        error("force rollback")
                    }
                } catch (_: IllegalStateException) {
                    // 预期值
                    // expected
                }
            }
            val count = runBlocking { db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='t_robo_tx_rollback';").first().values.values.first() as Long }
            assertEquals(0L, count, "CREATE TABLE must be rolled back with the transaction")
        } finally {
            db.close()
        }
    }
}