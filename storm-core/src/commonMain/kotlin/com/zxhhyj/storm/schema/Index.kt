package com.zxhhyj.storm.schema

import com.zxhhyj.storm.StormDsl

/** 索引列的排序方向。 Sort direction for an indexed column. */
public enum class IndexOrder(public val sql: String) {
    ASC("ASC"),
    DESC("DESC"),
}

/**
 * [Table] 上的声明式索引，渲染为 `CREATE [UNIQUE] INDEX … ON …`。
 *
 * Declarative index on a [Table], rendered as `CREATE [UNIQUE] INDEX … ON …`.
 */
public data class IndexDefinition(
    /** 索引的 SQL 标识符，同一数据库内唯一。 SQL identifier of the index, unique within a database. */
    public val indexName: String,
    /**
     * 被索引的字段名及可选排序方向；方向为 `null` 时使用默认方向。
     *
     * Indexed field names with an optional sort order; `null` order means the default.
     */
    public val columns: List<Pair<String, IndexOrder?>>,
    /** 该索引是否渲染为 `UNIQUE`。 Whether the index is rendered as `UNIQUE`. */
    public val isUnique: Boolean,
)

/**
 * 表索引的流式构建器。[indexName] 是 SQLite 的索引标识符
 * （ArkTS 中的 `IndexColumn.fieldName`）。与列构建器一样从 [Table.index] 链式调用。
 *
 * Fluent builder for a table index. The [indexName] is the SQLite index identifier
 * (ArkTS `IndexColumn.fieldName`). Chained from [Table.index] like column builders.
 */
@StormDsl
public class IndexBuilder<T : Table>(public val indexName: String) {

    private val entries = mutableListOf<Pair<TableColumn<T, *, *>, IndexOrder?>>()
    private var unique: Boolean = false

    /** 把 [column] 加入该索引，可选指定排序 [order]。 Adds [column] to this index, optionally with a sort [order]. */
    public fun column(
        column: TableColumn<T, *, *>,
        order: IndexOrder? = null,
    ): IndexBuilder<T> {
        entries += column to order
        return this
    }

    /** 把该索引标记为 `UNIQUE`。 Marks the index as `UNIQUE`. */
    public fun unique(): IndexBuilder<T> {
        unique = true
        return this
    }

    internal fun build(): IndexDefinition {
        require(entries.isNotEmpty()) {
            "The index must contain at least one column."
        }
        val fieldNames = entries.map { it.first.fieldName }
        require(fieldNames.size == fieldNames.toSet().size) {
            "Duplicate columns exist in the index."
        }
        return IndexDefinition(
            indexName = indexName,
            columns = entries.map { (col, order) -> col.fieldName to order },
            isUnique = unique,
        )
    }
}

/**
 * [Table.index] 的别名，对应 ArkTS 的 `Column.index(name)`。
 *
 * Alias for [Table.index], matching ArkTS [`Column.index(name)`](https://gitee.com/ZXHHYJ/storm/blob/master/library/src/main/ets/schema/Column.ts).
 */
public fun <O : Table> O.columnIndex(indexName: String): IndexBuilder<O> =
    index(indexName)

/**
 * [Table.index] 的块形式别名。
 *
 * Block-style alias for [Table.index].
 */
public fun <O : Table> O.columnIndex(
    indexName: String,
    block: IndexBuilder<O>.() -> Unit,
): IndexDefinition = index(indexName, block)
