package com.zxhhyj.storm.driver

/**
 * 结果集中的一行，按列位置访问。
 *
 * [SqlRow] 是快照：驱动在把当前行交给收集器之前就已物化，因此游标移走后值仍可读取。
 * 这正是嵌入式游标驱动与客户端/服务端驱动（后者根本没有游标）能满足同一契约的原因。
 *
 * One row of a result set, addressed by column position.
 *
 * A [SqlRow] is a snapshot: drivers materialise the current row before handing
 * it to the collector, so the values stay readable after the cursor has moved
 * on. This is what lets an embedded cursor driver and a client/server driver
 * (which has no cursor at all) satisfy the same contract.
 */
public interface SqlRow {

    /** 本行的列数。 Number of columns in this row. */
    public fun columnCount(): Int

    /** 后端报告的 [index] 列名。 Name of the column at [index], as reported by the backend. */
    public fun columnName(index: Int): String

    /**
     * [index] 处按后端自然表示形式返回的值：`Long`、`Double`、`String`、`ByteArray` 或 `null`。
     *
     * Value at [index], in the backend's natural representation:
     * `Long`, `Double`, `String`, `ByteArray`, or `null`.
     */
    public fun value(index: Int): Any?
}
