package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.notifyTableChangeIfSupported
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.DeleteStmt
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlNode
import kotlinx.coroutines.withContext
import com.zxhhyj.storm.dsl.toResultSet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/** `DELETE` 语句的链式构造器。 Fluent builder for a `DELETE` statement. */
@StormDsl
public class DeleteBuilder<E : Table> internal constructor(
    /** 执行该语句的数据库。 Database the statement runs against. */
    public val targetDatabase: ReadWriteDatabase,
    /** 该语句删除数据的目标表。 Table the statement deletes from. */
    public val targetTable: E,
) {

    private suspend fun markTableWritten() {
        targetDatabase.notifyTableChangeIfSupported(targetTable.tableName)
    }

    private var whereNode: SqlNode? = null
    private var returningCols: List<SqlNode.Ident>? = null
    private val orderByNodes: MutableList<SqlNode.OrderByItem> = mutableListOf()
    private var limitN: Int? = null

    /** 通过 [block] 设置 `WHERE` 子句（只能调用一次）。 Sets the `WHERE` clause via [block] (may only be called once). */
    public fun where(block: E.() -> ConditionalExpression): DeleteBuilder<E> {
        check(whereNode == null) {
            "where { ... } may only be called once per DeleteBuilder. " +
                    "Combine multiple conditions with `and` / `or` inside a single block."
        }
        whereNode = block(targetTable).node
        return this
    }

    /** 请求在删除后 `RETURNING` 指定的 [columns]。 Requests `RETURNING` of the given [columns] after deletion. */
    public fun returning(vararg columns: TableColumn<E, *, *>): DeleteBuilder<E> {
        returningCols = columns.map { SqlNode.Ident(it.fieldName) }
        return this
    }

    /** 对本次 `DELETE` 命中的行排序。 Orders the rows targeted by this `DELETE`. */
    public fun orderBy(column: Column<*, *>, order: SortOrder = SortOrder.ASC): DeleteBuilder<E> {
        orderByNodes += SqlNode.OrderByItem(
            column.toIdent(),
            if (order == SortOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC,
        )
        return this
    }

    /** 限制删除的行数（SQLite 的 `DELETE ... LIMIT`）。 Caps the number of rows deleted (SQLite `DELETE ... LIMIT`). */
    public fun limit(count: Int): DeleteBuilder<E> {
        require(targetDatabase.dialect.supports(SqlFeature.UpdateDeleteLimit)) {
            "DELETE … LIMIT is not supported by dialect '${targetDatabase.dialect.name}'."
        }
        limitN = count
        return this
    }

    /** 执行删除并返回受影响的行数。 Executes the delete and returns the affected row count. */
    public suspend fun execute(): Long = withContext(targetDatabase.ioContext) {
        check(returningCols.isNullOrEmpty()) { "Use executeReturning() when RETURNING is requested." }
        requirePrimaryKeyForUnboundedDelete(whereNode)
        val frag = render()
        val count = targetDatabase.execSQL(frag.sql, frag.args, listOf(targetTable))
        markTableWritten()
        count
    }

    /** 执行带 `RETURNING` 的删除，并逐行产出被删除的行。 Executes the delete with `RETURNING` and yields each deleted row. */
    public suspend fun executeReturning(): List<QueryBuilder.ResultSet> =
        withContext(targetDatabase.ioContext) {
            requirePrimaryKeyForUnboundedDelete(whereNode)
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
     * 执行带 `RETURNING` 的删除并返回第一行，没有则返回 `null`。
     *
     * Executes the delete with `RETURNING` and returns the first row, or `null`.
     */
    public suspend fun executeReturningFirst(): QueryBuilder.ResultSet? =
        executeReturning().firstOrNull()

    /** 删除 [targetTable] 中的所有行并返回受影响的行数。 Deletes every row in [targetTable] and returns the affected row count. */
    public suspend fun deleteAll(): Long = withContext(targetDatabase.ioContext) {
        requirePrimaryKeyForUnboundedDelete(null)
        val stmt = DeleteStmt(
            table = SqlNode.Ident(targetTable.tableName),
            where = null,
            returning = null,
        )
        val frag = Renderer.renderDelete(targetDatabase.dialect, Normalizer.normalize(stmt))
        val count = targetDatabase.execSQL(frag.sql, frag.args, listOf(targetTable))
        markTableWritten()
        count
    }

    private fun requirePrimaryKeyForUnboundedDelete(whereClause: SqlNode?) {
        if (whereClause != null) return
        val hasPrimaryKey = targetTable.columns.values.any { it.isPrimaryKey }
        if (!hasPrimaryKey) {
            throw IllegalStateException(
                "DELETE without a WHERE clause is disabled on a table without " +
                        "a primary key — there is no rowid to refer back to for " +
                        "recovery. Add a WHERE clause (`where { … }`) or a primary " +
                        "key to the table."
            )
        }
    }

    private fun render(): com.zxhhyj.storm.sql.SqlFragment {
        val stmt = DeleteStmt(
            table = SqlNode.Ident(targetTable.tableName),
            where = whereNode,
            orderBy = orderByNodes.toList(),
            limit = limitN?.let { SqlNode.LiteralT.Integer(it.toLong()) },
            returning = returningCols,
        )
        return Renderer.renderDelete(targetDatabase.dialect, Normalizer.normalize(stmt))
    }
}
