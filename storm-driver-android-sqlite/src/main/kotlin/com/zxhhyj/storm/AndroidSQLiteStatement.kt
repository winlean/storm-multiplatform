@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.database.sqlite.requireNoSQLiteReturning
import com.zxhhyj.storm.database.sqlite.sqliteStatementCommand
import com.zxhhyj.storm.sql.DataType
import android.database.sqlite.SQLiteStatement as PlatformStatement

/**
 * 由 Android 框架 `SQLiteDatabase` 支撑的 [SQLiteStatement]。
 *
 * [SQLiteStatement] backed by an Android framework `SQLiteDatabase`.
 */
public class AndroidSQLiteStatement(
    private val db: SQLiteDatabase,
    private val sql: String,
) : SQLiteStatement {

    init {
        requireNoSQLiteReturning(sql)
    }

    private val isRead = sqliteStatementCommand(sql) in setOf("SELECT", "WITH", "PRAGMA", "VALUES", "EXPLAIN")
    private val bindings = mutableMapOf<Int, Any?>()
    private var dml: PlatformStatement? = null
    private var cursor: Cursor? = null

    private fun bind(index: Int, value: Any?) {
        require(index > 0) { "Bind indexes are 1-based" }
        bindings[index] = value
    }

    public override fun bindBlob(index: Int, value: ByteArray): Unit = bind(index, value)
    public override fun bindDouble(index: Int, value: Double): Unit = bind(index, value)
    public override fun bindLong(index: Int, value: Long): Unit = bind(index, value)
    public override fun bindText(index: Int, value: String): Unit = bind(index, value)
    public override fun bindNull(index: Int): Unit = bind(index, null)

    private fun requireCursor(): Cursor = cursor
        ?: error("step() has not been called yet — call step() before reading columns")

    public override fun getBlob(index: Int): ByteArray = requireCursor().getBlob(index)

    public override fun getDouble(index: Int): Double = requireCursor().getDouble(index)

    public override fun getLong(index: Int): Long = requireCursor().getLong(index)

    public override fun getInt(index: Int): Int = requireCursor().getInt(index)

    public override fun getText(index: Int): String = requireCursor().getString(index)

    public override fun isNull(index: Int): Boolean = requireCursor().isNull(index)

    public override fun getColumnCount(): Int = requireCursor().columnCount

    public override fun getColumnName(index: Int): String = requireCursor().getColumnName(index)

    public override fun getColumnType(index: Int): DataType =
        when (requireCursor().getType(index)) {
            Cursor.FIELD_TYPE_INTEGER -> DataType.INTEGER
            Cursor.FIELD_TYPE_FLOAT -> DataType.REAL
            Cursor.FIELD_TYPE_STRING -> DataType.TEXT
            Cursor.FIELD_TYPE_BLOB -> DataType.BLOB
            Cursor.FIELD_TYPE_NULL -> DataType.NULL
            else -> throw IllegalStateException("Unknown column type at index $index")
        }

    public override suspend fun stepAsync(): Boolean {
        if (isRead) {
            if (cursor == null) {
                cursor = db.rawQueryWithFactory(
                    { _, cursorDriver, editTable, query ->
                        bindValues(checkNotNull(query))
                        SQLiteCursor(cursorDriver, editTable, query)
                    },
                    sql,
                    null,
                    "",
                )
            }
            return checkNotNull(cursor).moveToNext()
        }

        val compiled = dml ?: db.compileStatement(sql).also { dml = it }
        compiled.clearBindings()
        bindValues(compiled)
        compiled.execute()
        return false
    }

    private fun bindValues(program: SQLiteProgram) {
        for ((index, value) in bindings) {
            when (value) {
                null -> program.bindNull(index)
                is Long -> program.bindLong(index, value)
                is Double -> program.bindDouble(index, value)
                is String -> program.bindString(index, value)
                is ByteArray -> program.bindBlob(index, value)
                else -> error("Unsupported bind type at position $index: ${value::class}")
            }
        }
    }

    public override fun clearBindings() {
        bindings.clear()
        dml?.clearBindings()
        resetCursor()
    }

    public override fun close() {
        dml?.close()
        dml = null
        resetCursor()
    }

    /** 游标释放本身是同步的；[reset] 只是因为接口统一成挂起。 */
    private fun resetCursor() {
        cursor?.close()
        cursor = null
    }
}
