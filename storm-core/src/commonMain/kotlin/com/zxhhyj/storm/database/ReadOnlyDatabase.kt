package com.zxhhyj.storm.database

import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.sql.Dialect
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/**
 * 数据库的只读视图。
 *
 * 不包含类型化写入 DSL 与事务 API。裸 SQL 仍会透传给驱动；若必须禁止写入，请使用数据库
 * 层面的只读凭据或连接设置。需要写入 DSL 时请使用 [ReadWriteDatabase]。
 *
 * A read-only view of a database.
 *
 * Omits the typed write DSL and transaction API. Raw SQL is still passed through
 * to the driver; use actual database read-only credentials or connection settings
 * when writes must be prohibited. For the write DSL use [ReadWriteDatabase].
 */
@OptIn(ExperimentalAtomicApi::class)
public open class ReadOnlyDatabase(protected val driver: StormDriver) : Database {

    public override val dialect: Dialect get() = driver.dialect

    public override val ioContext: CoroutineContext get() = driver.ioContext

    final override val attributes: com.zxhhyj.storm.driver.Attributes =
        com.zxhhyj.storm.driver.Attributes()

    public override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> =
        driver.fetch(sql, args)

    public override fun fetch(sql: String, args: List<Any?>, referencedTables: Set<String>): Flow<SqlRow> =
        driver.fetch(sql, args, referencedTables)

    private val closeRequested = AtomicBoolean(false)
    private val closeNotified = AtomicBoolean(false)

    public override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        try {
            driver.close()
        } catch (failure: Throwable) {
            closeRequested.store(false)
            throw failure
        }
        notifyClosed()
    }

    /** 请求关闭并等待驱动释放资源。 Requests shutdown and waits until the driver's resources are released. */
    public override suspend fun shutdown() {
        driver.closeAsync()
        closeRequested.store(true)
        notifyClosed()
    }

    private fun notifyClosed() {
        if (closeNotified.compareAndSet(false, true)) onClosed()
    }

    /**
     * 在驱动资源释放后调用一次，位于最后一次成功的 [close] 或 [shutdown] 之后。
     * 重写可用于释放依赖驱动的资源。
     *
     * Called once after the driver's resources are released, following the last successful
     * [close] or [shutdown]. Overrides can release resources that depend on the driver.
     */
    protected open fun onClosed() {}
}
