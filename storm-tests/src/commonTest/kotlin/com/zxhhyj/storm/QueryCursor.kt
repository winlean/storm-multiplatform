package com.zxhhyj.storm

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.driver.SqlRow
import kotlinx.coroutines.flow.toList

/**
 * 测试内部基于 [Database.fetch] 的游标适配器。
 * 测试套件最初是针对旧的 `prepare()` / `step()` 接口写的。在这里保留那套形态，
 * 使得测试可以继续断言相同的 SQL 结果，而生产路径已经改走传输无关的驱动 SPI，
 * 不再暴露游标。
 *
 * Test-local cursor adapter over [Database.fetch].
 *
 * The suite was written against the old `prepare()` / `step()` surface. Keeping
 * that shape here lets the tests keep asserting the same SQL results while the
 * production path goes through the transport-neutral driver SPI and no longer
 * exposes a cursor at all.
 */
internal class QueryCursor(private val rows: List<SqlRow>) : AutoCloseable {

    private var index = -1

    fun step(): Boolean = ++index < rows.size

    fun getLong(column: Int): Long = rows[index].value(column) as Long

    fun getText(column: Int): String = rows[index].value(column) as String

    fun getDouble(column: Int): Double = rows[index].value(column) as Double

    fun getBlob(column: Int): ByteArray = rows[index].value(column) as ByteArray

    fun isNull(column: Int): Boolean = rows[index].value(column) == null

    fun columnCount(): Int = rows.firstOrNull()?.columnCount() ?: 0

    fun columnName(column: Int): String = rows[index].columnName(column)

    override fun close() = Unit
}

/**
 * 把 [sql] 物化为 [QueryCursor]。
 *
 * Materialises [sql] into a [QueryCursor].
 */
internal suspend fun Database.prepare(
    sql: String,
    args: List<Any?> = emptyList(),
): QueryCursor = QueryCursor(fetch(sql, args).toList())
