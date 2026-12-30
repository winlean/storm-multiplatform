@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// JDBC 事务/连接收口必须在取消后仍完成回滚与释放，并聚合清理阶段的任意 Throwable 作为 suppressed，不能掩盖原始失败。
// JDBC transaction/connection cleanup must finish rollback and release after cancellation and aggregate any cleaning Throwable as suppressed without masking the primary failure.

package com.zxhhyj.storm.driver.jdbc

import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.error.CheckConstraintViolation
import com.zxhhyj.storm.error.ConstraintViolation
import com.zxhhyj.storm.error.DeadlockDetected
import com.zxhhyj.storm.error.ErrorClassifier
import com.zxhhyj.storm.error.ForeignKeyViolation
import com.zxhhyj.storm.error.LockTimeout
import com.zxhhyj.storm.error.NotNullViolation
import com.zxhhyj.storm.error.SerializationFailure
import com.zxhhyj.storm.error.SqlFailureContext
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.MigrationSessionLock
import com.zxhhyj.storm.sql.SqlFeature
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.Statement
import java.sql.Types
import javax.sql.DataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 基于 JDBC 的 [StormDriver]。
 *
 * 连接来自 [DataSource]（生产环境用 HikariCP，测试用普通驱动的 data source），
 * 每次调用借出干净会话；独立操作使用 autocommit，即使连接池默认手动提交。语句与
 * 保存点在其协程作用域内复用本驱动的事务连接。该连接上的重叠操作会被拒绝，
 * 包括来自流式查询的重入。事务上下文必须留在结构化 Job 层级内（不能是脱离的 Job
 * 或显式的 NonCancellable 上下文）。
 *
 * JDBC 是阻塞的，因此所有 I/O 都派发到 [ioContext]。正的 [queryTimeoutSeconds]
 * 作用于每个预编译语句；连接池获取超时属于 DataSource。正的 [fetchSize] 是查询
 * 提示；PostgreSQL 需要显式事务才能用游标取数，且可能缓冲独立的查询。协程取消
 * 无法保证立即中断 JDBC。
 *
 * [StormDriver] over JDBC.
 *
 * Connections come from a [DataSource] (HikariCP in production, a plain driver
 * data source in tests) and are borrowed as clean sessions per call; independent
 * operations use autocommit even if the pool defaults to manual commits. Statements and savepoints reuse
 * this driver's transaction connection within its coroutine scope. Overlapping
 * operations on that connection are rejected, including reentry from a streaming query.
 * Transaction contexts must stay within the structured Job hierarchy (not detached Jobs
 * or an explicit NonCancellable context).
 *
 * JDBC is blocking, so all I/O is dispatched onto [ioContext]. A positive
 * [queryTimeoutSeconds] applies to each prepared statement; pool acquisition timeouts
 * belong to the DataSource. A positive [fetchSize] is a query hint; PostgreSQL needs
 * an explicit transaction for cursor fetching and may buffer independent queries.
 * Coroutine cancellation cannot guarantee immediate interruption of JDBC.
 */
public class JdbcDriver(
    private val dataSource: DataSource,
    override val dialect: Dialect,
    override val ioContext: CoroutineContext = Dispatchers.IO,
    private val queryTimeoutSeconds: Int = 0,
    private val fetchSize: Int = 0,
) : StormDriver {

    private val activeConnectionKey = object : CoroutineContext.Key<ActiveConnection> {}
    private val lifecycle = PoolLifecycle()

    init {
        require(ioContext[Job] == null) { "JDBC ioContext must not replace the caller's Job." }
        require(queryTimeoutSeconds >= 0) { "JDBC query timeout must be non-negative." }
        require(fetchSize >= 0) { "JDBC fetch size must be non-negative." }
    }

    override suspend fun execute(sql: String, args: List<Any?>): Long = guarded(sql, args) {
        withConnection { connection ->
            backendStatement { connection.prepareStatement(sql) }.useBackend { statement ->
                bind(statement, args)
                // `execSQL` 也会承载返回行的语句——迁移用的咨询锁就是一次 SELECT——所以这里按通用执行来请求。
                // `execSQL` also carries statements that return rows — the migration
                // advisory lock is a SELECT — so ask for a generic execution.
                backendStatement {
                    if (statement.execute()) {
                        statement.resultSet?.close()
                        0L
                    } else {
                        statement.updateCount.toLong().coerceAtLeast(0)
                    }
                }
            }
        }
    }

    override suspend fun executeInsert(
        sql: String,
        args: List<Any?>,
        keySource: InsertKeySource,
        affectedTables: Set<String>,
    ): InsertResult {
        if (keySource == InsertKeySource.Returning) return super<StormDriver>.executeInsert(sql, args, keySource, affectedTables)
        return guarded(sql, args) {
            withConnection { connection ->
                val keyed = optionalGeneratedKeys {
                    if (connection.metaData.supportsGetGeneratedKeys()) {
                        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)
                    } else null
                }
                val prepared = keyed ?: backendStatement { connection.prepareStatement(sql) }
                prepared.useBackend { statement ->
                    bind(statement, args)
                    val count = backendStatement { statement.executeUpdate().toLong() }
                    val id = if (count == 1L && keyed != null) {
                        optionalGeneratedKeys { statement.generatedKeys }?.useBackend { keys ->
                            backendStatement { if (keys.next()) keys.getLong(1).takeUnless { keys.wasNull() } else null }
                        }
                    } else null
                    InsertResult(count, id)
                }
            }
        }
    }

    override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> = flow {
        val rows = fetchRows(sql, args)
        if (coroutineContext[activeConnectionKey] != null) {
            rows.collect { emit(it) }
        } else {
            withLease(streaming = true) { rows.collect { emit(it) } }
        }
    }

    private fun fetchRows(sql: String, args: List<Any?>): Flow<SqlRow> = flow {
        val active = coroutineContext[activeConnectionKey]
        if (active != null) {
            active.use { connection -> emitRows(connection, sql, args) }
        } else {
            withBorrowedConnection { lease -> emitRows(lease.connection, sql, args) }
        }
    }.catch { failure ->
        if (failure is SQLException) throw failure.classified(SqlFailureContext(sql, args))
        throw failure
    }.flowOn(ioContext)

    override suspend fun <T> transaction(immediate: Boolean, block: suspend () -> T): T =
        transaction(TransactionOptions(immediate = immediate), block)

    override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T =
        runTransaction(options, null, block)

    override suspend fun <T> migrationTransaction(block: suspend () -> T): T {
        val lock = dialect.migrationSessionLock() ?: return super<StormDriver>.migrationTransaction(block)
        return runTransaction(TransactionOptions(), lock, block)
    }

    private suspend fun <T> runTransaction(
        options: TransactionOptions,
        migrationLock: MigrationSessionLock?,
        block: suspend () -> T,
    ): T = guarded {
        check(coroutineContext[activeConnectionKey] == null) {
            "Nested transaction() is expressed as a savepoint by Storm; use savepoint() instead."
        }
        if (options.isolation != null || options.readOnly) {
            require(dialect.name == "postgresql" || dialect.name == "mysql") {
                "Explicit transaction options are not supported for JDBC dialect '${dialect.name}'."
            }
        }
        val requestedIsolation = options.isolation?.jdbcLevel()
        // 在部分驱动上 JDBC 的 readOnly 只是提示；这里改为在服务端为该事务强制这个模式。
        // JDBC readOnly is only a hint on some drivers; enforce the mode for this transaction on the server.
        val readOnlySql = if (!options.readOnly) null else if (dialect.name == "postgresql") {
            "SET TRANSACTION READ ONLY"
        } else {
            "START TRANSACTION READ ONLY"
        }
        withLease {
            withJdbcIo {
                withBorrowedConnection { lease ->
                    if (migrationLock == null) {
                        transact(lease, requestedIsolation, readOnlySql, block)
                    } else {
                        withMigrationLock(lease, migrationLock) {
                            transact(lease, requestedIsolation, readOnlySql, block)
                        }
                    }
                }
            }
        }
    }

    private suspend fun <T> transact(
        lease: BorrowedConnection,
        requestedIsolation: Int?,
        readOnlySql: String?,
        block: suspend () -> T,
    ): T {
        val connection = lease.connection
        val previousAutoCommit = connection.autoCommit
        val previousIsolation = if (requestedIsolation != null) connection.transactionIsolation else null
        val state = TransactionState(connection)
        var failure: Throwable? = null
        var isolationTouched = false
        var autoCommitTouched = false
        var transactionStarted = false
        var ended = true
        try {
            if (requestedIsolation != null && requestedIsolation != previousIsolation) {
                isolationTouched = true
                connection.transactionIsolation = requestedIsolation
            }
            autoCommitTouched = true
            ended = false
            connection.autoCommit = false
            transactionStarted = true
            if (readOnlySql != null) {
                connection.prepareStatement(readOnlySql).use { statement ->
                    bind(statement, emptyList())
                    statement.execute()
                }
            }
            val result = ActiveConnection(activeConnectionKey, state).scoped(block)
            coroutineContext.ensureActive()
            state.checkUsable()
            connection.commit()
            lease.committed = true
            ended = true
            return result
        } catch (error: Throwable) {
            failure = error
            if (autoCommitTouched) {
                try {
                    if (transactionStarted || !connection.autoCommit) connection.rollback()
                    ended = true
                } catch (rollbackFailure: Throwable) {
                    error.addSuppressed(rollbackFailure)
                    discardConnection(lease, error)
                }
            }
            throw error
        } finally {
            // 把 autoCommit 设为 true 可能提交一个回滚已经失败的事务。
            // Setting autoCommit=true can commit a transaction whose rollback failed.
            if (ended) {
                val resetFailure = restoreSettings(
                    connection,
                    if (autoCommitTouched) previousAutoCommit else null,
                    if (isolationTouched) previousIsolation else null,
                )
                if (resetFailure != null) {
                    discardConnection(lease, resetFailure)
                    if (failure == null) throw resetFailure
                    failure.addSuppressed(resetFailure)
                }
            }
        }
    }

    private suspend fun <T> withBorrowedConnection(
        block: suspend (BorrowedConnection) -> T,
    ): T {
        val lease = BorrowedConnection(dataSource.connection)
        val connection = lease.connection
        var failure: Throwable? = null
        var restoreAutoCommit = false
        try {
            coroutineContext.ensureActive()
            // 从 DataSource 借出的连接是干净的；独立的 SQL、PRAGMA 和加锁都需要自动提交。
            // A DataSource lease is clean; autocommit is needed for independent SQL, PRAGMAs and lock acquisition.
            if (!connection.autoCommit) {
                restoreAutoCommit = true
                connection.autoCommit = true
            }
            if (dialect.supports(SqlFeature.SessionPragma)) enableForeignKeys(connection)
            coroutineContext.ensureActive()
            return block(lease)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            val primary = failure
            fun recordCleanup(error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
            if (restoreAutoCommit && !lease.invalidated) {
                try {
                    connection.autoCommit = false
                } catch (resetFailure: Throwable) {
                    discardConnection(lease, resetFailure)
                    recordCleanup(resetFailure)
                }
            }
            if (!lease.quarantined) {
                try {
                    connection.close()
                } catch (closeFailure: Throwable) {
                    recordCleanup(closeFailure)
                }
            }
            val error = failure
            if (lease.committed && error != null && (error !is TransactionCommittedException || error.driver !== this)) {
                throw TransactionCommittedException("Transaction committed, but connection cleanup failed.", error, this)
            }
            if (primary == null && error != null) throw error
        }
    }

    private fun enableForeignKeys(connection: Connection) {
        connection.prepareStatement("PRAGMA foreign_keys = ON").use { statement ->
            bind(statement, emptyList())
            statement.execute()
        }
        connection.prepareStatement("PRAGMA foreign_keys").use { statement ->
            bind(statement, emptyList())
            statement.executeQuery().use { rows ->
                check(rows.next() && rows.getInt(1) == 1) { "SQLite connection did not enable foreign keys." }
            }
        }
    }

    private suspend fun <T> withMigrationLock(
        lease: BorrowedConnection,
        lock: MigrationSessionLock,
        block: suspend () -> T,
    ): T {
        val acquired = try {
            lockResult(lease.connection, lock.acquireSql)
        } catch (failure: Throwable) {
            discardConnection(lease, failure)
            throw failure
        }
        if (acquired == 0) throw LockTimeout("Migration session lock timed out.")
        if (acquired != 1) {
            val failure = IllegalStateException("Unexpected migration lock acquisition result: $acquired")
            discardConnection(lease, failure)
            throw failure
        }
        var failure: Throwable? = null
        try {
            coroutineContext.ensureActive()
            return block()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (!lease.invalidated) {
                try {
                    check(lockResult(lease.connection, lock.releaseSql) == 1) { "Migration session lock was not released." }
                } catch (releaseFailure: Throwable) {
                    discardConnection(lease, releaseFailure)
                    if (failure == null) throw releaseFailure
                    failure.addSuppressed(releaseFailure)
                }
            }
        }
    }

    private fun lockResult(connection: Connection, sql: String): Int =
        connection.prepareStatement(sql).use { statement ->
            bind(statement, emptyList())
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Migration session lock returned no result." }
                val result = rows.getInt(1)
                check(!rows.wasNull()) { "Migration session lock returned NULL." }
                check(!rows.next()) { "Migration session lock returned multiple rows." }
                result
            }
        }

    private fun TransactionIsolation.jdbcLevel(): Int = when (this) {
        TransactionIsolation.READ_UNCOMMITTED -> Connection.TRANSACTION_READ_UNCOMMITTED
        TransactionIsolation.READ_COMMITTED -> Connection.TRANSACTION_READ_COMMITTED
        TransactionIsolation.REPEATABLE_READ -> Connection.TRANSACTION_REPEATABLE_READ
        TransactionIsolation.SERIALIZABLE -> Connection.TRANSACTION_SERIALIZABLE
    }

    private fun restoreSettings(
        connection: Connection,
        autoCommit: Boolean?,
        isolation: Int?,
    ): Throwable? {
        var failure: Throwable? = null
        fun restore(block: () -> Unit) {
            try {
                block()
            } catch (error: Throwable) {
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        if (autoCommit != null) restore { connection.autoCommit = autoCommit }
        if (isolation != null) restore { connection.transactionIsolation = isolation }
        return failure
    }

    private fun discardConnection(lease: BorrowedConnection, failure: Throwable) {
        if (lease.invalidated) return
        lease.invalidated = true
        try {
            lease.connection.abort { it.run() }
        } catch (abortFailure: Throwable) {
            failure.addSuppressed(abortFailure)
            // 把可能仍带着锁、状态不干净的会话还回去并不安全；改为把所属连接池抽干。
            // Returning a possibly locked/dirty session is unsafe; drain the owning pool instead.
            lease.quarantined = true
            lifecycle.requestClose()
        }
    }

    override suspend fun <T> savepoint(name: String, block: suspend () -> T): T = guarded {
        val active = coroutineContext[activeConnectionKey]
            ?: error("savepoint '$name' was requested outside a transaction")
        withJdbcIo {
            active.use { connection ->
                val savepoint = try {
                    connection.setSavepoint(name)
                } catch (failure: Throwable) {
                    active.state.rollbackOnly = failure
                    throw failure
                }
                try {
                    val result = ActiveConnection(activeConnectionKey, active.state).scoped(block)
                    coroutineContext.ensureActive()
                    active.state.checkUsable()
                    connection.releaseSavepoint(savepoint)
                    result
                } catch (failure: Throwable) {
                    try {
                        connection.rollback(savepoint)
                        connection.releaseSavepoint(savepoint)
                    } catch (rollbackFailure: Throwable) {
                        active.state.rollbackOnly = rollbackFailure
                        failure.addSuppressed(rollbackFailure)
                    }
                    throw failure
                }
            }
        }
    }

    /** 请求关闭连接池；已受理的操作在连接池关闭前完成。 Requests pool shutdown; admitted operations finish before the pool closes. */
    override fun close() {
        if (lifecycle.requestClose()) {
            runCatching { closePool() }.also { lifecycle.completion.complete(it) }.getOrThrow()
        }
    }

    override suspend fun closeAsync() {
        check(coroutineContext[activeConnectionKey] == null) { "Cannot await shutdown within a transaction." }
        lifecycle.checkCanWait(coroutineContext[Job])
        if (lifecycle.requestClose()) finishClose()
        lifecycle.completion.await().getOrThrow()
    }

    private fun closePool() {
        (dataSource as? AutoCloseable)?.close()
    }

    private suspend fun finishClose(): Result<Unit> = withContext(NonCancellable) {
        runCatching { withContext(ioContext) { closePool() } }
            .also { lifecycle.completion.complete(it) }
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

    private suspend fun <T> withJdbcIo(block: suspend () -> T): T =
        // 调度器边界上的协程堆栈恢复可能丢掉被抑制的清理失败。
        // Coroutine stacktrace recovery on the dispatcher boundary can discard suppressed cleanup failures.
        withContext(ioContext) { runCatching { block() } }.getOrThrow()

    private suspend fun <T> withConnection(block: suspend (Connection) -> T): T {
        val active = coroutineContext[activeConnectionKey]
        return if (active != null) {
            withJdbcIo { active.use(block) }
        } else {
            withLease { withJdbcIo { withBorrowedConnection { lease -> block(lease.connection) } } }
        }
    }

    private suspend fun FlowCollector<SqlRow>.emitRows(
        connection: Connection,
        sql: String,
        args: List<Any?>,
    ) {
        backendStatement { connection.prepareStatement(sql) }.useBackend { statement ->
            bind(statement, args)
            if (fetchSize > 0) statement.fetchSize = fetchSize
            backendStatement { statement.executeQuery() }.useBackend { rows ->
                val meta = backendStatement { rows.metaData }
                val names = backendStatement { List(meta.columnCount) { meta.getColumnLabel(it + 1) } }
                while (true) {
                    val row = backendStatement {
                        if (!rows.next()) null else {
                            val values = ArrayList<Any?>(names.size)
                            for (index in 1..names.size) values += readValue(rows, meta, index)
                            Row(names, values)
                        }
                    } ?: break
                    emit(row)
                }
            }
        }
    }

    private suspend fun <T> optionalGeneratedKeys(block: () -> T): T? = backendStatement {
        try {
            block()
        } catch (_: SQLFeatureNotSupportedException) {
            null
        }
    }

    private suspend fun <T> backendStatement(block: () -> T): T = try {
        block()
    } catch (failure: SQLException) {
        if (dialect.name == "postgresql") coroutineContext[activeConnectionKey]?.markStatementFailure(failure)
        throw failure
    }

    private suspend inline fun <T : AutoCloseable, R> T.useBackend(block: (T) -> R): R {
        var failure: Throwable? = null
        try {
            return block(this)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                backendStatement { close() }
            } catch (closeFailure: Throwable) {
                if (failure == null) throw closeFailure
                failure.addSuppressed(closeFailure)
            }
        }
    }

    private fun bind(statement: PreparedStatement, args: List<Any?>) {
        if (queryTimeoutSeconds > 0) statement.queryTimeout = queryTimeoutSeconds
        args.forEachIndexed { index, value ->
            val position = index + 1
            when {
                value == null -> statement.setNull(position, Types.NULL)
                // `kotlin.time.Instant` 不是 JDBC 类型；按带偏移量的值发送，timestamptz 列才能接受它。
                // `kotlin.time.Instant` is not a JDBC type; send it as an
                // offset-aware value so timestamptz columns accept it.
                value is kotlin.time.Instant -> {
                    val javaInstant = java.time.Instant.ofEpochSecond(
                        value.epochSeconds,
                        value.nanosecondsOfSecond.toLong(),
                    )
                    if (dialect.timestampIsZoneAware) {
                        statement.setObject(
                            position,
                            java.time.OffsetDateTime.ofInstant(javaInstant, java.time.ZoneOffset.UTC),
                        )
                    } else {
                        // 无时区列：直接发送 UTC 墙上时间。
                        // Zone-less column: send the UTC wall clock as-is.
                        statement.setObject(
                            position,
                            java.time.LocalDateTime.ofInstant(javaInstant, java.time.ZoneOffset.UTC),
                        )
                    }
                }

                value is com.zxhhyj.storm.schema.Decimal -> {
                    if (dialect.decimalParameterCastType() == null) {
                        statement.setString(position, value.toString())
                    } else {
                        statement.setBigDecimal(position, BigDecimal(value.toString()))
                    }
                }

                // kotlin.uuid.Uuid 不是 JDBC 类型。
                // kotlin.uuid.Uuid is not a JDBC type.
                value is kotlin.uuid.Uuid -> statement.setObject(
                    position,
                    java.util.UUID.fromString(value.toString()),
                )

                else -> statement.setObject(position, value)
            }
        }
    }

    /**
     * 把 JDBC 值映射到 Storm 的规范存储值。
     *
     * 数值类型拓宽为 `Long`/`Double`（与 SQLite 路径一致）；Storm 没有对应存储类别
     * 的值——`UUID`、`JSONB`、时间戳——取它的文本形式，只要该列在 Storm 中声明为
     * 文本就能往返一致。
     *
     * Maps a JDBC value onto Storm's canonical storage values.
     *
     * Numeric types widen to `Long`/`Double` (matching the SQLite path), and anything
     * Storm has no storage class for — `UUID`, `JSONB`, timestamps — becomes its text
     * form, which round-trips as long as the column is declared as text in Storm.
     */
    private fun readValue(rows: ResultSet, metadata: ResultSetMetaData, index: Int): Any? =
        when (val value = rows.getObject(index)) {
            null -> null
            is Boolean -> value
            is Byte, is Short, is Int, is Long -> (value as Number).toLong()
            is Float, is Double -> (value as Number).toDouble()
            // 只有精确列上的 NUMERIC 才会以 BigDecimal 返回；要保留全部数字。
            // NUMERIC comes back as BigDecimal only for exact columns; keep the digits.
            is BigDecimal -> value.toPlainString()
            // JDBC 返回的是 java.time 类型；转换时不要丢失精度。
            // JDBC hands back java.time types; convert without dropping precision.
            is java.sql.Timestamp -> when (metadata.getColumnTypeName(index).lowercase()) {
                "timestamptz", "timestamp with time zone" -> value.toInstant().toKotlin()
                "timestamp", "timestamp without time zone", "datetime" -> {
                    val local = if (dialect.name == "postgresql" || dialect.name == "mysql") {
                        rows.getObject(index, java.time.LocalDateTime::class.java)
                    } else value.toLocalDateTime()
                    local.toInstant(java.time.ZoneOffset.UTC).toKotlin()
                }
                else -> value.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC).toKotlin()
            }
            is java.time.OffsetDateTime -> value.toInstant().toKotlin()
            is java.time.LocalDateTime -> value.toInstant(java.time.ZoneOffset.UTC).toKotlin()
            is String -> value
            is ByteArray -> value
            is java.util.UUID -> kotlin.uuid.Uuid.parse(value.toString())
            else -> value.toString()
        }

    private suspend fun <T> guarded(
        sql: String? = null,
        args: List<Any?>? = null,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: SQLException) {
            throw failure.classified(
                if (sql == null) null else SqlFailureContext(sql, args.orEmpty()),
            )
        }

    private fun SQLException.classified(context: SqlFailureContext?): Throwable {
        val text = message ?: "database error"
        return when (sqlState) {
            "23505" -> UniqueConstraintViolation(text, this, context)
            "23503" -> ForeignKeyViolation(text, this, context)
            "23502" -> NotNullViolation(text, this, context)
            "23514", "23P01" -> CheckConstraintViolation(text, this, context)
            "40001" -> SerializationFailure(text, this, context)
            "40P01" -> DeadlockDetected(text, this, context)
            "55P03" -> LockTimeout(text, this, context)
            // MySQL 把所有完整性失败都归入 SQLSTATE 23000；只有供应商错误号能区分它们。
            // MySQL folds every integrity failure into SQLSTATE 23000; the vendor
            // error number is the only way to tell them apart.
            "23000" -> when (errorCode) {
                1062 -> UniqueConstraintViolation(text, this, context)
                1451, 1452 -> ForeignKeyViolation(text, this, context)
                1048 -> NotNullViolation(text, this, context)
                3819, 4025 -> CheckConstraintViolation(text, this, context)
                else -> ConstraintViolation(text, this, context)
            }

            "HY000" -> when (errorCode) {
                1205 -> LockTimeout(text, this, context)
                1213 -> DeadlockDetected(text, this, context)
                else -> ErrorClassifier.classify(this, context)
            }
            // SQLite 没有 SQLState。它的驱动上报的是主结果码，把所有约束错误都折叠成 SQLITE_CONSTRAINT。
            // SQLite has no SQLState. Its driver reports the primary result code,
            // which folds every constraint into SQLITE_CONSTRAINT.
            else -> ErrorClassifier.forPrimaryCode(errorCode, text, this, context)
                ?: ErrorClassifier.classify(this, context)
        }
    }

    private fun java.time.Instant.toKotlin(): kotlin.time.Instant =
        kotlin.time.Instant.fromEpochSeconds(epochSecond, nano)

    private class BorrowedConnection(val connection: Connection) {
        var committed = false
        var invalidated = false
        var quarantined = false
    }

    private class TransactionState(val connection: Connection) {
        var rollbackOnly: Throwable? = null

        fun checkUsable() {
            rollbackOnly?.let { throw IllegalStateException("Transaction must be rolled back.", it) }
        }
    }

    private class ActiveConnection(
        key: CoroutineContext.Key<ActiveConnection>,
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

        suspend fun <T> use(block: suspend (Connection) -> T): T {
            coroutineContext.ensureActive()
            check(coroutineContext[Job].isWithin(owner)) { "Transaction scope is not active in this Job hierarchy." }
            // 在这里等待会让再次调用同一驱动的查询收集器死锁。
            // Waiting would deadlock a query collector that calls the same driver again.
            check(gate.tryLock()) { "Concurrent operations in a transaction are not supported." }
            try {
                check(!closed) { "Transaction scope has ended." }
                checkUsable()
                return block(state.connection)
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

    private class Row(
        private val names: List<String>,
        private val values: List<Any?>,
    ) : SqlRow {

        override fun columnCount(): Int = values.size

        override fun columnName(index: Int): String = names[index]

        override fun value(index: Int): Any? = values[index]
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
