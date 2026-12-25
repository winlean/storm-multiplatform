package com.zxhhyj.storm

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.sql.DataType

/** 由 AndroidX SQLite 驱动支撑的 [SQLiteStatement]。 [SQLiteStatement] backed by an AndroidX SQLite driver. */
public class AndroidXSQLiteStatement(private val sqliteStatement: androidx.sqlite.SQLiteStatement) :
    SQLiteStatement {

    public override fun bindBlob(index: Int, value: ByteArray) {
        sqliteStatement.bindBlob(index, value)
    }

    public override fun bindDouble(index: Int, value: Double) {
        sqliteStatement.bindDouble(index, value)
    }

    public override fun bindLong(index: Int, value: Long) {
        sqliteStatement.bindLong(index, value)
    }

    public override fun bindText(index: Int, value: String) {
        sqliteStatement.bindText(index, value)
    }

    public override fun bindNull(index: Int) {
        sqliteStatement.bindNull(index)
    }

    public override fun getBlob(index: Int): ByteArray {
        return sqliteStatement.getBlob(index)
    }

    public override fun getDouble(index: Int): Double {
        return sqliteStatement.getDouble(index)
    }

    public override fun getLong(index: Int): Long {
        return sqliteStatement.getLong(index)
    }

    public override fun getInt(index: Int): Int {
        return sqliteStatement.getLong(index).toInt()
    }

    public override fun getText(index: Int): String {
        return sqliteStatement.getText(index)
    }

    public override fun isNull(index: Int): Boolean {
        return sqliteStatement.isNull(index)
    }

    public override fun getColumnCount(): Int {
        return sqliteStatement.getColumnCount()
    }

    public override fun getColumnName(index: Int): String {
        return sqliteStatement.getColumnName(index)
    }

    public override fun getColumnType(index: Int): DataType {
        return when (sqliteStatement.getColumnType(index)) {
            SQLITE_DATA_INTEGER -> DataType.INTEGER
            SQLITE_DATA_FLOAT -> DataType.REAL
            SQLITE_DATA_TEXT -> DataType.TEXT
            SQLITE_DATA_BLOB -> DataType.BLOB
            SQLITE_DATA_NULL -> DataType.NULL
            else -> throw RuntimeException("Unknown DataType, index: $index")
        }
    }

    public override suspend fun stepAsync(): Boolean {
        return sqliteStatement.platformStep()
    }

    public override fun clearBindings() {
        sqliteStatement.clearBindings()
    }

    public override fun close() {
        sqliteStatement.close()
    }
}

internal expect suspend fun androidx.sqlite.SQLiteStatement.platformStep(): Boolean
