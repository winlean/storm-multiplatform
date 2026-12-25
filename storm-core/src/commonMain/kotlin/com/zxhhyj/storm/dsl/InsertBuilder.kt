package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.RowBuilder
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.notifyTableChangeIfSupported
import com.zxhhyj.storm.internal.toStorageValue
import com.zxhhyj.storm.internal.typedParam
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn
import com.zxhhyj.storm.sql.InsertStmt
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.Statement
import kotlinx.coroutines.withContext
import com.zxhhyj.storm.dsl.toResultSet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/** `INSERT` 语句的链式构造器。 Fluent builder for an `INSERT` statement. */
@StormDsl
public class InsertBuilder<E : Table> internal constructor(
    /** 执行该语句的数据库。 Database the statement runs against. */
    public val targetDatabase: ReadWriteDatabase,
    /** 该语句插入数据的目标表。 Table the statement inserts into. */
    public val targetTable: E,
) {

    private suspend fun markTableWritten() {
        targetDatabase.notifyTableChangeIfSupported(targetTable.tableName)
    }

    private var rowsList: List<List<Pair<String, SqlNode>>>? = null
    private var selectSource: QueryBuilder<*>? = null
    private var returningCols: List<SqlNode.Ident>? = null

    /** 通过 [block] 提供一行值。 Provides a single row of values via [block]. */
    public fun values(block: RowBuilder<E>.() -> Unit): InsertBuilder<E> {
        values(listOf(block))
        return this
    }

    /** 提供多行值，每个块对应一行。 Provides multiple rows of values, one block per row. */
    public fun values(
        vararg blocks: RowBuilder<E>.() -> Unit,
    ): InsertBuilder<E> = values(blocks.toList())

    /** 以构造器块列表的形式提供多行值。 Provides multiple rows of values as a list of builder blocks. */
    public fun values(
        blocks: List<RowBuilder<E>.() -> Unit>,
    ): InsertBuilder<E> {
        require(blocks.isNotEmpty()) {
            "InsertBuilder.values { …} requires at least one row"
        }
        val built = blocks.map { block ->
            RowBuilder<E>().apply(block).build().entries.map { entry ->
                val column = targetTable.columns[entry.key]
                    ?: error("Column '${entry.key}' does not exist on table '${targetTable.tableName}'")
                entry.key to typedParam(targetDatabase.dialect, column, toStorageValue(column, entry.value))
            }
        }
        val firstKeys = built.first().map { it.first }
        built.forEachIndexed { idx, row ->
            val keys = row.map { it.first }
            if (keys != firstKeys) {
                throw IllegalArgumentException(
                    "Row at index $idx has different key order ($keys) than the first row " +
                            "($firstKeys). All rows in a batch insert must list the same columns " +
                            "in the same order; this guarantees the rendered VALUES tuples map " +
                            "to the right columns. Reorder the row block or call " +
                            "normalizeRowToTableOrder(...) before passing to values(...)."
                )
            }
        }
        rowsList = built
        selectSource = null
        return this
    }

    /**
     * 返回一个 [RowBuilder] 块，它按表声明的列顺序重排 [block] 中的列。
     *
     * Returns a [RowBuilder] block that reorders the columns of [block]
     * to follow the declared table order.
     */
    @Suppress("UNCHECKED_CAST")
    public fun normalizeRowToTableOrder(
        block: RowBuilder<E>.() -> Unit,
    ): RowBuilder<E>.() -> Unit {
        val raw = RowBuilder<E>().apply(block).build()
        val ordered = LinkedHashMap<String, Any?>()
        for (col in targetTable.columns.values) {
            if (raw.containsKey(col.fieldName)) {
                ordered[col.fieldName] = raw[col.fieldName]
            }
        }
        for (entry in raw) {

            if (!ordered.containsKey(entry.key)) {
                ordered[entry.key] = entry.value
            }
        }
        val schema = targetTable.columns
        return {
            for ((fieldName, value) in ordered) {
                val col = schema[fieldName] ?: continue
                @Suppress("UNCHECKED_CAST")
                this[col as TableColumn<E, Any?, *>] = value
            }
        }
    }

    /** 使用 [source] 将数据来源切换为 `INSERT ... SELECT`。 Switches the source to `INSERT ... SELECT` using [source]. */
    public fun select(source: QueryBuilder<*>): InsertBuilder<E> {
        selectSource = source
        rowsList = null
        return this
    }

    /** 请求在插入后 `RETURNING` 指定的 [columns]。 Requests `RETURNING` of the given [columns] after insertion. */
    public fun returning(vararg columns: TableColumn<E, *, *>): InsertBuilder<E> {
        returningCols = columns.map { SqlNode.Ident(it.fieldName) }
        return this
    }

    /** 执行一次插入，并在可用时返回其整数主键。 Executes one insert and returns its integer key when available. */
    public suspend fun execute(): Long? {
        check(returningCols.isNullOrEmpty()) { "Use executeReturning() when RETURNING is requested." }
        checkSingleRow()
        return withContext(targetDatabase.ioContext) {
            val frag = render()
            targetDatabase.insertReturningId(frag.sql, frag.args, targetTable)
        }
    }

    private fun checkSingleRow() {
        if (selectSource != null) {
            throw IllegalStateException(
                "execute() cannot be used with INSERT …SELECT … " +
                        "use executeRowCount() instead."
            )
        }
        val rows = rowsList
        if (rows != null && rows.size > 1) {
            throw IllegalStateException(
                "execute() cannot be used with multi-row inserts " +
                        "(${rows.size} rows were provided); " +
                        "use executeRowCount() to get the affected row count."
            )
        }
    }

    /** 执行带 `RETURNING` 的插入，并逐行产出被插入的行。 Executes the insert with `RETURNING` and yields each inserted row. */
    public suspend fun executeReturning(): List<QueryBuilder.ResultSet> =
        withContext(targetDatabase.ioContext) {
            checkSingleRow()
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
     * 执行带 `RETURNING` 的插入并返回第一行，没有则返回 `null`。
     *
     * Executes the insert with `RETURNING` and returns the first row, or `null`.
     */
    public suspend fun executeReturningFirst(): QueryBuilder.ResultSet? =
        executeReturning().firstOrNull()

    /**
     * 执行插入并返回受影响的行数（用于多行插入或 `SELECT` 数据来源）。
     *
     * Executes the insert and returns the affected row count (use for multi-row or `SELECT` sources).
     */
    public suspend fun executeRowCount(): Long = withContext(targetDatabase.ioContext) {
        check(returningCols.isNullOrEmpty()) { "Use executeReturning() when RETURNING is requested." }
        val frag = render()
        targetDatabase.execSQL(frag.sql, frag.args, listOf(targetTable))
    }

    private fun render(): SqlFragment {
        val source = selectSource
        val rows = rowsList
        val stmt = when {
            source != null -> InsertStmt(
                table = SqlNode.Ident(targetTable.tableName),
                columns = source.selectColumns.map { SqlNode.Ident(it.fieldName) },
                source = Statement.InsertSource.Select(source.buildSelectStmt()),
                onConflict = null,
                returning = returningCols,
            )

            rows != null -> {
                val firstRow = rows.first()
                InsertStmt(
                    table = SqlNode.Ident(targetTable.tableName),
                    columns = firstRow.map { SqlNode.Ident(it.first) },
                    source = Statement.InsertSource.Values(rows.map { row -> row.map { it.second } }),
                    onConflict = null,
                    returning = returningCols,
                )
            }

            else -> error("InsertBuilder.execute() called without values { …} or select(…")
        }
        return Renderer.renderInsert(targetDatabase.dialect, Normalizer.normalize(stmt))
    }
}
