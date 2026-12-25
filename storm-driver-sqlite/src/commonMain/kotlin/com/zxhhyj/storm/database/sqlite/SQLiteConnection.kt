package com.zxhhyj.storm.database.sqlite

import com.zxhhyj.storm.ExperimentalStormApi

/** 由驱动模块实现的平台特定 SQLite 连接。 Platform-specific SQLite connection that driver modules implement. */
public interface SQLiteConnection : AutoCloseable {

    /** 事务与语句操作是否必须使用同一物理线程。 Whether transaction and statement operations must use the same physical thread. */
    public val requiresThreadAffinity: Boolean get() = false

    /** 事务之外的操作是否可以使用不同的物理连接。 Whether operations outside a transaction may use different physical connections. */
    public val hasConnectionPool: Boolean get() = false

    /**
     * 带 RETURNING 的 DML 能否安全地逐行读取，而不会重复执行写入。
     *
     * Whether DML with RETURNING can be safely stepped without executing the write repeatedly.
     */
    public val supportsReturning: Boolean get() = !hasConnectionPool

    /**
     * 为整个连接或连接池配置外键约束，必须在事务之外调用。
     *
     * 设置作用于整个连接或连接池，因此池化连接会直接拒绝该调用，而不是去猜要配哪条物理连接。
     *
     * Configures foreign-key enforcement on the entire connection or pool, outside a transaction.
     *
     * The setting covers the whole connection or pool, so a pooled connection rejects the call
     * instead of guessing which physical connection to configure.
     */
    @ExperimentalStormApi
    public suspend fun setForeignKeysEnabled(enabled: Boolean) {
        check(!hasConnectionPool) { "This pooled SQLite connection cannot configure foreign-key enforcement for its pool" }
        executeAsync("PRAGMA foreign_keys = ${if (enabled) "ON" else "OFF"};")
    }

    /** 当前连接处于事务中时返回 `true`。 Returns `true` when this connection is currently inside a transaction. */
    public fun inTransaction(): Boolean

    /**
     * 直接在连接上执行给定的 [sql] 语句。
     *
     * 挂起：浏览器端 SQLite 跑在 Web Worker 里，只能异步往返；JVM/Native 实现直接同步执行。
     *
     * Executes the given [sql] statement directly on the connection.
     *
     * Suspends because browser SQLite runs inside a Web Worker and can only round-trip
     * asynchronously; the JVM/Native implementations execute synchronously.
     */
    @ExperimentalStormApi
    public suspend fun executeAsync(sql: String)

    /** 把给定的 [sql] 编译成可复用的 [SQLiteStatement]。 Compiles the given [sql] into a reusable [SQLiteStatement]. */
    public suspend fun prepareAsync(sql: String): SQLiteStatement

    /**
     * 关闭连接的挂起版本；浏览器端的关闭同样要等 Worker 回话。默认实现就是直接调用 [close]。
     *
     * Suspending variant of [close]; the browser implementation also waits for the Worker to answer.
     */
    public suspend fun closeAsync() {
        close()
    }
}
