@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import android.database.sqlite.SQLiteDatabase
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.database.sqlite.requireNoSQLiteReturning

/**
 * 由 Android 框架自带 SQLite 支撑的 [SQLiteConnection] 实现。
 *
 * [SQLiteConnection] implementation backed by the Android framework's SQLite.
 */
public class AndroidSQLiteConnection internal constructor(
    private val db: SQLiteDatabase,
) : SQLiteConnection {

    public override val requiresThreadAffinity: Boolean get() = true
    public override val hasConnectionPool: Boolean get() = true

    public override fun inTransaction(): Boolean = db.inTransaction()

    public override suspend fun setForeignKeysEnabled(enabled: Boolean) {
        db.setForeignKeyConstraintsEnabled(enabled)
    }

    public override suspend fun executeAsync(sql: String) {
        requireNoSQLiteReturning(sql)
        when (sql) {
            "BEGIN IMMEDIATE TRANSACTION;" -> db.beginTransactionNonExclusive()
            "BEGIN TRANSACTION;" -> db.beginTransactionNonExclusive()
            "END TRANSACTION;" -> {
                db.setTransactionSuccessful()
                db.endTransaction()
            }
            "ROLLBACK TRANSACTION;" -> db.endTransaction()
            else -> db.execSQL(sql)
        }
    }

    public override suspend fun prepareAsync(sql: String): SQLiteStatement =
        AndroidSQLiteStatement(db, sql)

    public override fun close() {
        db.close()
    }
}

/**
 * 用 Android 平台驱动打开（或新建）[path] 处的 SQLite 数据库文件。
 *
 * Opens (or creates) a SQLite database file at [path] using the Android platform driver.
 */
public fun openConnection(path: String): AndroidSQLiteConnection =
    AndroidSQLiteConnection(
        SQLiteDatabase.openOrCreateDatabase(path, null)
    )
