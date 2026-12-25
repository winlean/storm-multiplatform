package com.zxhhyj.storm.database.sqlite

import com.zxhhyj.storm.sql.DataType

/**
 * 由 [SQLiteConnection.prepare] 返回的参数化 SQLite 语句。
 *
 * Parameterised SQLite statement returned by [SQLiteConnection.prepare].
 */
public interface SQLiteStatement : AutoCloseable {

    /** 推进游标；仍有行可读时返回 `true`。 Advances the cursor; returns `true` while there is a row to read. */
    public suspend fun stepAsync(): Boolean

    /** 把 SQL `NULL` 绑定到 1 起始的 [index] 占位符。 Binds SQL `NULL` to the placeholder at the 1-based [index]. */
    public fun bindNull(index: Int)

    /** 把 64 位整数绑定到 1 起始的 [index] 占位符。 Binds a 64-bit integer to the placeholder at the 1-based [index]. */
    public fun bindLong(index: Int, value: Long)

    /**
     * 把 64 位浮点数绑定到 1 起始的 [index] 占位符。
     *
     * Binds a 64-bit floating-point value to the placeholder at the 1-based [index].
     */
    public fun bindDouble(index: Int, value: Double)

    /** 把 UTF-8 字符串绑定到 1 起始的 [index] 占位符。 Binds a UTF-8 string to the placeholder at the 1-based [index]. */
    public fun bindText(index: Int, value: String)

    /** 把二进制数据绑定到 1 起始的 [index] 占位符。 Binds a binary blob to the placeholder at the 1-based [index]. */
    public fun bindBlob(index: Int, value: ByteArray)

    /** 返回当前结果集的列数。 Returns the number of columns in the current result set. */
    public fun getColumnCount(): Int

    /** 返回 0 起始的 [index] 列的列名。 Returns the name of the column at the 0-based [index]. */
    public fun getColumnName(index: Int): String

    /**
     * 返回 0 起始的 [index] 列的 SQLite 存储类型。
     *
     * Returns the SQLite storage type of the column at the 0-based [index].
     */
    public fun getColumnType(index: Int): DataType

    /** 把 0 起始的 [index] 列读成 64 位整数。 Reads the column at the 0-based [index] as a 64-bit integer. */
    public fun getLong(index: Int): Long

    /**
     * 把 0 起始的 [index] 列读成 64 位浮点数。
     *
     * Reads the column at the 0-based [index] as a 64-bit floating-point value.
     */
    public fun getDouble(index: Int): Double

    /** 把 0 起始的 [index] 列读成 UTF-8 字符串。 Reads the column at the 0-based [index] as a UTF-8 string. */
    public fun getText(index: Int): String

    /** 把 0 起始的 [index] 列读成二进制数据。 Reads the column at the 0-based [index] as a binary blob. */
    public fun getBlob(index: Int): ByteArray

    /** 把 0 起始的 [index] 列读成 32 位整数。 Reads the column at the 0-based [index] as a 32-bit integer. */
    public fun getInt(index: Int): Int

    /** 返回 0 起始的 [index] 列是否为 SQL `NULL`。 Returns whether the column at the 0-based [index] is SQL `NULL`. */
    public fun isNull(index: Int): Boolean

    /** 清除此前绑定的全部参数。 Clears every previously bound parameter. */
    public fun clearBindings()
}
