package com.zxhhyj.storm.crud.interfaces

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.RowBuilder
import com.zxhhyj.storm.dsl.DeleteBuilder
import com.zxhhyj.storm.dsl.InsertBuilder
import com.zxhhyj.storm.dsl.UpdateBuilder
import com.zxhhyj.storm.dsl.UpsertBuilder
import com.zxhhyj.storm.schema.Table

/** 提供给 `transaction { ... }` 块的接收者作用域。 Receiver scope provided to a `transaction { ... }` block. */
@StormDsl
public interface TransactionScope {

    /** 当前嵌套深度（最外层事务为 0）。 Current nesting depth (0 for the outermost transaction). */
    public val depth: Int

    /**
     * 用于限定嵌套事务的保存点名称，最外层事务为空。
     *
     * Savepoint name used to scope nested transactions, empty for the outermost one.
     */
    public val savepointName: String

    /** 已被写入、应在提交时触发观察者的表。 Tables that have been written to and should trigger observers on commit. */
    public val dirtyTables: Set<String>

    /**
     * 插入一行；后端给出时返回其唯一整数主键。
     *
     * Inserts a row and returns its single integer key when available.
     */
    public suspend fun <E : Table> insert(table: E, builder: RowBuilder<E>.() -> Unit): Long?

    /**
     * 返回 [table] 的流式 [InsertBuilder]（提交时触发失效通知）。
     *
     * Returns a fluent [InsertBuilder] for [table] (invalidates on commit).
     */
    public fun <E : Table> insertInto(table: E): InsertBuilder<E>

    /**
     * 用 [builder] 逐行塑形，把 [data] 的每个元素插入 [table]。
     *
     * Inserts each element of [data] into [table] using [builder] to shape each row.
     */
    public suspend fun <T : Table, D> batchInsert(
        table: T,
        data: Iterable<D>,
        builder: RowBuilder<T>.(D) -> Unit,
    )

    /**
     * 用一条语句把预先构造成 map 的 [rows] 插入 [table]。
     *
     * Inserts a list of pre-shaped [rows] into [table] in a single statement.
     */
    public suspend fun <E : Table> batchInsert(
        table: E,
        rows: List<Map<String, *>>,
    ): Long

    /**
     * 以 [table] 开始一次 upsert（提交时触发失效通知）。
     *
     * Starts a new upsert against [table] (invalidates on commit).
     */
    public fun <E : Table> upsert(table: E): UpsertBuilder<E>

    /**
     * 以 [table] 开始一个 `UPDATE` builder（提交时触发失效通知）。
     *
     * Starts an `UPDATE` builder for [table] (invalidates on commit).
     */
    public fun <E : Table> update(table: E): UpdateBuilder<E>

    /**
     * 用 [builder] 产出的值更新 [table] 的每一行。
     *
     * Updates every row of [table] with the values produced by [builder].
     */
    public suspend fun <E : Table> updateAll(
        table: E,
        builder: RowBuilder<E>.() -> Unit,
    ): Long

    /**
     * 以 [table] 开始一个 `DELETE` builder（提交时触发失效通知）。
     *
     * Starts a `DELETE` builder for [table] (invalidates on commit).
     */
    public fun <E : Table> delete(table: E): DeleteBuilder<E>

    /**
     * 删除 [table] 的全部行，并返回删除的行数。
     *
     * Deletes every row from [table] and returns the number of rows removed.
     */
    public suspend fun deleteAll(table: Table): Long

    /**
     * 把 [table] 标记为已写，观察者在提交后收到失效通知。
     *
     * Marks [table] as dirty so observers are notified on commit.
     */
    public suspend fun dirty(table: Table)
}
