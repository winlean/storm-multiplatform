package com.zxhhyj.storm.database

import com.zxhhyj.storm.driver.SqlRow
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext

/**
 * 每个 Storm 数据库句柄都满足的只读契约。
 *
 * 读取都经由 [fetch]，它以流的方式产出数据行，从而让游标式后端与客户端/服务器式后端
 * 共用同一契约。任何会修改数据库的操作（DDL、DML、事务、`execSQL` 等）都属于具体子类
 * [ReadWriteDatabase]；这种划分让调用方能在类型上表达只读意图。它既不授权执行裸 SQL，
 * 也不强制执行数据库层面的权限。
 *
 * Read-only contract every Storm database handle satisfies.
 *
 * Reads go through [fetch], which yields rows as a flow so a cursor-backed
 * backend and a client/server backend can share the same contract. Anything
 * that mutates the database (DDL, DML, transactions, `execSQL`, …) lives on
 * the concrete subclass [ReadWriteDatabase]; this split lets callers express
 * read-only intent in their types. It does not authorize raw SQL or enforce
 * database permissions.
 */
public interface Database : AutoCloseable {

    /** 该数据库使用的方言，决定 SQL 生成与模式 DDL。 Dialect this database speaks; governs SQL generation and schema DDL. */
    public val dialect: com.zxhhyj.storm.sql.Dialect

    /** 用于调度该数据库 I/O 操作的协程上下文。 Coroutine context used to dispatch I/O operations for this database. */
    public val ioContext: CoroutineContext

    /**
     * 通用状态容器：插件用它发布状态，core 不认识任何具体 key。
     *
     * A generic state bag plugins publish into; core knows no key in particular.
     */
    public val attributes: com.zxhhyj.storm.driver.Attributes

    /**
     * 流式产出 [sql] 的结果行。该 Flow 是冷的：开始收集时才打开语句，停止收集时释放，
     * 包括提前结束与被取消的情况。
     *
     * Streams the rows produced by [sql].
     *
     * The flow is cold: the statement is opened when collection starts and
     * released when it stops, including early termination and cancellation.
     */
    public fun fetch(sql: String, args: List<Any?> = emptyList()): Flow<SqlRow>

    /**
     * 带"这次查询碰了哪些表"的 [fetch]。默认忽略表名；需要精确失效的插件（缓存、审计）靠它工作，
     * DSL 层负责把表名填进来。
     *
     * [fetch] that also declares which tables this query read.
     *
     * The default implementation ignores the table names. Plugins that need precise
     * invalidation (cache, audit) depend on them; the DSL layer is what fills them in.
     */
    public fun fetch(
        sql: String,
        args: List<Any?>,
        referencedTables: Set<String>,
    ): Flow<SqlRow> = fetch(sql, args)

    /** 等待数据库资源释放完毕。 Waits for the database's resources to be released. */
    public suspend fun shutdown() {
        close()
    }
}

/**
 * 接收"这些表被提交写过"的广播。变更通知不再由 core 内建：`Observe` 插件（或任何第三方）
 * 注册监听并自己决定怎么用。
 *
 * Receives the broadcast that tables have been written and committed.
 *
 * Change notification is no longer built into core: the `Observe` plugin (or any third
 * party) registers a listener and decides what to do with it.
 */
public fun interface TableChangeListener {
    /**
     * 接收被写入的表名：不在事务内时写入后立即调用，处在事务内时在提交后调用。
     *
     * Receives the names of the tables a write has touched: immediately when no transaction
     * is open, at commit when one is.
     */
    public fun onTablesWritten(tables: Set<String>)
}

/**
 * `attach*` 的注销句柄；重复关闭无副作用。
 *
 * Handle returned by the `attach*` functions; closing it twice has no effect.
 */
public class HookRegistration internal constructor(private val detach: () -> Unit) : AutoCloseable {

    private var active: Boolean = true

    override fun close() {
        if (!active) return
        active = false
        detach()
    }
}
