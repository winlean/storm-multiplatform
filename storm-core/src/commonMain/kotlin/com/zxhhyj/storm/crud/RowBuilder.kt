package com.zxhhyj.storm.crud

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn

/**
 * 构造 SQL 插入或更新所需的列-值行。
 *
 * 列键被限制为属于表 [E] 的 [TableColumn] 值，因此针对一张表的写入在编译期
 * 无法引用另一张表的列。
 *
 * 同一个块内允许对同一列多次赋值，最后一次赋值生效（底层 [MutableMap] 会静默
 * 覆盖）。这是有意为之——[com.zxhhyj.storm.dsl.UpdateBuilder.set] /
 * [com.zxhhyj.storm.dsl.UpsertBuilder.set] 的单次调用约定已经消除了
 * “两个 `set { ... }` 块写同一列”的缺陷，而在一个块内写 `set { a = 1; a = 2 }`
 * 的调用方显然是在决定 `a = 2` 才是最终值。
 *
 * Builds a row of column-value pairs for SQL INSERT or UPDATE operations.
 *
 * Column keys are restricted to [TableColumn] values belonging to table [E],
 * so a write against one table cannot reference another table's columns at
 * compile time.
 *
 * Within a single block the same column may be assigned more than once;
 * the latest assignment wins (the backing [MutableMap] overwrites
 * silently). This is intentional —the single-call contract on
 * [com.zxhhyj.storm.dsl.UpdateBuilder.set] / [com.zxhhyj.storm.dsl.UpsertBuilder.set]
 * already prevents the "two `set { ... }` blocks, same column" bug, and
 * any caller doing `set { a = 1; a = 2 }` inside one block is clearly
 * deciding that `a = 2` should be the final value.
 */
@StormDsl
public class RowBuilder<E : Table> {
    private val _values = mutableMapOf<String, Any?>()

    /**
     * 把 [value] 赋给 [key] 指定的列。
     *
     * Assigns [value] to the column identified by [key].
     */
    public operator fun <T> set(key: TableColumn<E, T, *>, value: T) {
        _values[key.fieldName] = value
    }

    /**
     * 返回累积的列-值映射。
     *
     * Returns the accumulated column-value map.
     */
    public fun build(): Map<String, Any?> = _values.toMap()
}
