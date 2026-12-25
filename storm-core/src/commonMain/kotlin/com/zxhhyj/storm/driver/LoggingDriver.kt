package com.zxhhyj.storm.driver

import com.zxhhyj.storm.logging.SqlLogEvent
import com.zxhhyj.storm.logging.SqlLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlin.time.TimeSource
import kotlin.coroutines.CoroutineContext

/**
 * 包装一个驱动，使每条语句都上报给 [logger]。
 *
 * 日志放在驱动边界而非 DSL 中：嵌套语句（事务内的 `execSQL`、迁移、原生查询）
 * 都会汇入 `execute`/`fetch`，因此一个装饰器即可覆盖它们，与后端无关。
 *
 * Wraps a driver so every statement is reported to [logger].
 *
 * Logging lives at the driver boundary rather than in the DSL: nested statements
 * (`execSQL` inside a transaction, migrations, raw queries) all funnel through
 * `execute`/`fetch`, so one decorator covers them regardless of backend.
 */
internal class LoggingDriver(
    private val delegate: StormDriver,
    private val logger: SqlLogger,
) : StormDriver by delegate {

    override val ioContext: CoroutineContext get() = delegate.ioContext

    /**
     * 接口委托会把带表名的重载直接转给 delegate，绕过日志；显式收回到本类。
     *
     * Interface delegation forwards the overload that takes a table name straight to
     * `delegate`, bypassing logging; take it back explicitly on this class.
     */
    override suspend fun execute(sql: String, args: List<Any?>): Long = execute(sql, args, emptySet())

    override suspend fun execute(sql: String, args: List<Any?>, affectedTables: Set<String>): Long {
        val mark = TimeSource.Monotonic.markNow()
        return try {
            val rows = delegate.execute(sql, args, affectedTables)
            report(event(sql, args, mark, rows, failed = false))
            rows
        } catch (cancellation: CancellationException) {
            report(event(sql, args, mark, null, failed = false, cancelled = true))
            throw cancellation
        } catch (failure: Throwable) {
            report(event(sql, args, mark, null, failed = true))
            throw failure
        }
    }

    override suspend fun executeInsert(
        sql: String,
        args: List<Any?>,
        keySource: InsertKeySource,
        affectedTables: Set<String>,
    ): InsertResult {
        val mark = TimeSource.Monotonic.markNow()
        return try {
            val result = delegate.executeInsert(sql, args, keySource, affectedTables)
            report(event(sql, args, mark, result.rowsAffected, failed = false))
            result
        } catch (cancellation: CancellationException) {
            report(event(sql, args, mark, null, failed = false, cancelled = true))
            throw cancellation
        } catch (failure: Throwable) {
            report(event(sql, args, mark, null, failed = true))
            throw failure
        }
    }

    /**
     * 接口委托会把 3 参 fetch 直接转给 delegate，绕过这里的日志；显式收回到本类。
     *
     * Interface delegation forwards the three-argument `fetch` straight to `delegate`,
     * bypassing the logging here; take it back explicitly on this class.
     */
    override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> = fetch(sql, args, emptySet())

    override fun fetch(sql: String, args: List<Any?>, referencedTables: Set<String>): Flow<SqlRow> = flow {
        val mark = TimeSource.Monotonic.markNow()
        var rows = 0L
        var failed = false
        var cancelled = false
        try {
            delegate.fetch(sql, args, referencedTables).catch { failure ->
                failed = failure !is CancellationException
                throw failure
            }.collect { row ->
                rows++
                emit(row)
            }
        } catch (cancellation: CancellationException) {
            cancelled = true
            throw cancellation
        } finally {
            report(event(sql, args, mark, rows, failed, cancelled))
        }
    }

    private fun report(event: SqlLogEvent) {
        try {
            logger.log(event)
        } catch (_: Exception) {
            // 可观测性不得改变数据库操作的结果。
            // Observability must not change the outcome of a database operation.
        }
    }

    private fun event(
        sql: String,
        args: List<Any?>,
        mark: TimeSource.Monotonic.ValueTimeMark,
        rows: Long?,
        failed: Boolean,
        cancelled: Boolean = false,
    ): SqlLogEvent = SqlLogEvent(
        sql = sql,
        args = args,
        durationMillis = mark.elapsedNow().inWholeMilliseconds,
        rowsAffected = rows,
        failed = failed,
        cancelled = cancelled,
    )
}
