package com.zxhhyj.storm.plugin.entity

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KProperty1
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import kotlin.reflect.jvm.jvmErasure

/**
 * 实体模型基接口。
 *
 * 模型只声明抽象属性；实例是 Storm 后端的代理对象，属性读走受跟踪的状态，写入同样记在状态里。
 *
 * Base interface for entity models.
 *
 * A model declares abstract properties; instances are proxies backed by Storm, so property
 * getters read the tracked state and setters write it.
 */
public interface Entity<E : Entity<E>> {
    /**
     * 创建 [E] 类型的新实体（尚未持久化），并由 [init] 完成初始化。
     *
     * Creates a new, not yet persisted entity of [E], initialized by [init].
     */
    public abstract class Factory<E : Entity<E>> {
        private val entityClass: Class<E> = entityType(javaClass, Factory::class)

        /**
         * 按本 factory 声明的具体类型创建一个新的实体实例。
         *
         * Creates a new entity instance from the concrete type declared by this factory.
         */
        public operator fun invoke(init: E.() -> Unit = {}): E = newEntity(entityClass).apply(init)
    }
}

internal fun <E : Entity<E>> entityType(owner: Class<*>, base: KClass<*>): Class<E> {
    val argument = owner.kotlin.allSupertypes.singleOrNull { it.classifier == base }?.arguments?.singleOrNull()?.type
    val type = (argument?.classifier as? KClass<*>)?.java
    require(type != null && type.isInterface && Entity::class.java.isAssignableFrom(type) && type.typeParameters.isEmpty()) {
        "${owner.name} must declare a concrete entity interface as the type argument of ${base.simpleName}; got $argument."
    }
    @Suppress("UNCHECKED_CAST")
    return type as Class<E>
}

internal class EntityProperties private constructor(type: Class<*>) {
    class Property(member: KProperty1<*, *>) {
        val name = member.name
        val type = member.returnType
        private val valueClass = type.jvmErasure

        fun accepts(value: Any?): Boolean = if (value == null) type.isMarkedNullable else valueClass.isInstance(value)
    }

    private val byMethod = buildMap<Method, Property> {
        val byName = type.kotlin.memberProperties.filter { it.isAbstract }.associate { it.name to Property(it) }
        for (owner in listOf(type.kotlin) + type.kotlin.allSuperclasses) {
            for (member in owner.declaredMemberProperties) {
                val property = byName[member.name] ?: continue
                val getter = member.javaGetter ?: continue
                val declared = member.returnType.classifier as? KClass<*>
                require(declared == null || !declared.isValue || getter.returnType == declared.java) {
                    "Entity property ${type.name}.${property.name} has an unsupported unboxed value-class accessor ($getter)."
                }
                put(getter, property)
                (member as? KMutableProperty<*>)?.javaSetter?.let { put(it, property) }
            }
        }
    }

    fun property(method: Method?): Property? = byMethod[method]

    companion object {
        private val cache = ConcurrentHashMap<Class<*>, EntityProperties>()

        operator fun get(type: Class<*>): EntityProperties = cache.computeIfAbsent(type, ::EntityProperties)
    }
}

internal class EntityState(private val type: Class<*>) : InvocationHandler {
    val values: MutableMap<String, Any?> = linkedMapOf()
    var persistence: EntityPersistence? = null
    private val properties = EntityProperties[type]

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        if (method.declaringClass == Any::class.java) {
            return when (method.name) {
                "equals" -> proxy === args!![0]
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "${type.simpleName}@${Integer.toHexString(System.identityHashCode(proxy))}"
                else -> error("Unexpected Object method: $method")
            }
        }
        val property = properties.property(method)
            ?: throw UnsupportedOperationException("Only abstract entity property accessors are supported: $method")
        val name = property.name
        val reading = method.parameterCount == 0
        val value = if (reading) {
            check(name in values) { "Entity property ${type.name}.$name is unassigned." }
            values[name]
        } else {
            args!![0]
        }
        require(property.accepts(value)) {
            "Entity property ${type.name}.$name expects ${property.type}; got ${value?.javaClass?.name ?: "null"}."
        }
        if (reading) return value
        values[name] = value
        return null
    }
}

internal fun <E : Entity<E>> newEntity(type: Class<E>): E {
    require(type.isInterface && Entity::class.java.isAssignableFrom(type) && type.typeParameters.isEmpty()) {
        "Expected a concrete entity interface; got ${type.name}."
    }
    @Suppress("UNCHECKED_CAST")
    return Proxy.newProxyInstance(type.classLoader, arrayOf(type), EntityState(type)) as E
}

internal fun entityState(entity: Entity<*>): EntityState {
    val type = entity.javaClass
    require(Proxy.isProxyClass(type)) { "Expected an entity created by Storm; got ${type.name}." }
    return Proxy.getInvocationHandler(entity) as? EntityState
        ?: throw IllegalArgumentException("Expected an entity created by Storm; got ${type.name}.")
}
