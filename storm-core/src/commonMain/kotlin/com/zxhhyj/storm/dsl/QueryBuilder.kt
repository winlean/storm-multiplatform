package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.sql.CompoundSelect
import com.zxhhyj.storm.sql.Cte
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.FromClause
import com.zxhhyj.storm.sql.JoinClause
import com.zxhhyj.storm.sql.JoinKind
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.NullsOrder
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SelectItem
import com.zxhhyj.storm.sql.SelectStmt
import com.zxhhyj.storm.sql.SetOp
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.Statement
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext

/** [QueryBuilder.orderBy] 使用的排序方向。 Sort direction used by [QueryBuilder.orderBy]. */
public enum class SortOrder { ASC, DESC }

/** `SELECT` 语句的链式构造器。 Fluent builder for a `SELECT` statement. */
@StormDsl
public class QueryBuilder<E : Table> public constructor(
    /** 查询所针对的数据库。 Database the query runs against. */
    public val targetDatabase: Database,
    /** 查询所选取的表。 Table the query selects from. */
    public val targetTable: E,
    /** 该查询投影的列。 Columns projected by the query. */
    public val selectColumns: Collection<Column<*, *>>,
    private val distinct: Boolean = false,
) {

    private val joins: MutableList<JoinClause> = mutableListOf()
    private var frozen: Boolean = false
    private var whereNode: SqlNode? = null
    private var havingNode: SqlNode? = null
    private var limitN: Int? = null
    private var offsetN: Int? = null
    private val orderByNodes: MutableList<SqlNode.OrderByItem> = mutableListOf()
    private val groupByCols: MutableList<Column<*, *>> = mutableListOf()
    private val withClauses: MutableList<Cte> = mutableListOf()
    private val extraSelectColumns: MutableList<SqlNode> = mutableListOf()
    private var distinctFlag: Boolean = distinct
    private var tableAlias: String? = null
    private var compoundSelect: CompoundSelect? = null

    /** 通过 [block] 设置 `WHERE` 子句（只能调用一次）。 Sets the `WHERE` clause via [block] (may only be called once). */
    public fun where(block: E.() -> ConditionalExpression): QueryBuilder<E> {
        checkMutable()
        check(whereNode == null) {
            "where { ... } may only be called once per QueryBuilder. " +
                    "Combine multiple conditions with `and` / `or` inside a single block."
        }
        whereNode = block(targetTable).node
        return this
    }

    /** 按 [column] 以指定的 [order] 排序结果。 Orders results by [column] in the given [order]. */
    public fun orderBy(column: Column<*, *>, order: SortOrder = SortOrder.ASC): QueryBuilder<E> {
        checkMutable()
        val dir =
            if (order == SortOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC
        orderByNodes += SqlNode.OrderByItem(column.qualifiedIdent(), dir)
        return this
    }

    /** 按指定的 [selectColumns] 分组结果。 Groups results by the given [selectColumns]. */
    public fun groupBy(vararg selectColumns: Column<*, *>): QueryBuilder<E> {
        checkMutable()
        groupByCols += selectColumns.toList()
        return this
    }

    /** 通过 [block] 设置 `HAVING` 子句（只能调用一次）。 Sets the `HAVING` clause via [block] (may only be called once). */
    public fun having(block: E.() -> ConditionalExpression): QueryBuilder<E> {
        checkMutable()
        check(havingNode == null) {
            "having { ... } may only be called once per QueryBuilder. " +
                    "Combine multiple conditions with `and` / `or` inside a single block."
        }
        havingNode = block(targetTable).node
        return this
    }

    /** 返回当前构造器本身（用于链式调用）。 Returns this builder (used for fluent style). */
    public fun selectAll(): QueryBuilder<E> = this

    /** 在查询前添加一个 `WITH name AS (...)` 公共表表达式（CTE）。 Prepends a `WITH name AS (...)` CTE to the query. */
    public fun withCte(name: String, query: QueryBuilder<*>): QueryBuilder<E> {
        checkMutable()
        withClauses += Cte(name, stmt = query.buildSelectStmt())
        return this
    }

    /** 将窗口 [expressions] 添加到 `SELECT` 投影中。 Adds window [expressions] to the `SELECT` projection. */
    public fun selectExpr(vararg expressions: WindowExpression): QueryBuilder<E> {
        checkMutable()
        extraSelectColumns.addAll(expressions.map { it.node })
        return this
    }

    /** 将返回的行数限制为 [count]。 Caps the number of returned rows to [count]. */
    public fun limit(count: Int): QueryBuilder<E> {
        checkMutable()
        limitN = count
        return this
    }

    /** 跳过结果集的前 [count] 行。 Skips the first [count] rows of the result set. */
    public fun offset(count: Int): QueryBuilder<E> {
        checkMutable()
        offsetN = count
        return this
    }

    /** 将本次查询标记为 `SELECT DISTINCT`。 Marks this query as `SELECT DISTINCT`. */
    public fun distinct(): QueryBuilder<E> {
        checkMutable()
        distinctFlag = true
        return this
    }

    /**
     * 将 `FROM` 表命名为别名 [alias]。
     *
     * 注意：列引用仍以真实表名渲染（列与表结构绑定），因此该功能适用于自连接
     * 和关联子查询，在这类场景中你通过原始表达式引用别名。
     *
     * Aliases the `FROM` table as [alias].
     *
     * Note: column references still render with the real table name (columns
     * are schema-bound), so this is intended for self-joins / correlated
     * subqueries where you reference the alias through raw expressions.
     */
    public fun fromAlias(alias: String): QueryBuilder<E> {
        checkMutable()
        tableAlias = alias
        return this
    }

    /** 按 [column] 排序结果，并指定 `NULL` 排在最前或最后。 Orders results by [column], placing `NULL`s first or last. */
    public fun orderByNulls(
        column: Column<*, *>,
        direction: SortOrder = SortOrder.ASC,
        nulls: NullsOrder,
    ): QueryBuilder<E> {
        checkMutable()
        orderByNodes += SqlNode.OrderByItem(
            column.qualifiedIdent(),
            if (direction == SortOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC,
            nulls,
        )
        return this
    }

    /** 按任意 SQL 表达式 [expr] 排序结果。 Orders results by an arbitrary SQL expression [expr]. */
    public fun orderByExpr(expr: SqlNode, direction: SortOrder = SortOrder.ASC): QueryBuilder<E> {
        checkMutable()
        orderByNodes += SqlNode.OrderByItem(
            expr,
            if (direction == SortOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC,
        )
        return this
    }

    /**
     * 使用 `UNION` 将本次查询与 [other] 合并。每个构造器只支持一个集合操作；需要更多组合时请嵌套 [other]。
     *
     * Combines this query with [other] using `UNION`. One set operation per builder; nest [other] to compose more.
     */
    public fun union(other: QueryBuilder<*>): QueryBuilder<E> =
        compound(SetOp.UNION, all = false, other)

    /** 使用 `UNION ALL` 将本次查询与 [other] 合并。 Combines this query with [other] using `UNION ALL`. */
    public fun unionAll(other: QueryBuilder<*>): QueryBuilder<E> =
        compound(SetOp.UNION, all = true, other)

    /** 使用 `INTERSECT` 将本次查询与 [other] 合并。 Combines this query with [other] using `INTERSECT`. */
    public fun intersect(other: QueryBuilder<*>): QueryBuilder<E> =
        compound(SetOp.INTERSECT, all = false, other)

    /** 使用 `EXCEPT` 将本次查询与 [other] 合并。 Combines this query with [other] using `EXCEPT`. */
    public fun except(other: QueryBuilder<*>): QueryBuilder<E> =
        compound(SetOp.EXCEPT, all = false, other)

    private fun compound(op: SetOp, all: Boolean, other: QueryBuilder<*>): QueryBuilder<E> {
        checkMutable()
        check(compoundSelect == null) { "A builder supports one set operation; nest the right-hand query to compose more." }
        compoundSelect = CompoundSelect(op, all, other.buildSelectStmt())
        return this
    }

    /** 添加与 [otherTable] 的 `INNER JOIN`，连接条件为 [on]。 Adds an `INNER JOIN` with [otherTable] matching [on]. */
    public fun innerJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> {
        checkMutable()
        joins += JoinClause(
            JoinKind.INNER,
            SqlNode.Ident(otherTable.tableName),
            on = on(targetTable).node
        )
        return this
    }

    /** 添加与 [otherTable] 的 `LEFT JOIN`，连接条件为 [on]。 Adds a `LEFT JOIN` with [otherTable] matching [on]. */
    public fun leftJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> {
        checkMutable()
        joins += JoinClause(
            JoinKind.LEFT,
            SqlNode.Ident(otherTable.tableName),
            on = on(targetTable).node
        )
        return this
    }

    /** 添加与 [otherTable] 的 `RIGHT JOIN`，连接条件为 [on]。 Adds a `RIGHT JOIN` with [otherTable] matching [on]. */
    public fun rightJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> {
        checkMutable()
        joins += JoinClause(
            JoinKind.RIGHT,
            SqlNode.Ident(otherTable.tableName),
            on = on(targetTable).node
        )
        return this
    }

    /** 添加与 [otherTable] 的 `CROSS JOIN`。 Adds a `CROSS JOIN` with [otherTable]. */
    public fun crossJoin(otherTable: Table): QueryBuilder<E> {
        checkMutable()
        joins += JoinClause(JoinKind.CROSS, SqlNode.Ident(otherTable.tableName), null)
        return this
    }

    /** 添加与 [otherTable] 的 `FULL JOIN`，连接条件为 [on]。 Adds a `FULL JOIN` with [otherTable] matching [on]. */
    public fun fullJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> {
        checkMutable()
        joins += JoinClause(
            JoinKind.FULL,
            SqlNode.Ident(otherTable.tableName),
            on = on(targetTable).node
        )
        return this
    }

    private var forUpdateClause: Statement.ForUpdateClause? = null

    /**
     * 将选中的行锁定，直到所在事务结束。
     *
     * 必须在事务内执行——在事务之外，语句一返回锁就会被释放。不支持 `FOR UPDATE`
     * 的方言（如 SQLite）会拒绝该调用。
     *
     * Locks the selected rows until the surrounding transaction ends.
     *
     * Must run inside a transaction — outside one the lock would be released as soon
     * as the statement returns. Dialects without `FOR UPDATE` (SQLite) reject it.
     *
     * @param of 将锁限定在这些列所属的表中（PostgreSQL 的 `OF …`）。 / restrict the lock to these columns' tables (PostgreSQL `OF …`).
     * @param noWait 立即失败，而不是等待冲突的锁释放。 / fail immediately instead of waiting for a conflicting lock.
     * @param skipLocked 跳过已被其他事务锁定的行。 / skip rows that are already locked by another transaction.
     */
    public fun forUpdate(
        vararg of: Column<*, *>,
        noWait: Boolean = false,
        skipLocked: Boolean = false,
    ): QueryBuilder<E> {
        checkMutable()
        require(!(noWait && skipLocked)) {
            "forUpdate() cannot combine noWait and skipLocked; PostgreSQL accepts only one."
        }
        forUpdateClause = Statement.ForUpdateClause(
            columns = of.map {
                requireNotNull(it.tableName) { "FOR UPDATE OF requires a column attached to a table." }
            }.distinct().map { SqlNode.Ident(it) },
            nowait = noWait,
            skipLocked = skipLocked,
        )
        return this
    }

    /**
     * 统计当前结果的行数，计入 DISTINCT、分组、集合操作与分页的影响。
     *
     * Counts the current result rows, including DISTINCT, grouping, set operations and paging.
     */
    public suspend fun count(): Long = withContext(targetDatabase.ioContext) {
        aggregateValue("COUNT", null).asCount()
    }

    /** 统计当前结果行中 [column] 的非空值个数。 Counts non-null values of [column] over the current result rows. */
    public suspend fun countColumn(column: Column<*, *>): Long =
        withContext(targetDatabase.ioContext) {
            aggregateValue("COUNT", column).asCount()
        }

    /**
     * 对当前结果行中的 [column] 求和；输入为空时返回零。Decimal 列请改用 [sumDecimal]。
     *
     * Sums [column] over the current result rows; returns zero for an empty input. Decimal requires [sumDecimal].
     */
    public suspend fun sum(column: Column<*, *>): Double = withContext(targetDatabase.ioContext) {
        requireNonDecimal("SUM", column)
        aggregateValue("SUM", column).asDoubleOrZero("SUM")
    }

    /**
     * 对当前结果行中的 [column] 求平均值；输入为空时返回零。不支持 Decimal 列。
     *
     * Averages [column] over the current result rows; returns zero for an empty input. Decimal is unsupported.
     */
    public suspend fun avg(column: Column<*, *>): Double = withContext(targetDatabase.ioContext) {
        requireNonDecimal("AVG", column)
        aggregateValue("AVG", column).asDoubleOrZero("AVG")
    }

    /**
     * 在原生支持 Decimal 的后端上做精确求和，输入为空时返回 null。溢出时抛出异常。
     *
     * Exact Decimal sum on a native Decimal backend, or null for an empty input. Throws on overflow.
     */
    public suspend fun sumDecimal(column: Column<out Decimal?, *>): Decimal? = withContext(targetDatabase.ioContext) {
        require(column.dataType == DataType.DECIMAL) { "sumDecimal() requires a Decimal storage column." }
        requireNativeDecimal("SUM")
        aggregateValue("SUM", column)?.let { raw ->
            when (raw) {
                is Decimal -> raw
                is String -> Decimal.parse(raw)
                is Byte, is Short, is Int, is Long -> Decimal.of((raw as Number).toLong(), 0)
                else -> error("SUM returned ${raw::class.simpleName}, not an exact Decimal value.")
            }
        }
    }

    /**
     * 返回当前结果行的 `MIN(column)`，并保留列的 Kotlin 类型。
     *
     * Returns `MIN(column)` over the current result rows, preserving the column's Kotlin type.
     */
    public suspend fun <T : Any, W : Any> min(column: Column<T, W>): T? =
        withContext(targetDatabase.ioContext) {
            readAggregatePreserving(column, "MIN")
        }

    /**
     * 返回当前结果行的 `MAX(column)`，并保留列的 Kotlin 类型。
     *
     * Returns `MAX(column)` over the current result rows, preserving the column's Kotlin type.
     */
    public suspend fun <T : Any, W : Any> max(column: Column<T, W>): T? =
        withContext(targetDatabase.ioContext) {
            readAggregatePreserving(column, "MAX")
        }

    /**
     * 使用给定的 [separator] 拼接当前结果行中的非空值。
     *
     * Concatenates non-null values over the current result rows using the given [separator].
     */
    public suspend fun groupConcat(column: Column<*, *>, separator: String = ","): String? =
        withContext(targetDatabase.ioContext) {
            val dialect = targetDatabase.dialect
            check(dialect.supports(SqlFeature.GroupConcat)) {
                "Dialect '${dialect.name}' does not support groupConcat()."
            }
            val raw = aggregateValue(column) { dialect.groupConcatSql(it, separator) } ?: return@withContext null
            raw as? String ?: error("groupConcat() returned ${raw::class.simpleName}, not text.")
        }

    private fun requireNonDecimal(operation: String, column: Column<*, *>) {
        if (column.dataType == DataType.DECIMAL) {
            throw UnsupportedOperationException("$operation returning Double is not supported for Decimal columns.")
        }
    }

    private fun requireNativeDecimal(operation: String) {
        if (targetDatabase.dialect.decimalParameterCastType() == null) {
            throw UnsupportedOperationException("$operation requires native exact Decimal support; SQLite stores Decimal as text.")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any, W : Any> readAggregatePreserving(
        column: Column<T, W>,
        fn: String,
    ): T? {
        if (column.dataType == DataType.DECIMAL) requireNativeDecimal(fn)
        val raw = aggregateValue(fn, column) ?: return null
        val restore = column.restore
        if (restore != null) {
            return restore.invoke(raw as W)
        }
        return coerceRawToKotlinType(raw, column.kotlinType) as T
    }

    private suspend fun aggregateValue(fn: String, column: Column<*, *>?): Any? =
        aggregateValue(column) { SqlFragment("$fn($it)", emptyList()) }

    private suspend fun aggregateValue(
        column: Column<*, *>?,
        function: (String) -> SqlFragment,
    ): Any? {
        val dialect = targetDatabase.dialect
        val (stmt, valueLabel) = aggregateProjection(column)
        val valueSql = valueLabel?.let { dialect.quoteIdentifier(it) } ?: "*"
        val func = function(valueSql)
        val query = Renderer.renderAggregate(dialect, Normalizer.normalize(stmt), func.sql)
        val row = checkNotNull(targetDatabase.fetch(query.sql, func.args + query.args, referencedTableNames).firstOrNull()) {
            "Aggregate query returned no row."
        }
        return row.value(0)
    }

    private fun aggregateProjection(column: Column<*, *>?): Pair<SelectStmt, String?> {
        val stmt = buildSelectStmt().copy(forUpdate = null)
        validateProjectionLabels(stmt.columns)
        val complex = stmt.distinct || stmt.groupBy.isNotEmpty() || stmt.having != null ||
                stmt.compound != null || extraSelectColumns.isNotEmpty()
        val items = stmt.columns.toMutableList()
        val reserved = items.mapNotNull { projectionLabel(it)?.labelKey() }.toMutableSet()
        var aliasIndex = 0
        fun nextAlias(): String {
            while (true) {
                val alias = "storm_aggregate_${aliasIndex++}"
                if (reserved.add(alias.labelKey())) return alias
            }
        }

        val valueLabel = when {
            column == null -> null
            complex -> aggregateProjectedLabel(column, items)
            else -> nextAlias().also { alias -> items += SelectItem(column.qualifiedIdent(), alias) }
        }
        if (items.isEmpty() && !complex) items += SelectItem(SqlNode.LiteralT.Integer(1), nextAlias())
        check(items.isNotEmpty() || stmt.from?.joins.isNullOrEmpty()) {
            "Complex aggregates over joined tables require an explicit projection."
        }
        val counts = items.mapNotNull { projectionLabel(it)?.labelKey() }.groupingBy { it }.eachCount()
        val columns = items.map { item ->
            val label = projectionLabel(item)
            if (label != null && counts[label.labelKey()] == 1) item else {
                check(item.alias == null && item.expr !is SqlNode.Aliased) {
                    "Ambiguous projection label '$label'; use distinct aliases."
                }
                item.copy(alias = nextAlias())
            }
        }
        return stmt.copy(columns = columns) to valueLabel
    }

    private fun aggregateProjectedLabel(column: Column<*, *>, items: List<SelectItem>): String {
        val matching = selectColumns.filter { it.tableName == column.tableName && it.fieldName == column.fieldName }
        check(matching.isNotEmpty()) {
            "Column '${column.fieldName}' must be projected by a DISTINCT, grouped, compound or expression query before aggregating."
        }
        val exact = matching.filter { it.alias == column.alias }
        val projected = exact.singleOrNull() ?: matching.singleOrNull()
            ?: error("Column '${column.fieldName}' has ambiguous projections; use a projected alias.")
        val label = projected.alias ?: projected.fieldName
        check(items.count { projectionLabel(it)?.labelKey() == label.labelKey() } == 1) {
            "Column '${column.fieldName}' has ambiguous result label '$label'; use a distinct alias."
        }
        return label
    }

    private fun String.labelKey(): String = if (targetDatabase.dialect.quotedLabelsAreCaseSensitive) this else lowercase()

    private fun projectionLabel(item: SelectItem): String? = item.alias ?: when (val expr = item.expr) {
        is SqlNode.Aliased -> expr.alias
        is SqlNode.Ident -> expr.name
        is SqlNode.QualifiedIdent -> expr.parts.last()
        else -> null
    }

    /** 执行查询并把每一行收集到列表中。 Executes the query and collects every row into a list. */
    public suspend fun toList(): List<ResultSet> = withContext(targetDatabase.ioContext) {
        rows().toList()
    }

    /** 执行查询并返回第一行，没有结果时返回 `null`。 Executes the query and returns the first row, or `null` if there are none. */
    public suspend fun firstOrNull(): ResultSet? = withContext(targetDatabase.ioContext) {
        rows().firstOrNull()
    }

    /** 执行查询并返回第一行，没有结果时抛出异常。 Executes the query and returns the first row, throwing if there are none. */
    public suspend fun first(): ResultSet =
        firstOrNull() ?: throw NoSuchElementException("Query returned no rows.")

    /**
     * 以流的方式产出本次查询的行。
     *
     * 行在后端产出时即被发出，因此大结果集无需一次性全部加载。若本来就需要
     * 完整列表，请使用 [toList]。
     *
     * Streams the rows produced by this query.
     *
     * Rows are emitted as the backend produces them, so a large result set never
     * has to be materialised. Use [toList] when the whole list is wanted anyway.
     */
    public fun rows(): Flow<ResultSet> = flow {
        val stmt = buildSelectStmt()
        val projection = if (stmt.columns.isEmpty()) null else selectColumns.map { it.projectedColumn() }
        validateProjectionLabels(stmt.columns)
        val (sql, args) = renderStatement(stmt)
        emitAll(targetDatabase.fetch(sql, args, referencedTableNames).map { it.toResultSet(projection) })
    }

    private fun validateProjectionLabels(items: List<SelectItem>) {
        val labels = mutableMapOf<String, Boolean>()
        for (item in items) {
            val alias = item.alias ?: (item.expr as? SqlNode.Aliased)?.alias
            val label = projectionLabel(item) ?: continue
            val previous = labels.put(label, alias != null)
            check(previous == null || !previous && alias == null) {
                "Duplicate result column label '$label'; use distinct aliases."
            }
        }
    }

    /** 当前查询引用的所有实体表名。 Names of every entity table referenced by the current query. */
    public val referencedTableNames: Set<String>
        get() = ReferencedTableCollector(targetDatabase.dialect).collect(buildSelectStmt())

    /**
     * 返回当前构造器的快照，后续改动不影响它。供 `observe()` 等扩展使用。
     *
     * Returns a snapshot of the current builder; later changes do not affect it.
     * Used by extensions such as `observe()`.
     */
    public fun snapshot(): QueryBuilder<E> = QueryBuilder(
        targetDatabase, targetTable, selectColumns.toList(), distinctFlag,
    ).also {
        it.joins += joins
        it.whereNode = whereNode
        it.havingNode = havingNode
        it.limitN = limitN
        it.offsetN = offsetN
        it.orderByNodes += orderByNodes
        it.groupByCols += groupByCols
        it.withClauses += withClauses
        it.extraSelectColumns += extraSelectColumns
        it.tableAlias = tableAlias
        it.compoundSelect = compoundSelect
        it.forUpdateClause = forUpdateClause
        it.frozen = true
    }

    private fun checkMutable() {
        check(!frozen) { "Observed queries are snapshots; modify the original builder before calling observe()." }
    }

    internal fun buildSelectStmt(): SelectStmt {
        return SelectStmt(
            distinct = distinctFlag,
            columns = selectColumns.map { col ->
                val ident = col.qualifiedIdent()
                SelectItem(col.alias?.let { SqlNode.Aliased(ident, it) } ?: ident)
            } + extraSelectColumns.map { SelectItem(it) },
            from = FromClause(
                SqlNode.Ident(targetTable.tableName),
                tableAlias = tableAlias,
                joins = joins.toList(),
            ),
            where = whereNode,
            groupBy = groupByCols.map { it.qualifiedIdent() },
            having = havingNode,
            orderBy = orderByNodes.toList(),
            limit = limitN?.let { SqlNode.LiteralT.Integer(it.toLong()) },
            offset = offsetN?.let { SqlNode.LiteralT.Integer(it.toLong()) },
            withClauses = withClauses.toList(),
            compound = compoundSelect,
            forUpdate = forUpdateClause?.let { clause ->
                val alias = tableAlias
                if (alias == null) clause else clause.copy(columns = clause.columns.map {
                    if (it is SqlNode.Ident && it.name == targetTable.tableName) SqlNode.Ident(alias) else it
                }.distinct())
            },
        )
    }

    /**
     * 用所属表限定投影列（对目标表遵循 [tableAlias]），使 JOIN 投影永远不会产出
     * 有歧义的未限定列名。
     *
     * Qualifies the projection with the owning table (honouring [tableAlias]
     * for the target table) so JOIN projections never emit an ambiguous
     * unqualified column name.
     */
    private fun Column<*, *>.qualifiedIdent(): SqlNode {
        val table = this.tableName
        val effective = if (table != null && table == targetTable.tableName && tableAlias != null) {
            tableAlias
        } else {
            table
        }
        val type = dataType.takeIf { it == DataType.DECIMAL }
        return effective?.let { SqlNode.QualifiedIdent(listOf(it, fieldName), type) }
            ?: SqlNode.Ident(fieldName, type)
    }

    private suspend fun renderStatement(stmt: SelectStmt): SqlFragment {
        if (stmt.forUpdate != null) {
            val db = targetDatabase
            check(db is ReadWriteDatabase && db.isInTransaction()) {
                "forUpdate() requires an open transaction on a read-write database; " +
                        "outside one the lock is released immediately."
            }
            check(db.dialect.supports(SqlFeature.SelectForUpdate)) {
                "Dialect '${db.dialect.name}' does not support SELECT … FOR UPDATE."
            }
        }
        return Renderer.renderSelect(targetDatabase.dialect, Normalizer.normalize(stmt))
    }

    /**
     * 按结果标签索引的一行；未起别名且重名的关联列使用 `table.field` 作为键。
     *
     * A row keyed by result label; duplicate unaliased joined columns use `table.field` keys.
     */
    public class ResultSet internal constructor(
        /** 按结果标签索引的行值。 Row values keyed by result label. */
        public val values: Map<String, *>,
        private val projectedKeys: Map<ProjectedColumn, String>?,
        private val ambiguousLabels: Set<String>,
    ) {

        public constructor(values: Map<String, *>) : this(values, null, emptySet())

        /**
         * 返回 [key] 所标识的列的值，并应用列的还原转换（若已定义）。当列声明为非空
         * 但值为 SQL `NULL` 时抛出异常。
         *
         * Returns the value of the column identified by [key], applying the
         * column's restore conversion when defined. Throws if the column
         * is non-nullable but the value is SQL `NULL`.
         */
        @Suppress("UNCHECKED_CAST")
        public operator fun <T> get(key: Column<T, *>): T {
            val raw = lookupRaw(key)
            if (raw == null) {
                if (!key.isNull) {
                    throw IllegalStateException(
                        "Column '${key.fieldName}' is declared non-nullable but the " +
                                "result set contains SQL NULL. This usually means the column " +
                                "should be marked nullable, or the row was inserted with NULL " +
                                "outside of Storm's type-safe path. Use getOrNull(...) to read " +
                                "this value defensively."
                    )
                }
                @Suppress("UNCHECKED_CAST")
                return null as T
            }
            val restore = key.restore
            return if (restore != null) {
                @Suppress("UNCHECKED_CAST")
                (restore as (Any?) -> T)(raw)
            } else {
                @Suppress("UNCHECKED_CAST")
                coerceRawToKotlinType(raw, key.kotlinType) as T
            }
        }

        /** [get] 的可空变体，遇到 SQL `NULL` 时返回 `null`。 Nullable variant of [get] that returns `null` for SQL `NULL`. */
        @Suppress("UNCHECKED_CAST")
        public fun <T> getOrNull(key: Column<T, *>): T? {
            val raw = lookupRaw(key) ?: return null
            val restore = key.restore
            return if (restore != null) {
                @Suppress("UNCHECKED_CAST")
                (restore as (Any?) -> T?)(raw)
            } else {
                @Suppress("UNCHECKED_CAST")
                coerceRawToKotlinType(raw, key.kotlinType) as T?
            }
        }

        /**
         * 按唯一的结果标签返回原始值；标签不存在时返回 `null`，标签有歧义时抛出异常。
         *
         * Returns a raw value by its unique label, or `null` if absent; ambiguous labels throw.
         */
        public operator fun get(name: String): Any? = values[unambiguous(name)]

        /** 返回该行是否包含 [key] 对应的值。 Returns whether this row contains a value for the given [key]. */
        public fun contains(key: Column<*, *>): Boolean = lookupKey(key) != null

        /** 返回该行是否包含列 [name] 对应的值。 Returns whether this row contains a value for the given column [name]. */
        public fun contains(name: String): Boolean = values.containsKey(unambiguous(name))

        /** 返回 [key] 所标识的列是否为 SQL `NULL`。 Returns whether the column identified by [key] is SQL `NULL`. */
        public fun isNull(key: Column<*, *>): Boolean = lookupRaw(key) == null

        /** 返回列 [name] 是否存在且为 SQL `NULL`。 Returns whether the column named [name] is present and SQL `NULL`. */
        public fun isNull(name: String): Boolean = contains(name) && values[name] == null

        private fun unambiguous(name: String): String {
            check(name !in ambiguousLabels) { "Column label '$name' is ambiguous; use a qualified name or an alias." }
            return name
        }

        private fun lookupKey(key: Column<*, *>): String? {
            val alias = key.alias
            if (projectedKeys != null) {
                val column = key.projectedColumn()
                val exact = projectedKeys[column]
                if (exact != null) return exact
                if (alias != null) {
                    val original = projectedKeys[column.copy(alias = null)]
                    if (original != null) return original
                }
                if (key.tableName != null) return null
            }
            return when {
                alias != null && contains(alias) -> alias
                contains(key.fieldName) -> key.fieldName
                else -> null
            }
        }

        private fun lookupRaw(key: Column<*, *>): Any? = lookupKey(key)?.let { values[it] }
    }
}

private class ReferencedTableCollector(private val dialect: Dialect) {
    private val tables = linkedSetOf<String>()

    fun collect(stmt: SelectStmt): Set<String> {
        visitSelect(stmt, emptySet())
        return tables
    }

    private fun visitSelect(stmt: SelectStmt, outerCtes: Set<String>) {
        val ctes = outerCtes + stmt.withClauses.map { it.name }
        var previous = outerCtes
        val recursive = stmt.withClauses.any { it.recursive }
        val allowForward = dialect.allowsForwardCteReferences(recursive)
        for (cte in stmt.withClauses) {
            val includingSelf = previous + cte.name
            visitSelect(cte.stmt, when {
                allowForward -> ctes
                recursive -> includingSelf
                else -> previous
            })
            previous = includingSelf
        }
        stmt.from?.let { from ->
            visitSource(from.table, ctes)
            for (join in from.joins) {
                visitSource(join.table, ctes)
                visitNode(join.on, ctes)
                join.using.forEach { visitNode(it, ctes) }
            }
        }
        stmt.columns.forEach { visitNode(it.expr, ctes) }
        visitNode(stmt.where, ctes)
        stmt.groupBy.forEach { visitNode(it, ctes) }
        visitNode(stmt.having, ctes)
        stmt.orderBy.forEach { visitNode(it, ctes) }
        visitNode(stmt.limit, ctes)
        visitNode(stmt.offset, ctes)
        stmt.compound?.let { visitSelect(it.select, ctes) }
        stmt.forUpdate?.columns?.forEach { visitNode(it, ctes) }
    }

    private fun isCte(name: String, ctes: Set<String>): Boolean =
        if (dialect.cteNamesAreCaseSensitive) name in ctes else ctes.any { it.equals(name, ignoreCase = true) }

    private fun visitSource(node: SqlNode, ctes: Set<String>) {
        when (node) {
            is SqlNode.Ident -> if (!isCte(node.name, ctes)) tables.add(node.name)
            is SqlNode.QualifiedIdent -> {
                if (node.parts.size != 1 || !isCte(node.parts.single(), ctes)) {
                    tables.add(node.parts.joinToString("."))
                }
            }
            is SqlNode.Aliased -> visitSource(node.expr, ctes)
            else -> visitNode(node, ctes)
        }
    }

    private fun visitNode(node: SqlNode?, ctes: Set<String>) {
        when (node) {
            is SqlNode.And -> visitNodes(ctes, node.left, node.right)
            is SqlNode.Or -> visitNodes(ctes, node.left, node.right)
            is SqlNode.Not -> visitNode(node.operand, ctes)
            is SqlNode.Cmp -> visitNodes(ctes, node.left, node.right)
            is SqlNode.IsNull -> visitNode(node.expr, ctes)
            is SqlNode.IsTruthy -> visitNode(node.expr, ctes)
            is SqlNode.InList -> {
                visitNode(node.expr, ctes)
                node.values.forEach { visitNode(it, ctes) }
            }
            is SqlNode.InSubquery -> {
                visitNode(node.expr, ctes)
                visitSelect(node.query, ctes)
            }
            is SqlNode.Exists -> visitSelect(node.query, ctes)
            is SqlNode.Like -> visitNodes(ctes, node.expr, node.pattern, node.escape)
            is SqlNode.Glob -> visitNodes(ctes, node.expr, node.pattern)
            is SqlNode.Regexp -> visitNodes(ctes, node.expr, node.pattern)
            is SqlNode.Match -> visitNodes(ctes, node.expr, node.pattern)
            is SqlNode.Between -> visitNodes(ctes, node.expr, node.low, node.high)
            is SqlNode.Case -> {
                node.whens.forEach { (condition, result) -> visitNodes(ctes, condition, result) }
                visitNode(node.otherwise, ctes)
            }
            is SqlNode.SimpleCase -> {
                visitNode(node.expr, ctes)
                node.whens.forEach { (condition, result) -> visitNodes(ctes, condition, result) }
                visitNode(node.otherwise, ctes)
            }
            is SqlNode.Func -> node.args.forEach { visitNode(it, ctes) }
            is SqlNode.FuncOver -> visitNodes(ctes, node.func, node.window)
            is SqlNode.Cast -> visitNode(node.expr, ctes)
            is SqlNode.Collate -> visitNode(node.expr, ctes)
            is SqlNode.Subquery -> visitSelect(node.query, ctes)
            is SqlNode.DerivedTable -> visitSelect(node.query, ctes)
            is SqlNode.Aliased -> visitNode(node.expr, ctes)
            is SqlNode.WindowDef -> {
                node.partitionBy.forEach { visitNode(it, ctes) }
                node.orderBy.forEach { visitNode(it, ctes) }
                visitNode(node.frame, ctes)
            }
            is SqlNode.FrameClause.Between -> visitNodes(ctes, node.start, node.end)
            is SqlNode.Bound.Preceding -> visitNode(node.expr, ctes)
            is SqlNode.Bound.Following -> visitNode(node.expr, ctes)
            is SqlNode.OrderByItem -> visitNode(node.expr, ctes)
            is SqlNode.Ident, is SqlNode.QualifiedIdent, is SqlNode.Param, is SqlNode.LiteralT,
            SqlNode.Star, SqlNode.Bound.CurrentRow, SqlNode.Bound.UnboundedPreceding,
            SqlNode.Bound.UnboundedFollowing, null -> Unit
        }
    }

    private fun visitNodes(ctes: Set<String>, vararg nodes: SqlNode?) {
        nodes.forEach { visitNode(it, ctes) }
    }
}

private fun coerceRawToKotlinType(raw: Any, kotlinType: kotlin.reflect.KClass<*>): Any {

    return when (kotlinType) {
        Int::class -> {
            val v = (raw as Number).toLong()
            check(v in Int.MIN_VALUE..Int.MAX_VALUE) {
                "Value $v does not fit in the declared Kotlin type Int (column " +
                        "expected Int but the underlying SQLite value is out of range)."
            }
            v.toInt()
        }

        // PostgreSQL 对整数做聚合会返回 NUMERIC；精确值也会以文本形式到达，所以数值目标类型
        // 直接解析拿到的内容。
        // PostgreSQL returns NUMERIC for aggregates over integers; exact values also
        // arrive as text, so a numeric target parses what it is given.
        Long::class -> when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
                ?: error("Cannot read '$raw' as Long.")

            else -> error("Cannot read ${raw::class.simpleName} as Long.")
        }
        Short::class -> {
            val v = (raw as Number).toLong()
            check(v in Short.MIN_VALUE..Short.MAX_VALUE) {
                "Value $v does not fit in the declared Kotlin type Short."
            }
            v.toShort()
        }

        Byte::class -> {
            val v = (raw as Number).toLong()
            check(v in Byte.MIN_VALUE..Byte.MAX_VALUE) {
                "Value $v does not fit in the declared Kotlin type Byte."
            }
            v.toByte()
        }

        kotlin.time.Instant::class -> when (raw) {
            // SQLite 把时刻存成 ISO 文本；原生时间戳列到达时已经由驱动转换过了。
            // SQLite keeps instants as ISO text; a native timestamp column arrives
            // already converted by the driver.
            is kotlin.time.Instant -> raw
            is String -> kotlin.time.Instant.parse(raw)
            else -> error("Cannot read instant column value of type ${raw::class.simpleName}.")
        }

        com.zxhhyj.storm.schema.Decimal::class -> when (raw) {
            is com.zxhhyj.storm.schema.Decimal -> raw
            is String -> com.zxhhyj.storm.schema.Decimal.parse(raw)
            else -> error("Cannot read decimal column value of type ${raw::class.simpleName}.")
        }

        kotlin.uuid.Uuid::class -> when (raw) {
            is kotlin.uuid.Uuid -> raw
            is String -> kotlin.uuid.Uuid.parse(raw)
            else -> error("Cannot read uuid column value of type ${raw::class.simpleName}.")
        }

        Boolean::class -> when (raw) {
            is Boolean -> raw
            is Number -> raw.toLong() != 0L
            is String -> raw.equals("true", ignoreCase = true) || raw == "1" ||
                    raw.equals("t", ignoreCase = true)
            else -> error("Cannot read boolean column value of type ${raw::class.simpleName}.")
        }

        Float::class -> {
            val d = (raw as Number).toDouble()
            check(!d.isNaN() && !d.isInfinite()) {
                "REAL value $d cannot be represented as Float (NaN/Infinity are " +
                        "not representable in 32-bit IEEE-754)."
            }
            d.toFloat()
        }

        Double::class -> when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
                ?: error("Cannot read '$raw' as Double.")

            else -> error("Cannot read ${raw::class.simpleName} as Double.")
        }

        else -> raw
    }
}

private fun Any?.asCount(): Long = when (this) {
    is Byte, is Short, is Int, is Long -> (this as Number).toLong()
    is String -> toLongOrNull() ?: error("COUNT returned '$this', not an integer.")
    else -> error("COUNT returned ${this?.let { it::class.simpleName } ?: "NULL"}, not an integer.")
}

private fun Any?.asDoubleOrZero(operation: String): Double = when (this) {
    null -> 0.0
    is Number -> toDouble()
    is String -> toDoubleOrNull() ?: error("$operation returned '$this', not a number.")
    else -> error("$operation returned ${this::class.simpleName}, not a number.")
}
