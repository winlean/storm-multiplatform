package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.sql.OrderByItem
import com.zxhhyj.storm.sql.SortDirection
import com.zxhhyj.storm.sql.SqlNode

/**
 * 可设置别名或附加窗口定义的窗口函数表达式。
 *
 * A window function expression that can be aliased or attached to a window.
 */
public class WindowExpression internal constructor(
    internal val node: SqlNode,
) {

    /** 把本窗口表达式起别名为 [alias]。 Aliases this window expression as [alias]. */
    public infix fun `as`(alias: String): WindowExpression =
        WindowExpression(SqlNode.Aliased(node, alias))

    /** 把本窗口表达式起别名为 [alias]。 Aliases this window expression as [alias]. */
    public infix fun alias(alias: String): WindowExpression =
        WindowExpression(SqlNode.Aliased(node, alias))
}

/** 附加使用给定分区与排序的 `OVER (...)` 子句。 Attaches an `OVER (...)` clause with the given partitioning and ordering. */
public fun WindowExpression.over(
    partitionBy: List<Column<*, *>> = emptyList(),
    orderBy: List<Pair<Column<*, *>, SortOrder>> = emptyList(),
): WindowExpression {
    val window = SqlNode.WindowDef(
        partitionBy = partitionBy.map { it.toIdent() },
        orderBy = orderBy.map { (col, dir) ->
            OrderByItem(
                col.toIdent(),
                if (dir == SortOrder.DESC) SortDirection.DESC else SortDirection.ASC,
            )
        },
    )
    return WindowExpression(SqlNode.FuncOver(node as SqlNode.Func, window))
}

/** 接受单个分区列的 [over] 重载。 Overload of [over] that accepts a single partition column. */
public fun WindowExpression.over(
    partitionBy: Column<*, *>,
    orderBy: List<Pair<Column<*, *>, SortOrder>> = emptyList(),
): WindowExpression = over(listOf(partitionBy), orderBy)

/** 接受单个排序对的 [over] 重载。 Overload of [over] that accepts a single ordering pair. */
public fun WindowExpression.over(
    partitionBy: List<Column<*, *>> = emptyList(),
    orderBy: Pair<Column<*, *>, SortOrder>,
): WindowExpression = over(partitionBy, listOf(orderBy))

/**
 * 接受单个分区列与单个排序对的 [over] 重载。
 *
 * Overload of [over] that accepts a single partition column and a single ordering pair.
 */
public fun WindowExpression.over(
    partitionBy: Column<*, *>,
    orderBy: Pair<Column<*, *>, SortOrder>,
): WindowExpression = over(listOf(partitionBy), listOf(orderBy))

/** 构建 `ROW_NUMBER()` 窗口表达式。 Builds a `ROW_NUMBER()` window expression. */
public fun rowNumber(): WindowExpression = WindowExpression(SqlNode.Func("ROW_NUMBER", emptyList()))

/** 构建 `RANK()` 窗口表达式。 Builds a `RANK()` window expression. */
public fun rank(): WindowExpression = WindowExpression(SqlNode.Func("RANK", emptyList()))

/** 构建 `DENSE_RANK()` 窗口表达式。 Builds a `DENSE_RANK()` window expression. */
public fun denseRank(): WindowExpression = WindowExpression(SqlNode.Func("DENSE_RANK", emptyList()))

/** 构建 `LAG(column)` 窗口表达式。 Builds a `LAG(column)` window expression. */
public fun lag(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("LAG", listOf(column.toIdent())))

/** 构建 `LEAD(column)` 窗口表达式。 Builds a `LEAD(column)` window expression. */
public fun lead(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("LEAD", listOf(column.toIdent())))

/** 构建 `FIRST_VALUE(column)` 窗口表达式。 Builds a `FIRST_VALUE(column)` window expression. */
public fun firstValue(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("FIRST_VALUE", listOf(column.toIdent())))

/** 构建 `LAST_VALUE(column)` 窗口表达式。 Builds a `LAST_VALUE(column)` window expression. */
public fun lastValue(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("LAST_VALUE", listOf(column.toIdent())))

/** 构建 `SUM(column)` 窗口表达式。 Builds a `SUM(column)` window expression. */
public fun sumOver(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("SUM", listOf(column.toIdent())))

/** 构建 `COUNT(column)` 窗口表达式。 Builds a `COUNT(column)` window expression. */
public fun countOver(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("COUNT", listOf(column.toIdent())))

/** 构建 `AVG(column)` 窗口表达式。 Builds an `AVG(column)` window expression. */
public fun avgOver(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("AVG", listOf(column.toIdent())))

/** 构建 `MIN(column)` 窗口表达式。 Builds a `MIN(column)` window expression. */
public fun minOver(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("MIN", listOf(column.toIdent())))

/** 构建 `MAX(column)` 窗口表达式。 Builds a `MAX(column)` window expression. */
public fun maxOver(column: Column<*, *>): WindowExpression =
    WindowExpression(SqlNode.Func("MAX", listOf(column.toIdent())))
