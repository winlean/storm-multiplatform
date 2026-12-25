package com.zxhhyj.storm.plugin.metrics

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.client.requireInstalled
import com.zxhhyj.storm.database.Database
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
 * 语句计数器的只读快照。
 *
 * Immutable snapshot of the statement counters.
 */
public class MetricsSnapshot(
    /** 自安装或清零以来记录的语句总数。 Total statements recorded since the plugin was installed or reset. */
    public val total: Long,
    /** 计划类别为读的语句条数。 Statements whose plan kind is a read. */
    public val reads: Long,
    /** 计划类别为写的语句条数。 Statements whose plan kind is a write. */
    public val writes: Long,
    /** 计划类别为 DDL 的语句条数。 Statements whose plan kind is DDL. */
    public val ddl: Long,
    /** 计划类别为其他的语句条数。 Statements with any other plan kind. */
    public val other: Long,
    /** 执行失败的语句条数，同时计入 [total]。 Statements that failed; also counted in [total]. */
    public val errors: Long,
    /** 语句耗时总和，单位毫秒，每条按整毫秒截断。 Summed statement duration in milliseconds, truncated per statement. */
    public val totalMillis: Long,
    /** 单条语句的最长耗时，单位毫秒。 Longest single-statement duration in milliseconds. */
    public val maxMillis: Long,
)

/**
 * 每个 client 一份的计数器。
 *
 * Counters kept per client.
 */
internal class MetricsRegistry {

    private var total: Long = 0
    private var reads: Long = 0
    private var writes: Long = 0
    private var ddl: Long = 0
    private var other: Long = 0
    private var errors: Long = 0
    private var totalMillis: Long = 0
    private var maxMillis: Long = 0

    internal fun record(kind: StatementKind, elapsedNanos: Long, failed: Boolean) {
        val millis = elapsedNanos / 1_000_000
        total++
        when (kind) {
            StatementKind.Read -> reads++
            StatementKind.Write -> writes++
            StatementKind.Ddl -> ddl++
            StatementKind.Other -> other++
        }
        if (failed) errors++
        totalMillis += millis
        if (millis > maxMillis) maxMillis = millis
    }

    /**
     * 返回目前为止记录的计数。
     *
     * Returns the counters recorded so far.
     */
    public fun snapshot(): MetricsSnapshot = MetricsSnapshot(
        total = total,
        reads = reads,
        writes = writes,
        ddl = ddl,
        other = other,
        errors = errors,
        totalMillis = totalMillis,
        maxMillis = maxMillis,
    )

    /**
     * 把所有计数器清零。
     *
     * Clears every counter back to zero.
     */
    public fun reset() {
        total = 0; reads = 0; writes = 0; ddl = 0; other = 0
        errors = 0; totalMillis = 0; maxMillis = 0
    }
}

/**
 * [Metrics] 插件的配置。
 *
 * Configuration for the [Metrics] plugin.
 */
public class MetricsConfig {
    internal val registry = MetricsRegistry()
}

/**
 * 返回当前数据库的语句计数快照。未安装 [Metrics] 插件时立即抛出 `IllegalStateException`。
 *
 * Returns a snapshot of the statement counters for this database.
 *
 * Throws `IllegalStateException` immediately when the [Metrics] plugin is not installed.
 */
public fun Database.metricsSnapshot(): MetricsSnapshot = Metrics.requireInstalled(this).registry.snapshot()

/**
 * 把当前数据库的语句计数器清零。未安装 [Metrics] 插件时立即抛出 `IllegalStateException`。
 *
 * Clears the statement counters of this database back to zero.
 *
 * Throws `IllegalStateException` immediately when the [Metrics] plugin is not installed.
 */
public fun Database.resetMetrics(): Unit = Metrics.requireInstalled(this).registry.reset()

/**
 * 语句指标插件：按类别计数、总/最大耗时、失败数。
 *
 * 全部通过通用 SQL 管线实现——`execute` 与 `fetch` 各包一层，不改写任何语句。
 *
 * Statement-metrics plugin: counts statements per kind, total and max duration, and failures.
 *
 * Everything is built on the generic SQL pipeline — both `execute` and `fetch` are wrapped, no
 * statement is rewritten.
 */
public object Metrics : StormPlugin<MetricsConfig> {

    override val key: AttributeKey<MetricsConfig> = AttributeKey("metrics")

    override fun createConfig(): MetricsConfig = MetricsConfig()

    override suspend fun interceptor(config: MetricsConfig): SqlInterceptor = MetricsInterceptor(config.registry)
}

private class MetricsInterceptor(private val registry: MetricsRegistry) : SqlInterceptor {

    override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long {
        val mark = TimeSource.Monotonic.markNow()
        return try {
            next(call.plan).also {
                registry.record(call.plan.kind, mark.elapsedNow().inWholeNanoseconds, failed = false)
            }
        } catch (t: Throwable) {
            registry.record(call.plan.kind, mark.elapsedNow().inWholeNanoseconds, failed = true)
            throw t
        }
    }

    override fun fetch(call: SqlCall, next: (SqlPlan) -> Flow<SqlRow>): Flow<SqlRow> = flow {
        val mark = TimeSource.Monotonic.markNow()
        try {
            emitAll(next(call.plan))
            registry.record(call.plan.kind, mark.elapsedNow().inWholeNanoseconds, failed = false)
        } catch (t: Throwable) {
            registry.record(call.plan.kind, mark.elapsedNow().inWholeNanoseconds, failed = true)
            throw t
        }
    }
}
