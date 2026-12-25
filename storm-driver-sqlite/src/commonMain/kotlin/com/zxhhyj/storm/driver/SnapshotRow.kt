package com.zxhhyj.storm.driver

/**
 * 基于已物化值的不可变 [SqlRow]。
 *
 * 驱动在产出每一行之前先构造一个快照，因此行交给收集方之后，即使游标继续推进
 * （或连接被复用），值依然有效。
 *
 * Immutable [SqlRow] over materialised values.
 *
 * Drivers build one per row before emitting it, so the values survive the
 * cursor advancing (or the connection being reused) after the row is handed
 * to the collector.
 */
internal class SnapshotRow(
    private val names: List<String>,
    private val values: List<Any?>,
) : SqlRow {

    override fun columnCount(): Int = values.size

    override fun columnName(index: Int): String = names[index]

    override fun value(index: Int): Any? = values[index]
}
