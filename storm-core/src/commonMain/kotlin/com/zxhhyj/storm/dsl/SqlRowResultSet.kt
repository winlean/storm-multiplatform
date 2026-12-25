package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.schema.Column

internal data class ProjectedColumn(val tableName: String?, val fieldName: String, val alias: String?)

internal fun Column<*, *>.projectedColumn(): ProjectedColumn =
    ProjectedColumn(tableName, fieldName, alias)

internal fun SqlRow.toResultSet(projection: List<ProjectedColumn>? = null): QueryBuilder.ResultSet {
    val count = columnCount()
    check(projection == null || projection.size <= count) {
        "Result row has fewer columns than the query projection."
    }
    val labels = List(count) { columnName(it) }
    val ambiguous = labels.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val values = LinkedHashMap<String, Any?>(count)
    val projectedKeys = projection?.let { mutableMapOf<ProjectedColumn, String>() }
    for (index in 0 until count) {
        val label = labels[index]
        val column = projection?.getOrNull(index)
        val key = if (label in ambiguous) {
            check(column != null && column.tableName != null && column.alias == null) {
                "Duplicate result column label '$label'; use distinct aliases."
            }
            "${column.tableName}.${column.fieldName}"
        } else label
        check(!values.containsKey(key)) { "Duplicate result column label '$key'; use distinct aliases." }
        if (column != null) {
            check(projectedKeys!!.put(column, key) == null) {
                "Column '${column.fieldName}' is projected more than once; use distinct aliases."
            }
        }
        values[key] = value(index)
    }
    return QueryBuilder.ResultSet(values, projectedKeys, ambiguous)
}
