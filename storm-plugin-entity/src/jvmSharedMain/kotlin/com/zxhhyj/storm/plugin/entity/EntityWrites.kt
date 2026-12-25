package com.zxhhyj.storm.plugin.entity

import com.zxhhyj.storm.client.requireInstalled
import com.zxhhyj.storm.crud.RowBuilder
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.insertResult
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn
import java.lang.ref.WeakReference

internal class EntityPersistence(
    database: Database,
    val table: EntityTable<*>,
    var baseline: Map<String, Any?>,
    var deleted: Boolean = false,
) {
    val origin = WeakReference(database)
}

internal fun EntityState.snapshot(): Map<String, Any?> = values.mapValues { (_, v) -> if (v is ByteArray) v.copyOf() else v }

private fun sameValue(a: Any?, b: Any?): Boolean = if (a is ByteArray && b is ByteArray) a.contentEquals(b) else a == b

/**
 * 把 [entity] 插入 [table]，有可用的生成整数主键时返回它。
 *
 * 插入自带事务；提交后实体即附着到本数据库，之后 [flushChanges] 与 [delete] 才能定位它。
 * 返回 `null` 表示没有返回整数主键或没有影响任何行，并不表示插入失败。
 * 未安装 [Entities] 插件时立即抛出 `IllegalStateException`。
 *
 * Inserts [entity] into [table] and returns the generated integer key when one is available.
 *
 * The insert runs in its own transaction; once committed the entity is attached to this database,
 * so later [flushChanges] and [delete] calls can address it. A `null` result means no integer key
 * was returned or no row was affected, not that the insert failed. Throws `IllegalStateException`
 * immediately when the [Entities] plugin is not installed.
 */
public suspend fun <E : Entity<E>> ReadWriteDatabase.insert(table: EntityTable<E>, entity: E): Long? {
    Entities.requireInstalled(this)
    require(table.entityClass.isInstance(entity)) { "Entity does not belong to '${table.tableName}'." }
    val state = entityState(entity)
    check(state.persistence == null) { "Only a new entity can be inserted." }
    val bindings = table.bindings
    val assigned = state.snapshot()
    return transaction {
        val result = insertResult(table) { writeBindings(bindings, assigned) }
        if (result.rowsAffected == 0L) return@transaction null
        val key = bindings.entries.singleOrNull { it.value.isPrimaryKey }
        val generated = key?.takeIf { result.generatedId != null && assigned[it.key] == null }
        val baseline = assigned.toMutableMap()
        if (generated != null) {
            val column = generated.value
            val value = QueryBuilder.ResultSet(mapOf(column.fieldName to result.generatedId))[column]
            state.values[generated.key] = value
            baseline[generated.key] = value
        }
        state.persistence = EntityPersistence(this@insert, table, baseline)
        onTransactionCompletion { committed ->
            if (!committed) {
                state.persistence = null
                if (generated != null && sameValue(state.values[generated.key], baseline[generated.key])) {
                    if (generated.key in assigned) state.values[generated.key] = assigned[generated.key]
                    else state.values.remove(generated.key)
                }
            }
        }
        result.generatedId
    }
}

/**
 * 把自上次写回以来改动过的属性写回该实体来源的那一行。
 *
 * 只包含与持久化基线不同的属性，行按原始主键定位。值没有变化的实体不发语句，直接返回 `0`。
 * 未安装 [Entities] 插件时立即抛出 `IllegalStateException`；实体未附着到本数据库时同样如此
 * （从未在本库插入或查询出来，或已被删除）。
 *
 * Writes the attributes changed since the last flush back to the row this entity came from.
 *
 * Only properties differing from the persisted baseline are included, and the row is addressed by
 * the original primary key. An entity whose values did not change returns `0` without issuing a
 * statement. Throws `IllegalStateException` immediately when the [Entities] plugin is not
 * installed, or when the entity is not attached to this database (never inserted or queried here,
 * or already deleted).
 */
public suspend fun ReadWriteDatabase.flushChanges(entity: Entity<*>): Long {
    Entities.requireInstalled(this)
    val state = entityState(entity)
    val persisted = state.requireAttached(this)
    val bindings = persisted.table.bindings
    val predicate = state.keyPredicate(persisted, bindings)
    val current = state.snapshot()
    val previous = persisted.baseline
    val changed = current.filter { (name, value) -> name !in previous || !sameValue(value, previous[name]) }
    if (changed.isEmpty()) return 0L
    return transaction {
        val count = this@flushChanges.update(persisted.table)
            .set { writeBindings(bindings, changed) }
            .where { predicate }
            .execute()
        if (count != 0L) {
            persisted.baseline = current
            onTransactionCompletion { committed -> if (!committed) persisted.baseline = previous }
        }
        count
    }
}

/**
 * 删除该实体来源的那一行，返回受影响的行数。
 *
 * 行按实体原始主键定位；实体被标记为已删除，事务回滚会清掉该标记。
 * 未安装 [Entities] 插件时立即抛出 `IllegalStateException`；实体未附着到本数据库时同样如此。
 *
 * Deletes the row this entity was loaded from and returns the affected-row count.
 *
 * The row is addressed by the entity's original primary key; the entity is marked deleted, and a
 * rolled-back transaction clears that mark again. Throws `IllegalStateException` immediately when
 * the [Entities] plugin is not installed, or when the entity is not attached to this database.
 */
public suspend fun ReadWriteDatabase.delete(entity: Entity<*>): Long {
    Entities.requireInstalled(this)
    val state = entityState(entity)
    val persisted = state.requireAttached(this)
    val predicate = state.keyPredicate(persisted, persisted.table.bindings)
    return transaction {
        val count = this@delete.delete(persisted.table).where { predicate }.execute()
        if (count != 0L) {
            persisted.deleted = true
            onTransactionCompletion { committed -> if (!committed) persisted.deleted = false }
        }
        count
    }
}

private fun EntityState.requireAttached(db: ReadWriteDatabase): EntityPersistence {
    val attached = checkNotNull(persistence) { "The entity has not been inserted or queried on this database." }
    check(attached.origin.get() === db) { "The entity belongs to a different database." }
    check(!attached.deleted) { "The entity has been deleted." }
    return attached
}

private fun EntityState.keyPredicate(attached: EntityPersistence, bindings: Map<String, Column<*, *>>): ConditionalExpression {
    val table = attached.table
    val keys = bindings.filterValues { it.isPrimaryKey }
    check(keys.isNotEmpty() && keys.size == table.columns.values.count { it.isPrimaryKey }) {
        "Every primary-key column of '${table.tableName}' must be bound for entity updates and deletes."
    }
    return keys.map { (name, column) ->
        val value = checkNotNull(attached.baseline[name]) { "Entity is missing original primary key '$name'." }
        check(sameValue(values[name], value)) { "Primary key '$name' cannot be changed on an attached entity." }
        @Suppress("UNCHECKED_CAST")
        (column as Column<Any?, *>) eq value
    }.reduce { a, b -> a and b }
}

private fun <T : Table> RowBuilder<T>.writeBindings(bindings: Map<String, Column<*, *>>, assigned: Map<String, Any?>) {
    for ((name, value) in assigned) {
        val column = requireNotNull(bindings[name]) { "Entity property '$name' is not bound to a column." }
        require(column.generatedAsExpression == null) { "Generated column '${column.fieldName}' cannot be assigned." }
        @Suppress("UNCHECKED_CAST")
        this[column as TableColumn<T, Any?, *>] = value
    }
}
