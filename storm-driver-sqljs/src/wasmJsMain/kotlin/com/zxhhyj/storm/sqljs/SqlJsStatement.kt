package com.zxhhyj.storm.sqljs

import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.sql.DataType

/** [SQLiteStatement] 的 sql.js 实现；句柄由 [SqlJsBridge] 持有。 */
public class SqlJsStatement internal constructor(private val handle: Int) : SQLiteStatement {

    override suspend fun stepAsync(): Boolean = SqlJsBridge.step(handle)

    override fun bindNull(index: Int): Unit = SqlJsBridge.bindNull(handle, index - 1)
    override fun bindLong(index: Int, value: Long): Unit = SqlJsBridge.bindLong(handle, index - 1, value)
    override fun bindDouble(index: Int, value: Double): Unit = SqlJsBridge.bindDouble(handle, index - 1, value)
    override fun bindText(index: Int, value: String): Unit = SqlJsBridge.bindText(handle, index - 1, value)
    override fun bindBlob(index: Int, value: ByteArray): Unit =
        jsBindBlob(handle, index - 1, value.joinToString(","))

    override fun getColumnCount(): Int = SqlJsBridge.columnCount(handle)
    override fun getColumnName(index: Int): String = SqlJsBridge.columnName(handle, index)

    override fun getColumnType(index: Int): DataType = when (SqlJsBridge.columnKind(handle, index)) {
        0 -> DataType.NULL
        1 -> DataType.INTEGER
        2 -> DataType.REAL
        3 -> DataType.TEXT
        else -> DataType.BLOB
    }

    override fun getLong(index: Int): Long = SqlJsBridge.columnLong(handle, index).toLong()
    override fun getDouble(index: Int): Double = SqlJsBridge.columnDouble(handle, index)
    override fun getText(index: Int): String = SqlJsBridge.columnText(handle, index)
    override fun getInt(index: Int): Int = SqlJsBridge.columnLong(handle, index).toInt()

    override fun getBlob(index: Int): ByteArray {
        val size = jsBlobLength(handle, index)
        return ByteArray(size) { jsBlobByte(handle, index, it).toByte() }
    }

    override fun isNull(index: Int): Boolean = SqlJsBridge.columnKind(handle, index) == 0

    /** sql.js 的语句复用时绑定值会保留，这里显式清空以满足契约。 */
    override fun clearBindings(): Unit = SqlJsBridge.reset(handle)

    override fun close(): Unit = SqlJsBridge.free(handle)
}
