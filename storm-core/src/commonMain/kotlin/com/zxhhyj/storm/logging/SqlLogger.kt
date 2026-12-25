package com.zxhhyj.storm.logging

/**
 * 一条已执行的语句，由 [SqlLogger] 所见。
 *
 * One executed statement, as seen by a [SqlLogger].
 *
 * @property sql 渲染后的语句，含占位符而非具体值。
 * @property args 按顺序排列的绑定值。不允许泄露值的日志器可以忽略它们，或按索引脱敏。
 * @property durationMillis 在后端中消耗的实际耗时，单位为毫秒。
 * @property rowsAffected 后端为 `INSERT`/`UPDATE`/`DELETE` 报告的影响行数，
 *   或查询流式返回的行数。
 * @property failed 后端是否报告了失败。
 * @property cancelled 执行或查询收集是否因取消而提前结束。
 *
 * @property sql the rendered statement, with placeholders rather than values.
 * @property args the bound values, in order. Loggers that must not leak values can
 *   ignore them or redact by index.
 * @property durationMillis wall-clock time spent in the backend, in milliseconds.
 * @property rowsAffected rows reported by the backend for `INSERT`/`UPDATE`/`DELETE`,
 *   or the number of rows streamed for a query.
 * @property failed whether the backend reported a failure.
 * @property cancelled whether execution or query collection ended early via cancellation.
 */
public data class SqlLogEvent(
    val sql: String,
    val args: List<Any?>,
    val durationMillis: Long,
    val rowsAffected: Long?,
    val failed: Boolean,
    val cancelled: Boolean = false,
) {
    override fun toString(): String =
        "SqlLogEvent(sql=$sql, args=${args.size} bound, durationMillis=$durationMillis, " +
                "rowsAffected=$rowsAffected, failed=$failed, cancelled=$cancelled)"
}

/**
 * 接收 Storm 在数据库上执行的每一条语句。调用可能并发发生：实现必须线程安全并避免阻塞。
 * 日志器抛出的异常不会改变数据库操作的结果。绑定值只能通过 [SqlLogEvent.args] 取得，
 * 输出前请对这些值以及 SQL 中的原生字面量脱敏。
 *
 * Receives every statement Storm executes on a database.
 *
 * Calls may occur concurrently. Implementations must be thread-safe and should avoid
 * blocking. Logger exceptions do not change database outcomes. Bound values are available
 * only through [SqlLogEvent.args]; redact those values and any raw SQL literals before logging.
 */
public fun interface SqlLogger {
    /**
     * 接收一条已执行的语句。在调用方协程上调用，可能并发；这里抛出的异常会被吞掉，不会改变
     * 数据库操作的结果。
     *
     * Receives one executed statement. Called on the caller's coroutine, possibly concurrently;
     * exceptions thrown here are swallowed and never change the database outcome.
     */
    public fun log(event: SqlLogEvent)
}
