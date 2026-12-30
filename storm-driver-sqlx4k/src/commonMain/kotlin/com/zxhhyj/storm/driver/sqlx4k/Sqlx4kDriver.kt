@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// SQLx4k 事务/连接收口必须在取消后仍完成回滚与释放，并聚合清理阶段的任意 Throwable 作为 suppressed，不能掩盖原始失败。
// SQLx4k transaction/connection cleanup must finish rollback and release after cancellation and aggregate any cleaning Throwable as suppressed without masking the primary failure.

package com.zxhhyj.storm.driver.sqlx4k

import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.error.CheckConstraintViolation
import com.zxhhyj.storm.error.DeadlockDetected
import com.zxhhyj.storm.error.ForeignKeyViolation
import com.zxhhyj.storm.error.LockTimeout
import com.zxhhyj.storm.error.NotNullViolation
import com.zxhhyj.storm.error.SerializationFailure
import com.zxhhyj.storm.error.SqlFailureContext
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.sql.Dialect
import io.github.smyrgeorge.sqlx4k.ConnectionPool
import io.github.smyrgeorge.sqlx4k.QueryExecutor
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.SQLError
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.Transaction
import io.github.smyrgeorge.sqlx4k.impl.extensions.asBoolean
import io.github.smyrgeorge.sqlx4k.impl.extensions.asByteArray
import io.github.smyrgeorge.sqlx4k.impl.extensions.asDouble
import io.github.smyrgeorge.sqlx4k.impl.extensions.asInstant
import io.github.smyrgeorge.sqlx4k.impl.extensions.asUuid
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 基于 sqlx4k 后端（`PostgreSQL`、`MySQL`、`SQLite` 等）的 [StormDriver]。
 *
 * sqlx4k 已经负责连接池、事务管理与错误分类，包括按连接做的初始化（SQLite 需在
 * 连接池工厂中启用外键）。本适配器把 Storm 渲染出的 SQL 与位置参数转换成 sqlx4k 的
 * [Statement]，再把 sqlx4k 的行转回 [SqlRow]。
 *
 * [dialect] 由调用方提供而不是推断，因为同一个执行器类型可以连不同的服务器；
 * PostgreSQL 请用 [com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect]。
 *
 * 每个驱动自身的活动 [Transaction] 归属于它自己的协程作用域。语句与保存点复用该
 * 连接；重叠操作会被拒绝，包括来自流式查询的重入。事务上下文必须留在结构化 Job
 * 层级内（不能是脱离的 Job 或显式的 NonCancellable 上下文）。连接获取超时请在
 * sqlx4k 连接池上配置，语句/锁超时请在数据库上配置；仅靠协程取消不能保证立即中断
 * 服务端执行。
 *
 * [StormDriver] over a sqlx4k backend (`PostgreSQL`, `MySQL`, `SQLite`, …).
 *
 * sqlx4k already owns pooling, transaction management and error classification,
 * including per-connection setup (enable foreign keys in the pool factory for SQLite).
 * This adapter converts Storm's rendered SQL plus positional
 * arguments into a sqlx4k [Statement], and sqlx4k's rows back into [SqlRow].
 *
 * [dialect] is supplied by the caller rather than inferred, because the same
 * executor type can talk to different servers; use
 * [com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect] for PostgreSQL.
 *
 * Each driver's active [Transaction] belongs to its own coroutine scope. Statements
 * and savepoints reuse that connection; overlapping operations, including reentry
 * from a streaming query, are rejected. Transaction contexts must stay within their
 * structured Job hierarchy (not detached Jobs or an explicit NonCancellable context).
 * Configure connection acquisition timeouts on the sqlx4k pool and statement/lock timeouts
 * on the database; coroutine cancellation alone does not guarantee immediate server-side interruption.
 */
public class Sqlx4kDriver(
    private val db: QueryExecutor,
    override val dialect: Dialect,
) : StormDriver {

    /**
     * sqlx4k 是非阻塞的：语句在 socket I/O 上挂起，而不是占用线程，因此没有需要切换的
     * 调度器。调用方可以在任意协程调度器上发出语句。
     *
     * sqlx4k is non-blocking: statements suspend on socket I/O instead of occupying a
     * thread, so there is no dispatcher to hop onto. Callers can issue a statement
     * from any coroutine dispatcher.
     */
    override val ioContext: CoroutineContext = EmptyCoroutineContext

    private val activeTransactionKey = object : CoroutineContext.Key<ActiveTransaction> {}
    private val lifecycle = PoolLifecycle()

    override suspend fun execute(sql: String, args: List<Any?>): Long = withExecutor { source ->
        val query = statement(sql, args)
        try {
            source.execute(query).getOrThrow()
        } catch (failure: Throwable) {
            throw backendFailure(failure, SqlFailureContext(sql, args))
        }
    }

    override suspend fun executeInsert(
        sql: String,
        args: List<Any?>,
        keySource: InsertKeySource,
        affectedTables: Set<String>,
    ): InsertResult {
        if (keySource == InsertKeySource.Returning) return super<StormDriver>.executeInsert(sql, args, keySource, affectedTables)
        return withExecutor { source ->
            val query = statement(sql, args)
            val result = try {
                source.executeWithResult(query).getOrThrow()
            } catch (failure: Throwable) {
                throw backendFailure(failure, SqlFailureContext(sql, args))
            }
            InsertResult(result.rowsAffected, result.lastInsertId.takeIf { result.rowsAffected == 1L })
        }
    }

    override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> = flow {
        withExecutor(streaming = true) { source ->
            val query = statement(sql, args)
            val rows = try {
                source.fetch(query)
            } catch (failure: Throwable) {
                throw backendFailure(failure, SqlFailureContext(sql, args))
            }
            rows.catch { throw backendFailure(it, SqlFailureContext(sql, args)) }
                .collect { emit(ResultRow(it)) }
        }
    }

    override suspend fun <T> transaction(immediate: Boolean, block: suspend () -> T): T =
        transaction(TransactionOptions(immediate = immediate), block)

    override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T {
        check(coroutineContext[activeTransactionKey] == null) {
            "Nested transaction() is expressed as a savepoint by Storm; use savepoint() instead."
        }
        val settings = transactionSettings(options)
        return withLease {
            // `immediate` 在 PostgreSQL 中没有对应语义；BEGIN 本身就会惰性获取写锁。
            // `immediate` has no PostgreSQL equivalent; BEGIN already takes write locks lazily.
            val manager = db as? QueryExecutor.Transactional
                ?: error("sqlx4k backend '${db::class.simpleName}' does not support transactions.")
            coroutineContext.ensureActive()
            // 避免把已获取的句柄弄丢；等待时间由连接池的获取超时约束（如果配置了）。
            // Avoid losing an acquired handle; waiting is bounded by the pool's acquire timeout (if configured).
            val transaction = withContext(NonCancellable) {
                manager.begin().getOrElse { throw it.classified(null) }
            }
            try {
                coroutineContext.ensureActive()
                if (settings != null) {
                    transaction.execute(settings).getOrElse { throw it.classified(SqlFailureContext(settings, emptyList())) }
                }
                val state = TransactionState(transaction)
                val result = ActiveTransaction(activeTransactionKey, state).scoped(block)
                coroutineContext.ensureActive()
                state.checkUsable()
                withContext(NonCancellable) {
                    transaction.commit().getOrElse { throw it.classified(null) }
                }
                result
            } catch (failure: Throwable) {
                try {
                    withContext(NonCancellable) {
                        transaction.rollback().getOrElse { throw it.classified(null) }
                    }
                } catch (rollbackFailure: Throwable) {
                    failure.addSuppressed(rollbackFailure)
                }
                throw failure
            }
        }
    }

    private fun transactionSettings(options: TransactionOptions): String? {
        if (options.isolation == null && !options.readOnly) return null
        require(dialect.name == "postgresql") {
            "Explicit transaction options are not supported for sqlx4k dialect '${dialect.name}'."
        }
        val modes = buildList {
            options.isolation?.let { add("ISOLATION LEVEL ${it.name.replace('_', ' ')}") }
            if (options.readOnly) add("READ ONLY")
        }
        return "SET TRANSACTION ${modes.joinToString(", ")}"
    }

    override suspend fun <T> savepoint(name: String, block: suspend () -> T): T {
        val active = coroutineContext[activeTransactionKey]
            ?: error("savepoint '$name' was requested outside a transaction")
        return active.use { transaction ->
            try {
                withContext(NonCancellable) {
                    transaction.savepoint(name).getOrElse { throw it.classified(null) }
                }
            } catch (failure: Throwable) {
                active.state.rollbackOnly = failure
                throw failure
            }
            try {
                val result = ActiveTransaction(activeTransactionKey, active.state).scoped(block)
                coroutineContext.ensureActive()
                active.state.checkUsable()
                withContext(NonCancellable) {
                    transaction.releaseSavepoint(name).getOrElse { throw it.classified(null) }
                }
                result
            } catch (failure: Throwable) {
                try {
                    withContext(NonCancellable) {
                        transaction.rollbackToSavepoint(name).getOrElse { throw it.classified(null) }
                        transaction.releaseSavepoint(name).getOrElse { throw it.classified(null) }
                    }
                } catch (rollbackFailure: Throwable) {
                    active.state.rollbackOnly = rollbackFailure
                    failure.addSuppressed(rollbackFailure)
                }
                throw failure
            }
        }
    }

    /** 请求关闭连接池；已受理的操作在连接池关闭前完成。 Requests pool shutdown; admitted operations finish before the pool closes. */
    override fun close() {
        if (lifecycle.requestClose()) runBlocking { finishClose().getOrThrow() }
    }

    override suspend fun closeAsync() {
        check(coroutineContext[activeTransactionKey] == null) { "Cannot await shutdown within a transaction." }
        lifecycle.checkCanWait(coroutineContext[Job])
        if (lifecycle.requestClose()) finishClose()
        lifecycle.completion.await().getOrThrow()
    }

    private suspend fun closePool() {
        (db as? ConnectionPool)?.close()?.getOrElse { throw it.classified(null) }
    }

    private suspend fun finishClose(): Result<Unit> = withContext(NonCancellable) {
        runCatching { closePool() }.also { lifecycle.completion.complete(it) }
    }

    private suspend fun <T> withLease(streaming: Boolean = false, block: suspend () -> T): T {
        val owner = if (streaming) coroutineContext[Job] else null
        lifecycle.acquire(streaming, owner)
        var failure: Throwable? = null
        try {
            return block()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (lifecycle.release(streaming, owner)) {
                val closeFailure = finishClose().exceptionOrNull()
                if (closeFailure != null) failure?.addSuppressed(closeFailure)
            }
        }
    }

    private suspend fun <T> withExecutor(streaming: Boolean = false, block: suspend (QueryExecutor) -> T): T {
        val active = coroutineContext[activeTransactionKey]
        return if (active == null) withLease(streaming) { block(db) } else active.use { block(it) }
    }

    private suspend fun backendFailure(failure: Throwable, context: SqlFailureContext): Throwable {
        val localValidation = when ((failure as? SQLError)?.code) {
            SQLError.Code.PositionalParameterOutOfBounds,
            SQLError.Code.NamedParameterNotFound,
            SQLError.Code.PositionalParameterValueNotSupplied,
            SQLError.Code.NamedParameterValueNotSupplied,
            SQLError.Code.MissingValueConverter -> true
            else -> false
        }
        if (dialect.name == "postgresql" && failure !is CancellationException && !localValidation) {
            coroutineContext[activeTransactionKey]?.markStatementFailure(failure)
        }
        return failure.classified(context)
    }

    /**
     * 把 sqlx4k 的可移植分类转换成 Storm 的异常类型。
     *
     * sqlx4k 已把各数据库特有的错误码归一化到 [SQLError.kind]，所以这里只是重命名，
     * 而不是一张 SQLState 表；未分类的失败原样返回，不会包进一个没有意义的基类。
     *
     * Translates sqlx4k's portable classification into Storm's exception types.
     *
     * sqlx4k already normalises database-specific codes into [SQLError.kind], so this
     * is a rename rather than a SQLState table — and unclassified failures are handed
     * back untouched instead of being wrapped in a meaningless base type.
     */
    private fun Throwable.classified(context: SqlFailureContext?): Throwable {
        val error = this as? SQLError ?: return this
        val message = error.message ?: "database error"
        return when (error.kind) {
            SQLError.Kind.UniqueViolation -> UniqueConstraintViolation(message, error, context)
            SQLError.Kind.ForeignKeyViolation -> ForeignKeyViolation(message, error, context)
            SQLError.Kind.NotNullViolation -> NotNullViolation(message, error, context)
            SQLError.Kind.CheckViolation,
            SQLError.Kind.ExclusionViolation -> CheckConstraintViolation(message, error, context)

            SQLError.Kind.Deadlock -> DeadlockDetected(message, error, context)
            SQLError.Kind.SerializationFailure -> SerializationFailure(message, error, context)
            SQLError.Kind.LockTimeout -> LockTimeout(message, error, context)
            else -> error
        }
    }

    /**
     * sqlx4k 没有 decimal 绑定；参数以文本传输并做类型转换。
     *
     * sqlx4k has no decimal binding; the parameter travels as text and is cast.
     */
    private fun driverValue(value: Any?): Any? =
        if (value is com.zxhhyj.storm.schema.Decimal) value.toString() else value

    private fun statement(sql: String, args: List<Any?>): Statement =
        Statement.create(sql).also { statement ->
            args.forEachIndexed { index, value -> statement.bind(index, driverValue(value)) }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun Job?.isWithin(owner: Job): Boolean {
    var current = this
    while (current != null) {
        if (current === owner) return true
        current = current.parent
    }
    return false
}

@OptIn(ExperimentalAtomicApi::class)
private class PoolLifecycle {
    private data class State(
        val closing: Boolean = false,
        val leases: Int = 0,
        val streams: Map<Job?, Int> = emptyMap(),
    )

    private val state = AtomicReference(State())
    val completion = CompletableDeferred<Result<Unit>>()

    fun acquire(streaming: Boolean, owner: Job?) {
        while (true) {
            val previous = state.load()
            check(!previous.closing) { "Driver is closing or closed." }
            val streams = if (streaming) {
                previous.streams + (owner to ((previous.streams[owner] ?: 0) + 1))
            } else previous.streams
            val next = previous.copy(leases = previous.leases + 1, streams = streams)
            if (state.compareAndSet(previous, next)) return
        }
    }

    fun release(streaming: Boolean, owner: Job?): Boolean {
        while (true) {
            val previous = state.load()
            val streams = if (streaming) {
                val count = previous.streams.getValue(owner)
                if (count == 1) previous.streams - owner else previous.streams + (owner to (count - 1))
            } else previous.streams
            val next = previous.copy(leases = previous.leases - 1, streams = streams)
            if (state.compareAndSet(previous, next)) return next.closing && next.leases == 0
        }
    }

    fun requestClose(): Boolean {
        while (true) {
            val previous = state.load()
            if (previous.closing) return false
            if (state.compareAndSet(previous, previous.copy(closing = true))) return previous.leases == 0
        }
    }

    fun checkCanWait(job: Job?) {
        check(state.load().streams.keys.none { owner ->
            if (owner == null) job == null else job.isWithin(owner)
        }) { "Cannot await shutdown while collecting a query." }
    }
}

private class TransactionState(val transaction: Transaction) {
    var rollbackOnly: Throwable? = null

    fun checkUsable() {
        rollbackOnly?.let { throw IllegalStateException("Transaction must be rolled back.", it) }
    }
}

private class ActiveTransaction(
    key: CoroutineContext.Key<ActiveTransaction>,
    val state: TransactionState,
) : AbstractCoroutineContextElement(key) {
    private val gate = Mutex()
    private var closed = false
    private var statementFailure: Throwable? = null
    private lateinit var owner: Job

    fun markStatementFailure(failure: Throwable) {
        if (statementFailure == null) statementFailure = failure
    }

    private fun checkUsable() {
        state.checkUsable()
        statementFailure?.let { throw IllegalStateException("Transaction scope must be rolled back.", it) }
    }

    suspend fun <T> use(block: suspend (Transaction) -> T): T {
        coroutineContext.ensureActive()
        check(coroutineContext[Job].isWithin(owner)) { "Transaction scope is not active in this Job hierarchy." }
        // 在这里等待会让再次调用同一驱动的查询收集器死锁。
        // Waiting would deadlock a query collector that calls the same driver again.
        check(gate.tryLock()) { "Concurrent operations in a transaction are not supported." }
        try {
            check(!closed) { "Transaction scope has ended." }
            checkUsable()
            return block(state.transaction)
        } finally {
            gate.unlock()
        }
    }

    suspend fun <T> scoped(block: suspend () -> T): T =
        try {
            val result = withContext(this) {
                owner = checkNotNull(coroutineContext[Job])
                block()
            }
            checkUsable()
            result
        } finally {
            withContext(NonCancellable) { gate.withLock { closed = true } }
        }
}

/** 基于一行 sqlx4k 数据的 [SqlRow]，值已物化。 [SqlRow] over one sqlx4k row, with values already materialised. */
private class ResultRow(private val row: ResultSet.Row) : SqlRow {

    override fun columnCount(): Int = row.size

    override fun columnName(index: Int): String = row.get(index).name

    override fun value(index: Int): Any? = row.get(index).toStormValue()

    private fun ResultSet.Row.Column.toStormValue(): Any? {
        if (isNull()) return null
        return when (type.lowercase()) {
            "int2", "int4", "int8", "oid" -> asLong()
            "float4", "float8", "money" -> asDouble()
            // NUMERIC 是精确类型：按文本读取，这样不会丢失精度。
            // NUMERIC is exact: read it as text so no precision is lost.
            "numeric" -> asString()
            "bool" -> asBoolean()
            "timestamptz", "timestamp" -> asInstant()
            "uuid" -> asUuid()
            "bytea" -> asByteArray()
            else -> asString()
        }
    }
}
