package com.zxhhyj.storm.plugin.logging

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.SqlCall
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.driver.SqlPlan
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StatementKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.time.TimeSource

/**
 * [Logging] 插件的配置。
 *
 * Configuration for the [Logging] plugin.
 */
public class LoggingConfig {

    /**
     * 每条日志的去处，默认打印到标准输出。
     *
     * Destination of every log line; prints to standard output by default.
     */
    public var logger: (String) -> Unit = { println(it) }

    /**
     * 只记录慢于该毫秒数的语句；`null` 记录全部。
     *
     * Logs only statements slower than this many milliseconds; `null` logs everything.
     */
    public var slowQueryMillis: Long? = null

    /**
     * 是否记录绑定的参数值（可能含敏感数据）。
     *
     * Whether bound argument values are logged (they may contain sensitive data).
     */
    public var logArgs: Boolean = true

    /**
     * 是否记录读语句。
     *
     * Whether read statements are logged.
     */
    public var logReads: Boolean = true

    /**
     * 是否记录写语句。
     *
     * Whether write statements are logged.
     */
    public var logWrites: Boolean = true

    /**
     * 是否记录 DDL 及余下类别的语句。
     *
     * Whether DDL and other statements are logged.
     */
    public var logDdl: Boolean = true

    /**
     * 每行日志的前缀。
     *
     * Prefix of every log line.
     */
    public var prefix: String = "[storm]"
}

/**
 * 语句日志插件：观察 `execute` / `fetch`，记录 SQL、耗时、影响行数与失败。
 *
 * 纯副作用：不改写语句、不影响结果；参数是否落日志由配置决定。
 *
 * Statement-logging plugin: observes `execute` / `fetch` and logs SQL, duration, affected rows and
 * failures.
 *
 * Pure side effect: statements are not rewritten and results are unaffected; whether arguments end
 * up in the log is a configuration decision.
 */
public object Logging : StormPlugin<LoggingConfig> {

    override val key: AttributeKey<LoggingConfig> = AttributeKey("logging")

    override fun createConfig(): LoggingConfig = LoggingConfig()

    override suspend fun interceptor(config: LoggingConfig): SqlInterceptor = LoggingInterceptor(config)
}

private class LoggingInterceptor(private val config: LoggingConfig) : SqlInterceptor {

    override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long {
        val mark = TimeSource.Monotonic.markNow()
        return try {
            next(call.plan).also { rows -> report(call.plan, mark, rows, null) }
        } catch (t: Throwable) {
            report(call.plan, mark, null, t)
            throw t
        }
    }

    override fun fetch(call: SqlCall, next: (SqlPlan) -> Flow<SqlRow>): Flow<SqlRow> = flow {
        val mark = TimeSource.Monotonic.markNow()
        var rows = 0L
        try {
            next(call.plan).collect { row ->
                rows++
                emit(row)
            }
            report(call.plan, mark, rows, null)
        } catch (t: Throwable) {
            report(call.plan, mark, rows, t)
            throw t
        }
    }

    private fun report(plan: SqlPlan, mark: TimeSource.Monotonic.ValueTimeMark, rows: Long?, failure: Throwable?) {
        if (!config.isKindEnabled(plan.kind)) return
        val millis = mark.elapsedNow().inWholeMilliseconds
        if (config.slowQueryMillis != null && millis < config.slowQueryMillis!!) return

        val line = buildString {
            append(config.prefix)
            append(' ')
            append(plan.kind.name.lowercase())
            append(" [")
            append(millis)
            append("ms]")
            if (rows != null) append(" rows=").append(rows)
            append(' ')
            append(plan.sql.trim().replace('\n', ' '))
            if (config.logArgs && plan.args.isNotEmpty()) {
                append(" args=")
                append(plan.args)
            }
            if (failure != null) {
                append(" -> FAILED: ")
                append(failure.message ?: failure::class.simpleName)
            }
        }
        config.logger(line)
    }

    private fun LoggingConfig.isKindEnabled(kind: StatementKind): Boolean = when (kind) {
        StatementKind.Read -> logReads
        StatementKind.Write -> logWrites
        StatementKind.Ddl, StatementKind.Other -> logDdl
    }
}
