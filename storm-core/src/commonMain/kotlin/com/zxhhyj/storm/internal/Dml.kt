package com.zxhhyj.storm.internal

import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.sql.DeleteStmt
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.InsertStmt
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.Statement
import com.zxhhyj.storm.sql.UpdateStmt

internal fun quoteIdentifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

internal fun Table.resolveColumnOrThrow(fieldName: String): Column<*, *> =
    columns[fieldName] ?: error(
        "Column '$fieldName' is not registered on table '$tableName'. " +
                "Available columns: ${columns.keys.sorted()}."
    )

/**
 * 为列值构建参数节点。
 *
 * 在 `JSONB` 不接受文本参数的后端上，JSON 列需要 `CAST(? AS …)`；该转换按当前方言渲染，
 * 因此 SQLite 会得到一个无副作用的 `CAST(? AS TEXT)`。
 *
 * Builds the parameter node for a column value.
 *
 * A JSON column needs `CAST(? AS …)` on backends whose `JSONB` will not accept a
 * text parameter; the cast is rendered with the active dialect, so SQLite gets a
 * harmless `CAST(? AS TEXT)`.
 */
internal fun typedParam(dialect: Dialect, column: Column<*, *>, value: Any?): SqlNode =
    when (column.dataType) {
        // PostgreSQL 需要这次类型转换才写得到 JSONB 列；MySQL 不接受 JSON 作为 CAST 目标，
        // 因此是否渲染转换由方言决定。
        // PostgreSQL needs the cast to reach a JSONB column; MySQL rejects JSON as a
        // CAST target, so the dialect decides whether one is rendered at all.
        com.zxhhyj.storm.sql.DataType.JSON ->
            if (dialect.jsonParameterCastType() == null) {
                SqlNode.Param(value)
            } else {
                SqlNode.Cast(SqlNode.Param(value), com.zxhhyj.storm.sql.DataType.JSON)
            }

        com.zxhhyj.storm.sql.DataType.DECIMAL ->
            SqlNode.Param(value, com.zxhhyj.storm.sql.DataType.DECIMAL)

        else -> SqlNode.Param(value)
    }

internal fun toStorageValue(column: Column<*, *>, value: Any?): Any? {
    if (value == null) return null
    @Suppress("UNCHECKED_CAST")
    val save = column.save as ((Any?) -> Any?)?
    return save?.invoke(value) ?: value
}

internal fun Table.insert(dialect: Dialect, values: Map<String, *>): SqlFragment =
    buildInsertRowsFragment(dialect, listOf(values))

/**
 * 把 [rows] 拆分成能装进单条语句的分组，并逐组渲染为 SQL。
 *
 * 分批的唯一原因是驱动的上限，因此所有行共享同一列集合——单行批次总是恰好生成一条语句。
 *
 * Splits [rows] into groups that fit one statement and renders each group.
 *
 * A batch is only ever split because of a driver limit, so all rows share the same
 * column set — and a single-row batch always yields exactly one statement.
 */
internal fun Table.buildInsertChunks(
    dialect: Dialect,
    rows: List<Map<String, *>>,
): List<SqlFragment> {
    if (rows.isEmpty()) return emptyList()
    val parametersPerRow = rows.first().keys.size.coerceAtLeast(1)
    val rowsPerStatement = (dialect.maxBoundParameters / parametersPerRow).coerceAtLeast(1)
    return rows.chunked(rowsPerStatement).map { chunk -> buildInsertRowsFragment(dialect, chunk) }
}

internal fun Table.buildInsertRowsFragment(
    dialect: Dialect,
    rows: List<Map<String, *>>,
): SqlFragment {
    require(rows.isNotEmpty()) { "rows must not be empty" }
    val firstKeys = rows.first().keys
    rows.forEachIndexed { idx, row ->
        if (row.keys != firstKeys) {
            throw IllegalArgumentException(
                "Row at index $idx has different keys (${row.keys}) than the first row " +
                        "($firstKeys). All rows in a batch insert must have the same set of keys."
            )
        }
    }
    val columnsList = firstKeys.toList()
    val cols = columnsList.map { SqlNode.Ident(it) }
    val valueGroups = rows.map { row ->
        columnsList.map { fieldName ->
            val column = resolveColumnOrThrow(fieldName)
            typedParam(dialect, column, toStorageValue(column, row[fieldName]))
        }
    }
    val stmt = InsertStmt(
        table = SqlNode.Ident(tableName),
        columns = cols,
        source = Statement.InsertSource.Values(valueGroups),
    )
    return Renderer.renderInsert(dialect, Normalizer.normalize(stmt))
}

internal fun Table.update(dialect: Dialect, values: Map<String, *>): SqlFragment {
    val sets = values.entries.map { (key, value) ->
        val column = resolveColumnOrThrow(key)
        SqlNode.Ident(key) to typedParam(dialect, column, toStorageValue(column, value))
    }
    val stmt = UpdateStmt(
        table = SqlNode.Ident(tableName),
        sets = sets,
    )
    return Renderer.renderUpdate(dialect, Normalizer.normalize(stmt))
}

internal fun Table.update(
    dialect: Dialect,
    pair: Pair<Map<String, *>, SqlNode>,
): SqlFragment {
    val (values, whereNode) = pair
    val sets = values.entries.map { (key, value) ->
        val column = resolveColumnOrThrow(key)
        SqlNode.Ident(key) to typedParam(dialect, column, toStorageValue(column, value))
    }
    val stmt = UpdateStmt(
        table = SqlNode.Ident(tableName),
        sets = sets,
        where = whereNode,
    )
    return Renderer.renderUpdate(dialect, Normalizer.normalize(stmt))
}

internal fun Table.deleteAll(dialect: Dialect): SqlFragment {
    val stmt = DeleteStmt(table = SqlNode.Ident(tableName))
    return Renderer.renderDelete(dialect, Normalizer.normalize(stmt))
}
