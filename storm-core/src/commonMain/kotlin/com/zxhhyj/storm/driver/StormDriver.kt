package com.zxhhyj.storm.driver

import com.zxhhyj.storm.database.TransactionOptions
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext

/**
 * 驱动为自增插入请求原生主键；Returning 则读取已渲染好的主键投影。
 *
 * Driver requests native keys for an identity insert; Returning reads the already rendered key projection.
 */
public enum class InsertKeySource { Driver, Returning }

/**
 * 影响行数，以及仅在插入单行且可用时该行的主键。
 *
 * The affected-row count and, only for one inserted row, its key if available.
 */
public data class InsertResult(val rowsAffected: Long, val generatedId: Long?)

/**
 * Storm 需要数据库后端提供的传输无关契约。
 *
 * 此接口之上的一切——schema 声明、SQL 渲染、类型化 DSL、迁移、失效追踪——
 * 都与后端无关。嵌入式 SQLite 后端
 * （[com.zxhhyj.storm.driver.sqlite.SQLiteDriver]）与客户端/服务端后端
 * 实现同样的五个操作。
 *
 * 该契约刻意不暴露游标。行以 [Flow] 的形式产出，而不是通过
 * `prepare()` / `step()` / `get*()` 句柄：句柄无法跨网络往返，而物化结果的驱动
 * 也无法诚实地模拟它。逐行流式读取仍然受支持——基于游标的驱动只需在自己的迭代
 * 循环中发出即可。
 *
 * Transport-neutral contract Storm needs from a database backend.
 *
 * Everything above this interface — schema declaration, SQL rendering, the
 * typed DSL, migrations, invalidation tracking — is backend agnostic. An
 * embedded SQLite backend ([com.zxhhyj.storm.driver.sqlite.SQLiteDriver])
 * and a client/server backend implement the same five operations.
 *
 * The contract is deliberately cursor-free. Rows are produced as a [Flow]
 * instead of through a `prepare()` / `step()` / `get*()` handle: a handle
 * cannot cross a network round trip, and a driver that materialises results
 * cannot emulate one honestly. Row-by-row streaming is still supported — a
 * cursor-backed driver simply emits inside its own iteration loop.
 */
public interface StormDriver : AutoCloseable {

    /**
     * 此后端使用的方言；决定 SQL 生成与 schema DDL。
     *
     * Dialect this backend speaks; governs SQL generation and schema DDL.
     */
    public val dialect: com.zxhhyj.storm.sql.Dialect

    /** 后端 I/O 必须运行其上的协程上下文。 Coroutine context that backend I/O must run on. */
    public val ioContext: CoroutineContext

    /**
     * 在显式事务之外执行一条语句，返回影响行数（不影响行的语句返回 0）。
     *
     * Runs a statement outside of an explicit transaction and returns the
     * number of affected rows (0 for statements that affect none).
     */
    public suspend fun execute(sql: String, args: List<Any?> = emptyList()): Long

    /**
     * 执行 [sql]，同时声明它写入了哪些表。DSL 知道表名，原生 `execSQL` 不知道；管线据此做
     * 精确失效（缓存），而不是保守失效。
     *
     * Executes [sql] while declaring which tables it writes.
     *
     * The DSL knows the table; a raw `execSQL` does not. Pipelines use this to invalidate
     * precisely (cache) instead of conservatively.
     */
    public suspend fun execute(
        sql: String,
        args: List<Any?>,
        affectedTables: Set<String>,
    ): Long = execute(sql, args)

    /**
     * 执行一条插入；影响行数与可选主键都取自同一次执行。默认实现要么不返回主键，要么读取
     * 返回的第一行第一列。
     *
     * Executes one insert; the affected count and optional key belong to that same execution.
     * The default implementation either reports no key or reads the first column of the single
     * returned row.
     */
    public suspend fun executeInsert(
        sql: String,
        args: List<Any?> = emptyList(),
        keySource: InsertKeySource = InsertKeySource.Driver,
        affectedTables: Set<String> = emptySet(),
    ): InsertResult {
        if (keySource == InsertKeySource.Driver) return InsertResult(execute(sql, args, affectedTables), null)
        var count = 0L
        var id: Long? = null
        fetch(sql, args, affectedTables).collect { row ->
            count++
            id = if (count == 1L) (row.value(0) as Number?)?.toLong() else null
        }
        return InsertResult(count, id)
    }

    /**
     * 流式产出 [sql] 的结果行。Flow 是冷的：开始收集时才打开游标（或发出往返请求），停止收集时
     * 释放，包括提前结束与被取消的情况。
     *
     * Streams the rows produced by [sql].
     *
     * The flow is cold: it opens its cursor (or issues its round trip) when
     * collection starts and releases it when the collection stops, including
     * early termination and cancellation.
     */
    public fun fetch(sql: String, args: List<Any?> = emptyList()): Flow<SqlRow>

    /**
     * 带"这次查询碰了哪些表"的 [fetch]。嵌入式驱动没有额外语义，默认忽略；管线（缓存、审计）
     * 用它做精确失效。DSL 层知道表名，驱动层不知道——这就是为什么参数在这里而不是由驱动自己推断。
     *
     * [fetch] that also declares which tables this query reads.
     *
     * An embedded driver has no extra semantics and ignores the set by default; pipelines
     * (cache, audit) use it to invalidate precisely. The DSL knows the table names, the driver
     * does not — that is why they are passed in rather than inferred.
     */
    public fun fetch(
        sql: String,
        args: List<Any?>,
        referencedTables: Set<String>,
    ): Flow<SqlRow> = fetch(sql, args)

    /**
     * 在事务中执行 [block]：成功提交，失败回滚。
     *
     * Runs [block] in a transaction, committing on success and rolling back on failure.
     */
    public suspend fun <T> transaction(immediate: Boolean = false, block: suspend () -> T): T

    /**
     * 以显式隔离级别与访问模式开启外层事务。
     *
     * Starts an outer transaction with explicit isolation and access mode.
     */
    public suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T {
        require(options.isolation == null && !options.readOnly) {
            "Explicit transaction isolation or read-only mode is not supported by this driver."
        }
        return transaction(options.immediate, block)
    }

    /**
     * 串行化 schema 初始化，包括最后的版本写入与提交。
     *
     * Serializes schema initialization, including the final version write and commit.
     */
    public suspend fun <T> migrationTransaction(block: suspend () -> T): T {
        require(dialect.migrationSessionLock() == null) {
            "Dialect '${dialect.name}' requires a driver that supports session-scoped migration locking."
        }
        return transaction(TransactionOptions()) {
            dialect.migrationLockStatement()?.let { execute(it) }
            block()
        }
    }

    /**
     * 在具名保存点内执行 [block]，失败时回滚到该保存点。
     *
     * Runs [block] inside a named savepoint, rolling back to it on failure.
     */
    public suspend fun <T> savepoint(name: String, block: suspend () -> T): T

    /**
     * 请求关闭并等待后端资源全部释放。关闭是幂等的：可以在 [close] 之后再次调用。请求关闭后
     * 驱动不得再接受新的独立操作，已接受的工作可以完成；持有事务或游标的调用方不能等待自身的关闭。
     *
     * Requests closure and waits for all backend resources to be released.
     *
     * Closing is idempotent: this may be called after [close]. A driver must not
     * admit new independent operations after closure is requested; admitted work
     * may finish. A caller holding a transaction or cursor must not await its own closure.
     */
    public suspend fun closeAsync() {
        close()
    }
}
