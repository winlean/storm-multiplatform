package com.zxhhyj.storm.database

import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.dsl.toResultSet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

internal suspend fun Database.notifyTableChangeIfSupported(tableName: String) {
    (this as? ReadWriteDatabase)?.notifyTableWritten(tableName)
}

/**
 * 执行任意带参数的 [sql] 查询并一次性取出所有行。行以结果列名为键，值为后端的原始表示
 * （`Long`、`Double`、`String`、`ByteArray` 或 `null`）。用于诊断或类型化 DSL 覆盖不到的查询；
 * 其余场景请优先使用类型化 builder，以便应用 `save`/`restore` 转换。
 *
 * Runs an arbitrary parameterised [sql] query and materialises every row.
 *
 * Rows are keyed by result column name; values are the backend's raw
 * representations (`Long`, `Double`, `String`, `ByteArray`, or `null`).
 * Use this for diagnostics or queries the typed DSL does not cover — prefer
 * the typed builders otherwise so `save`/`restore` conversions are applied.
 */
public suspend fun Database.rawQuery(
    sql: String,
    args: List<Any?> = emptyList(),
): List<QueryBuilder.ResultSet> =
    fetch(sql, args).map { it.toResultSet() }.toList()
