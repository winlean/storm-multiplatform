package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.RowBuilder
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.notifyTableChangeIfSupported
import com.zxhhyj.storm.internal.toStorageValue
import com.zxhhyj.storm.internal.typedParam
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.UpdateStmt
import kotlinx.coroutines.withContext
import com.zxhhyj.storm.dsl.toResultSet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/** `UPDATE` 语句的链式构造器。 Fluent builder for an `UPDATE` statement. */
@StormDsl
public class UpdateBuilder<E : Table> internal constructor(
    /** 执行该语句的数据库。 Database the statement runs against. */
    public val targetDatabase: ReadWriteDatabase,
    /** 该语句更新的目标表。 Table the statement updates. */
    public val targetTable: E,
) {

    private suspend fun markTableWritten() {
        targetDatabase.notifyTableChangeIfSupported(targetTable.tableName)
    }

    private val setEntries: MutableList<Pair<SqlNode.Ident, SqlNode>> = mutableListOf()
    private var whereNode: SqlNode? = null
    private var returningCols: List<SqlNode.Ident>? = null
    private var setCalled: Boolean = false
    private val orderByNodes: MutableList<SqlNode.OrderByItem> = mutableListOf()
    private var limitN: Int? = null

    /**
     * 收集列的赋值。[block] 运行在一个 [RowBuilder] 上，它把每个 `列引用到值`
     * 存为 `String` 到 `Any?` 的映射。执行时，匹配列的 [save] lambda 会把值
     * 转换为 SQLite 的存储类型。
     *
     * **单次调用约定。** 每个构造器最多只能调用一次。要更新多个列，请把所有
     * 赋值放在同一个块内，每行一个。过去两次调用 `set { ... }` 会静默拼接成
     * `SET a=1, a=2, b=1, b=2`（SQLite 取最右边的值，但 SQL 文本中会留下重复的
     * `SET` 条目）；现在第二次调用会立即抛出异常。
     *
     * **允许块内覆盖。** 在同一个块内两次写入同一列时，[RowBuilder] 的底层
     * 映射会保留最后一个值。
     *
     * Collects column assignments. [block] is run on a [RowBuilder] that
     * stores each `col ref to value` as a `String → Any?` entry. At
     * execution time the matching column's [save] lambda converts the value
     * to the SQLite storage type.
     *
     * **Single-call contract.** May be called at most once per builder.
     * To update multiple columns, place every assignment inside the same
     * block, one per line. Two separate `set { ... }` calls used to silently
     * concatenate into `SET a=1, a=2, b=1, b=2` (SQLite taking the rightmost
     * value but leaving redundant `SET` entries in the SQL text); now the
     * second call throws immediately.
     *
     * **Intra-block overwrite is allowed.** Writing the same column twice
     * inside one block keeps the last value via [RowBuilder]'s backing map.
     *
     * @throws IllegalStateException 同一构造器多次调用 `set { ... }` 时抛出。 / if `set { ... }` is called more than once.
     */
    public fun set(block: RowBuilder<E>.() -> Unit): UpdateBuilder<E> {
        check(!setCalled) {
            "set { ... } may only be called once per UpdateBuilder. " +
                    "Combine all column assignments into a single block, one per line."
        }
        setCalled = true
        val built = RowBuilder<E>().apply(block).build()
        for ((name, value) in built) {
            val column = targetTable.columns[name]
                ?: error("Column '$name' does not exist on table '${targetTable.tableName}'")
            val stored = toStorageValue(column, value)
            setEntries += SqlNode.Ident(name) to typedParam(targetDatabase.dialect, column, stored)
        }
        return this
    }

    /** 通过 [block] 设置 `WHERE` 子句（只能调用一次）。 Sets the `WHERE` clause via [block] (may only be called once). */
    public fun where(block: E.() -> ConditionalExpression): UpdateBuilder<E> {
        check(whereNode == null) {
            "where { ... } may only be called once per UpdateBuilder. " +
                    "Combine multiple conditions with `and` / `or` inside a single block."
        }
        whereNode = block(targetTable).node
        return this
    }

    /** 请求在更新后 `RETURNING` 指定的 [columns]。 Requests `RETURNING` of the given [columns] after the update. */
    public fun returning(vararg columns: TableColumn<E, *, *>): UpdateBuilder<E> {
        returningCols = columns.map { SqlNode.Ident(it.fieldName) }
        return this
    }

    /** 对本次 `UPDATE` 命中的行排序。 Orders the rows targeted by this `UPDATE`. */
    public fun orderBy(column: Column<*, *>, order: SortOrder = SortOrder.ASC): UpdateBuilder<E> {
        orderByNodes += SqlNode.OrderByItem(
            column.toIdent(),
            if (order == SortOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC,
        )
        return this
    }

    /** 限制更新的行数（SQLite 的 `UPDATE ... LIMIT`）。 Caps the number of rows updated (SQLite `UPDATE ... LIMIT`). */
    public fun limit(count: Int): UpdateBuilder<E> {
        require(targetDatabase.dialect.supports(SqlFeature.UpdateDeleteLimit)) {
            "UPDATE … LIMIT is not supported by dialect '${targetDatabase.dialect.name}'."
        }
        limitN = count
        return this
    }

    /** 执行更新并返回受影响的行数。 Executes the update and returns the affected row count. */
    public suspend fun execute(): Long = withContext(targetDatabase.ioContext) {
        check(returningCols.isNullOrEmpty()) { "Use executeReturning() when RETURNING is requested." }
        val frag = render()
        val count = targetDatabase.execSQL(frag.sql, frag.args, listOf(targetTable))
        markTableWritten()
        count
    }

    /** 执行带 `RETURNING` 的更新，并逐行产出被更新的行。 Executes the update with `RETURNING` and yields each updated row. */
    public suspend fun executeReturning(): List<QueryBuilder.ResultSet> =
        withContext(targetDatabase.ioContext) {
            val cols = returningCols
            if (cols.isNullOrEmpty()) return@withContext emptyList()
            val frag = render()
            val rows = targetDatabase.fetch(frag.sql, frag.args)
                .map { it.toResultSet() }
                .toList()
            markTableWritten()
            rows
        }

    /**
     * 执行带 `RETURNING` 的更新并返回第一行，没有则返回 `null`。
     *
     * Executes the update with `RETURNING` and returns the first row, or `null`.
     */
    public suspend fun executeReturningFirst(): QueryBuilder.ResultSet? =
        executeReturning().firstOrNull()

    private fun render(): com.zxhhyj.storm.sql.SqlFragment {
        if (setEntries.isEmpty()) {
            throw IllegalStateException(
                "UpdateBuilder requires at least one column assignment in set { … } before execute()."
            )
        }
        val stmt = UpdateStmt(
            table = SqlNode.Ident(targetTable.tableName),
            sets = setEntries.toList(),
            where = whereNode,
            orderBy = orderByNodes.toList(),
            limit = limitN?.let { SqlNode.LiteralT.Integer(it.toLong()) },
            returning = returningCols,
        )
        return Renderer.renderUpdate(targetDatabase.dialect, Normalizer.normalize(stmt))
    }
}
