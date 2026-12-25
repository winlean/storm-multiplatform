package com.zxhhyj.storm.plugin.entity

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.client.requireInstalled
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.TableColumn
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext

/**
 * 实体插件：启用 [Database.entities] 查询 DSL 与实体写入扩展。
 *
 * Entity plugin: enables the [Database.entities] query DSL and the entity write extensions.
 */
public object Entities : StormPlugin<Unit> {
    override val key: AttributeKey<Unit> = AttributeKey("entities")
    override fun createConfig(): Unit = Unit
}

/**
 * 返回基于 [table]、产出 [E] 类型实体的实体查询。未安装 [Entities] 插件时立即抛出
 * `IllegalStateException`。
 *
 * Returns an entity query over [table] producing entities of type [E].
 *
 * Throws `IllegalStateException` immediately when the [Entities] plugin is not installed.
 */
public fun <E : Entity<E>, T : EntityTable<E>> Database.entities(table: T): EntityQuery<E, T> {
    Entities.requireInstalled(this)
    val bindings = table.bindings
    require(bindings.isNotEmpty()) { "Entity table '${table.tableName}' has no bound properties." }
    return EntityQuery(form(table).select(*bindings.values.toTypedArray()), bindings)
}

/**
 * 惰性构建的实体查询；每次终结调用都会重新读库。
 *
 * Lazily built entity query; every terminal call reads the database again.
 */
public class EntityQuery<E : Entity<E>, T : EntityTable<E>> internal constructor(
    private val query: QueryBuilder<T>,
    private val bindings: Map<String, Column<*, *>>,
) {
    private val database get() = query.targetDatabase
    private val table get() = query.targetTable

    /**
     * 追加一个过滤条件，多个条件之间以 `AND` 组合。
     *
     * Adds a filter to this query; multiple filters are combined with `AND`.
     */
    public fun where(block: T.() -> ConditionalExpression): EntityQuery<E, T> = apply { query.where(block) }

    /**
     * 按 [column]、以 [order] 追加一个排序键。
     *
     * Appends a sort key on [column] using [order].
     */
    public fun orderBy(column: TableColumn<T, *, *>, order: SortOrder = SortOrder.ASC): EntityQuery<E, T> =
        apply { query.orderBy(column, order) }

    /**
     * 限制本次查询返回的最大行数。
     *
     * Caps how many rows this query returns.
     */
    public fun limit(count: Int): EntityQuery<E, T> = apply { query.limit(count) }

    /**
     * 返回第一条匹配行对应的实体；没有匹配行时返回 `null`。
     *
     * Returns the first matching row as an entity, or `null` when nothing matches.
     */
    public suspend fun firstOrNull(): E? {
        Entities.requireInstalled(database)
        return query.firstOrNull()?.let { materialize(it) }
    }

    /**
     * 返回第一条匹配行对应的实体。
     *
     * Returns the first matching row as an entity.
     *
     * @throws NoSuchElementException 查询没有匹配任何行时抛出。 / when the query matches no row.
     */
    public suspend fun first(): E = firstOrNull() ?: throw NoSuchElementException("Entity query returned no rows.")

    /**
     * 返回所有匹配行的实体列表，读取在数据库的 I/O 上下文上执行。
     *
     * Returns every matching row as a list of entities, read on the database I/O context.
     */
    public suspend fun toList(): List<E> = withContext(database.ioContext) { rows().toList() }

    /**
     * 返回匹配的行数，不物化实体。
     *
     * Returns the number of matching rows without materializing entities.
     */
    public suspend fun count(): Long {
        Entities.requireInstalled(database)
        return query.count()
    }

    /**
     * 以冷 [Flow] 逐行返回匹配的实体。
     *
     * Returns the matching rows as a cold [Flow] of entities, one emission per row.
     */
    public fun rows(): Flow<E> {
        Entities.requireInstalled(database)
        return query.rows().onStart { Entities.requireInstalled(database) }.map { materialize(it) }
    }

    private suspend fun materialize(row: QueryBuilder.ResultSet): E {
        val entity = newEntity(table.entityClass)
        val state = entityState(entity)
        for ((name, column) in bindings) state.values[name] = row[column]
        val db = database
        state.persistence = EntityPersistence(db, table, state.snapshot())
        if (db is ReadWriteDatabase && db.isInTransaction()) {
            // 流式读取出的行不需要仅为在回滚时解绑而一直保持存活。
            // A streamed row need not stay alive just to detach it on rollback.
            val reference = WeakReference(state)
            db.onTransactionCompletion { committed -> if (!committed) reference.get()?.persistence = null }
        }
        return entity
    }
}
