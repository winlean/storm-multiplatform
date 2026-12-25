package com.zxhhyj.storm.driver

import com.zxhhyj.storm.database.TransactionOptions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 语句类别，供拦截器分类统计。Kind of statement, for interceptors that classify. */
public enum class StatementKind {
    Read,
    Write,
    Ddl,
    Other,
    ;

    public companion object {

        /**
         * 按 SQL 首关键字粗略分类；只用于统计与策略选择，不参与渲染。
         *
         * Classifies a statement by its first SQL keyword; used for statistics and policy
         * selection only, never for rendering.
         */
        public fun of(sql: String): StatementKind {
            val token = sql.trimStart()
                .substringBefore(' ')
                .substringBefore('\n')
                .substringBefore('\t')
                .substringBefore('(')
                .uppercase()
            return when (token) {
                "SELECT", "PRAGMA", "WITH", "EXPLAIN", "VALUES", "SHOW" -> Read
                "INSERT", "REPLACE", "UPDATE", "DELETE", "UPSERT", "MERGE" -> Write
                "CREATE", "DROP", "ALTER", "TRUNCATE", "VACUUM", "ANALYZE", "REINDEX",
                "SAVEPOINT", "RELEASE", "BEGIN", "COMMIT", "END", "ROLLBACK",
                -> Ddl

                else -> Other
            }
        }
    }
}

/**
 * 一条语句进入管线时的全部输入。整条管线里它只是数据：拦截器可以 `copy` 一份新的交给下一层
 * （改写 SQL / 参数 / 重放标记），下游看到的即是改写后的语句。
 *
 * Immutable description of one statement as it enters the pipeline. Everything the pipeline
 * needs is here, so an interceptor can hand a modified copy to the next stage.
 *
 * @property replayable 重放是否安全：单发语句为 true；流式游标一旦返回过行即为 false。
 * @property referencedTables DSL 层知道的表；驱动层的语句可能为空。
 * @property inTransaction 语句是否处在显式事务内。
 */
public class SqlPlan(
    /** 渲染后的 SQL 文本，使用 `?` 占位符。 Rendered SQL text, with `?` placeholders. */
    public val sql: String,
    /** 按顺序绑定到 [sql] 占位符的值。 Values bound to the placeholders of [sql], in order. */
    public val args: List<Any?> = emptyList(),
    /** 用于统计与策略选择的语句类别，不参与渲染。 Statement category used by statistics and policy, never for rendering. */
    public val kind: StatementKind = StatementKind.of(sql),
    /**
     * 该语句是否可以重放；流式游标已产出行后为 false。
     *
     * Whether the statement may be replayed; false once a streaming cursor has emitted rows.
     */
    public val replayable: Boolean = true,
    /**
     * DSL 层已知该语句涉及的表；驱动层 SQL 可能为空。
     *
     * Tables the statement touches, as far as the DSL knows; may be empty for driver-level SQL.
     */
    public val referencedTables: Set<String> = emptySet(),
    /** 该语句是否处于显式事务内。 Whether the statement runs inside an explicit transaction. */
    public val inTransaction: Boolean = false,
) {

    /**
     * 返回替换了若干字段的副本。
     *
     * Returns a copy with the given fields replaced.
     */
    public fun copy(
        sql: String = this.sql,
        args: List<Any?> = this.args,
        kind: StatementKind = this.kind,
        replayable: Boolean = this.replayable,
        referencedTables: Set<String> = this.referencedTables,
        inTransaction: Boolean = this.inTransaction,
    ): SqlPlan = SqlPlan(sql, args, kind, replayable, referencedTables, inTransaction)
}

/**
 * 一次执行在管线中的上下文：计划 + 调用级属性。
 *
 * 调用级属性是数据库级属性的子层：读得到数据库级的值，也能挂本次调用的值（tenant / trace id），
 * 调用结束即丢弃。
 */
public class SqlCall(
    /** 要执行的语句，可能已被外层拦截器改写。 Statement to execute, possibly rewritten by an outer interceptor. */
    public val plan: SqlPlan,
    /** 叠加在数据库级属性之上的调用级属性。 Call-scoped attributes layered over the database-level ones. */
    public val attributes: Attributes,
) {
    internal fun withPlan(plan: SqlPlan): SqlCall = SqlCall(plan, attributes)
}

/**
 * SQL 管线的一环。按注册顺序执行，先注册的在外层。
 *
 * 写与查询分开是因为它们的形状不同：写返回影响行数，查询返回行流（`Flow<SqlRow>`）。
 * 两者都可以改写计划；查询还可以不调用 `next`，直接返回自己的行流（缓存/兜底数据）。
 */
public interface SqlInterceptor {

    /**
     * 包住一次写/DDL 执行。可以改写计划、跳过执行，或重放（重试）。
     *
     * Wraps one write/DDL execution. May rewrite the plan, skip the execution, or replay it (retry).
     */
    public suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long = next(call.plan)

    /**
     * 包住一次查询。可以改写计划，或直接返回自己的行流而不调用 `next`。
     *
     * Wraps one query. May rewrite the plan, or return its own row flow without calling `next`.
     */
    public fun fetch(call: SqlCall, next: (SqlPlan) -> Flow<SqlRow>): Flow<SqlRow> = next(call.plan)
}

/** 一次 attach 的注销句柄；重复关闭无副作用。 */
public class HookRegistration internal constructor(private val detach: () -> Unit) : AutoCloseable {

    private var active: Boolean = true

    override fun close() {
        if (!active) return
        active = false
        detach()
    }
}

/** 类型化的属性键，按**同一性**索引；`name` 只用于报错。 */
public class AttributeKey<T : Any>(public val name: String) {
    override fun toString(): String = "AttributeKey($name)"
}

/**
 * 通用属性容器：数据库级一份，每次调用再派生一个子层。
 *
 * 核心不认识任何具体 key——插件自己决定用哪个 key、值是什么含义。
 */
public class Attributes internal constructor(private val parent: Attributes?) : AutoCloseable {

    /** 独立的容器（没有继承值）。 Standalone container with no inherited values. */
    public constructor() : this(null)

    private val values: MutableMap<AttributeKey<*>, Any> = mutableMapOf()

    /**
     * 派生一个会回落到本容器的子层。
     *
     * Derives a child layer that falls back to this container.
     */
    public fun child(): Attributes = Attributes(this)

    /**
     * 用 [key] 存放 [value]，覆盖本层已有的同名值。
     *
     * Stores [value] under [key], replacing any value this layer already holds for it.
     */
    public fun <T : Any> put(key: AttributeKey<T>, value: T) {
        values[key] = value
    }

    /**
     * 返回 [key] 的值：本层没有就回落到父层；两层都没有时返回 `null`。
     *
     * Returns the value for [key] from this layer or, failing that, from the parent; `null` when
     * neither holds one.
     */
    @Suppress("UNCHECKED_CAST")
    public operator fun <T : Any> get(key: AttributeKey<T>): T? = values[key] as T? ?: parent?.get(key)

    /**
     * 判断 [key] 在本层或父层是否已设置值。
     *
     * Returns whether this layer or a parent holds a value for [key].
     */
    public fun contains(key: AttributeKey<*>): Boolean = values.containsKey(key) || parent?.contains(key) == true

    /**
     * 返回 [key] 的值；本层与父层都没有时抛出 [IllegalStateException]。
     *
     * Returns the value for [key], or throws [IllegalStateException] when neither layer holds one.
     */
    public fun <T : Any> require(key: AttributeKey<T>): T =
        get(key) ?: error("Attribute '${key.name}' is not set on this database.")

    /**
     * 从本层移除 [key] 的值并返回；父层的值不受影响。
     *
     * Removes the value for [key] from this layer and returns it; values in the parent are untouched.
     */
    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> remove(key: AttributeKey<T>): T? = values.remove(key) as T?

    override fun close() {
        values.clear()
    }
}

/**
 * 调用级属性的载体：通过 `withCallAttributes { }` 放进协程上下文，
 * 管线里的 `SqlCall.attributes` 就是这个子层。
 */
public class CallAttributes(
    /** 本次调用期间携带的属性。 Attributes carried for the duration of the call. */
    public val attributes: Attributes,
) : AbstractCoroutineContextElement(CallAttributes) {

    public companion object Key : CoroutineContext.Key<CallAttributes>
}

/**
 * 在 [block] 执行期间给管线挂上调用级属性。
 *
 * Attaches call-scoped attributes to the pipeline for the duration of [block].
 */
public suspend fun <T> withCallAttributes(block: suspend (Attributes) -> T): T {
    val attributes = Attributes()
    return kotlinx.coroutines.withContext(
        currentCoroutineContext() + CallAttributes(attributes),
    ) {
        block(attributes)
    }
}

/**
 * 让语句经过拦截器，而把物理事务交给被委托方处理。
 *
 * Routes statements through interceptors while leaving physical transactions to the delegate.
 */
public class InterceptingDriver(
    private val delegate: StormDriver,
    private val interceptors: List<SqlInterceptor>,
    private val attributes: Attributes,
) : StormDriver by delegate {

    internal val transactionDriver: StormDriver = (delegate as? InterceptingDriver)?.transactionDriver ?: delegate

    private val transactionKey = object : CoroutineContext.Key<CoroutineContext.Element> {}
    private val transactionMarker = object : AbstractCoroutineContextElement(transactionKey) {}

    override suspend fun <T> transaction(immediate: Boolean, block: suspend () -> T): T =
        delegate.transaction(immediate) { inTransaction(block) }

    override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T =
        delegate.transaction(options) { inTransaction(block) }

    override suspend fun <T> migrationTransaction(block: suspend () -> T): T =
        delegate.migrationTransaction { inTransaction(block) }

    override suspend fun <T> savepoint(name: String, block: suspend () -> T): T =
        delegate.savepoint(name) { inTransaction(block) }

    private suspend fun <T> inTransaction(block: suspend () -> T): T = withContext(transactionMarker) { block() }

    private suspend fun statementPlan(sql: String, args: List<Any?>, tables: Set<String>): SqlPlan =
        SqlPlan(sql, args, referencedTables = tables, inTransaction = currentCoroutineContext()[transactionKey] != null)

    override suspend fun execute(sql: String, args: List<Any?>): Long =
        execute(sql, args, emptySet())

    override suspend fun execute(sql: String, args: List<Any?>, affectedTables: Set<String>): Long =
        runExecute(statementPlan(sql, args, affectedTables), 0) { plan ->
            delegate.execute(plan.sql, plan.args, plan.referencedTables)
        }

    /**
     * 带返回 id 的写入也走管线：DSL 的 `insert` 走这条路径，若绕过它，缓存/指标/重试都会漏掉
     * 最常见的一类写操作。
     */
    override suspend fun executeInsert(
        sql: String,
        args: List<Any?>,
        keySource: InsertKeySource,
        affectedTables: Set<String>,
    ): InsertResult {
        var id: Long? = null
        val count = runExecute(statementPlan(sql, args, affectedTables), 0) { plan ->
            val result = delegate.executeInsert(plan.sql, plan.args, keySource, plan.referencedTables)
            id = result.generatedId
            result.rowsAffected
        }
        return InsertResult(count, if (count == 1L) id else null)
    }

    private suspend fun runExecute(plan: SqlPlan, index: Int, terminal: suspend (SqlPlan) -> Long): Long {
        if (index >= interceptors.size) return terminal(plan)
        val call = SqlCall(plan, currentCallAttributes())
        return interceptors[index].execute(call) { next -> runExecute(next, index + 1, terminal) }
    }

    override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> =
        fetch(sql, args, emptySet())

    override fun fetch(sql: String, args: List<Any?>, referencedTables: Set<String>): Flow<SqlRow> =
        kotlinx.coroutines.flow.flow {
            val plan = statementPlan(sql, args, referencedTables)
            emitAll(runFetch(plan, 0, currentCallAttributes()))
        }

    private fun runFetch(plan: SqlPlan, index: Int, call: Attributes): Flow<SqlRow> {
        if (index >= interceptors.size) return delegate.fetch(plan.sql, plan.args, plan.referencedTables)
        return interceptors[index].fetch(SqlCall(plan, call)) { next -> runFetch(next, index + 1, call) }
    }

    /**
     * 调用级属性来自协程上下文里的 [CallAttributes]；不在 `withCallAttributes { }` 里运行时
     * 只有数据库级的值。
     *
     * Resume-time lookup keeps `fetch` honest: the flow is built lazily, so the attributes
     * of the *collecting* coroutine are the ones the pipeline sees.
     */
    private suspend fun currentCallAttributes(): Attributes =
        kotlinx.coroutines.currentCoroutineContext()[CallAttributes]?.attributes ?: attributes
}
