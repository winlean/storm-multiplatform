package com.zxhhyj.storm.plugin.entity

import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.ColumnBuilder
import com.zxhhyj.storm.schema.Table
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.full.withNullability
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.jvmErasure
import kotlin.reflect.typeOf

/**
 * 把列映射到实体接口抽象属性的表。
 *
 * 每个要持久化的实体属性都用 [bindTo] 注册绑定，读写只经由这些绑定。
 *
 * Table that maps its columns to the abstract properties of an entity interface.
 *
 * Every persisted entity property is registered with [bindTo]; reads and writes then go through
 * those bindings only.
 */
public abstract class EntityTable<E : Entity<E>>(tableName: String) : Table(tableName) {
    internal val entityClass: Class<E> = entityType(javaClass, EntityTable::class)
    private val registered = linkedMapOf<String, Binding>()

    internal val bindings: Map<String, Column<*, *>>
        get() = registered.mapValues { (name, binding) ->
            val column = binding.column
            check(columns[column.fieldName] === column) {
                "Column $tableName.${column.fieldName} bound to ${entityClass.name}.$name was replaced or removed."
            }
            check(column.isNull == binding.nullable && column.restore === binding.restore) {
                "Column $tableName.${column.fieldName} changed type after bindTo; apply nullable/transform before binding $name."
            }
            column
        }

    /**
     * 把当前列绑定到实体的 [property]；两边声明的类型必须完全一致。
     *
     * Binds this column to [property] of the entity; the declared types must match exactly.
     */
    protected inline fun <O : EntityTable<E>, reified R, W> ColumnBuilder<O, R, W>.bindTo(
        property: KProperty1<in E, R>,
    ): ColumnBuilder<O, R, W> = apply { registerBinding(this, property, typeOf<R>()) }

    @PublishedApi
    internal fun registerBinding(column: Column<*, *>, property: KProperty1<in E, *>, readType: KType) {
        val field = "$tableName.${column.fieldName}"
        require(columns[column.fieldName] === column) {
            "Column ${column.tableName}.${column.fieldName} is not a registered column of $tableName; cannot bind to $property."
        }
        val receiver = property.parameters.singleOrNull()?.type?.jvmErasure?.java
        val member = EntityProperties[entityClass].property(property.javaGetter)
        require(receiver != null && receiver.isAssignableFrom(entityClass) && member != null && member.name == property.name) {
            "$property is not an abstract member property of ${entityClass.name}."
        }
        val name = member.name
        require(name !in registered) { "Entity property ${entityClass.name}.$name is already bound on $tableName." }
        require(registered.values.none { it.column.fieldName == column.fieldName }) { "Column $field is already bound." }
        // 核心的默认实现会把 R 放宽成 R?，但不会因此让 SQL 列变成可空。
        // Core defaults widen R to R? without making the SQL column nullable.
        val expected = readType.withNullability(column.isNull)
        require(member.type == expected) { "Cannot bind $field ($expected) to ${entityClass.name}.$name (${member.type})." }
        require(column.restore != null || column.kotlinType == expected.jvmErasure) {
            "Column $field has type ${column.kotlinType}, not $expected."
        }
        registered[name] = Binding(column)
    }

    private class Binding(val column: Column<*, *>) {
        val nullable = column.isNull
        val restore = column.restore
    }
}
