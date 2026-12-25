package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table

/** 针对 [targetTable] 构造 SELECT 查询的入口。 Entry point for building SELECT queries against [targetTable]. */
@StormDsl
public class FormBuilder<E : Table> internal constructor(
    /** 查询所针对的数据库。 Database the query runs against. */
    public val targetDatabase: Database,
    /** 查询所选取的表。 Table the query selects from. */
    public val targetTable: E,
) {
    /** 开始一个 `SELECT *` 查询。 Starts a `SELECT *` query. */
    public fun selectAll(): QueryBuilder<E> =
        QueryBuilder(targetDatabase, targetTable, targetTable.columns.values, distinct = false)

    /**
     * 开始一个基于指定 [columns] 的 `SELECT` 查询，可选择去重。
     *
     * Starts a `SELECT` query over the given [columns], optionally de-duplicated.
     */
    public fun select(vararg columns: Column<*, *>, distinct: Boolean = false): QueryBuilder<E> =
        QueryBuilder(targetDatabase, targetTable, columns.toList(), distinct = distinct)

    /** 以 [on] 为连接条件，开始与 [otherTable] 的 `INNER JOIN`。 Starts an `INNER JOIN` with [otherTable] matching [on]. */
    public fun innerJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> =
        selectAll().innerJoin(otherTable, on)

    /** 以 [on] 为连接条件，开始与 [otherTable] 的 `LEFT JOIN`。 Starts a `LEFT JOIN` with [otherTable] matching [on]. */
    public fun leftJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> =
        selectAll().leftJoin(otherTable, on)

    /** 以 [on] 为连接条件，开始与 [otherTable] 的 `RIGHT JOIN`。 Starts a `RIGHT JOIN` with [otherTable] matching [on]. */
    public fun rightJoin(
        otherTable: Table,
        on: E.() -> ConditionalExpression
    ): QueryBuilder<E> =
        selectAll().rightJoin(otherTable, on)

    /** 开始与 [otherTable] 的 `CROSS JOIN`。 Starts a `CROSS JOIN` with [otherTable]. */
    public fun crossJoin(otherTable: Table): QueryBuilder<E> =
        selectAll().crossJoin(otherTable)

    /** 在查询前添加一个 `WITH name AS (...)` 公共表表达式（CTE）。 Prepends a `WITH name AS (...)` CTE to the query. */
    public fun withCte(name: String, query: QueryBuilder<*>): QueryBuilder<E> =
        selectAll().withCte(name, query)

    /** 将窗口 [expressions] 添加到 `SELECT` 投影中。 Adds window [expressions] to the `SELECT` projection. */
    public fun selectExpr(vararg expressions: WindowExpression): QueryBuilder<E> =
        selectAll().selectExpr(*expressions)
}
