@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation")

// SQLite 事务收口需聚合清理阶段的任意 Throwable 作为 suppressed，且不得在取消时跳过回滚/释放。
// SQLite transaction cleanup must aggregate any cleaning Throwable as suppressed and must not skip rollback/release on cancellation.

package com.zxhhyj.storm.driver.sqlite

import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.database.sqlite.bindArgs
import com.zxhhyj.storm.database.sqlite.requireNoSQLiteReturning
import com.zxhhyj.storm.database.sqlite.sqliteStatementCommand
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.SnapshotRow
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.error.ErrorClassifier
import com.zxhhyj.storm.error.SqlFailureContext
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.internal.serializedDatabaseDispatcher
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
/**
 * 持有一个嵌入式 SQLite 连接。独立操作会等待该连接；事务内的子操作共享它的租约。
 * 存活的游标或嵌套保存点会独占借用其事务作用域，该作用域内的冲突操作立即失败。
 * 事务上下文必须留在持有它的结构化协程作用域内。在开始同一连接上的下一个操作之前，
 * 先收集完当前查询——当 Flow 算子把生产者移到另一个协程时同样如此。
 *
 * Owns one embedded SQLite connection. Independent operations wait for the connection;
 * transaction children share its lease. A live cursor or nested savepoint exclusively
 * borrows its transaction scope, and conflicting operations in that scope fail fast.
 * A transaction context must stay within its owning structured coroutine scope.
 * Finish collecting a query before starting another operation on the same connection,
 * including when a Flow operator moves the producer into a separate coroutine.
 */
public class SQLiteDriver(
    private val connection: SQLiteConnection,
    dialect: Dialect = SqliteDialect,
) : StormDriver {

    override val dialect: Dialect = if (connection.supportsReturning) dialect else NoReturningDialect(dialect)

    private class NoReturningDialect(private val delegate: Dialect) : Dialect by delegate {
        override fun supports(feature: SqlFeature): Boolean = feature != SqlFeature.Returning && delegate.supports(feature)
    }

    private val ownedAffinity = if (connection.requiresThreadAffinity) {
        acquireThreadAffinityContext("Storm SQLite")
    } else null
    override val ioContext: CoroutineContext = ownedAffinity?.context ?: serializedDatabaseDispatcher()

    private val connectionGate = Mutex()
    private var initialized = false
    private val transactionKey = object : CoroutineContext.Key<TransactionFrame> {}
    private val streamOwner = AtomicReference<Job?>(null)
    private val closing = AtomicBoolean(false)
    private val broken = AtomicBoolean(false)
    private val closeCompletion = CompletableDeferred<Unit>()

    private inner class TransactionFrame(val protectsSettings: Boolean) : AbstractCoroutineContextElement(transactionKey) {
        val gate = Mutex()
        val active = AtomicBoolean(true)
        lateinit var owner: Job
    }

    override suspend fun execute(sql: String, args: List<Any?>): Long = withDriverContext {
        withLease {
            val type = sqliteStatementCommand(sql)
            checkTransactionSql(sql, type)
            val foreignKeys = foreignKeysSetting(sql, args)
            if (foreignKeys != null) {
                configureForeignKeys(sql, foreignKeys)
                0L
            } else if (type !in DML_STATEMENTS) {
                execRaw(sql, args)
                0L
            } else {
                withPinnedConnection {
                    // WITH 可能引出的是 SELECT；只看 changes() 可能报出之前某次 DML 的计数。
                    // WITH may introduce a SELECT; changes() alone could report a prior DML count.
                    val before = if (type == "WITH") scalarLong(TOTAL_CHANGES_SQL) else null
                    execRaw(sql, args)
                    if (type == "WITH" && scalarLong(TOTAL_CHANGES_SQL) == before) {
                        0L
                    } else scalarLong(CHANGES_SQL) ?: 0L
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
        return withDriverContext {
            withLease {
                checkTransactionSql(sql)
                withPinnedConnection {
                    execRaw(sql, args)
                    val count = scalarLong(CHANGES_SQL) ?: 0L
                    InsertResult(count, if (count == 1L) scalarLong(LAST_INSERT_ID_SQL) else null)
                }
            }
        }
    }

    override fun fetch(sql: String, args: List<Any?>): Flow<SqlRow> = flow {
        withLease {
            checkTransactionSql(sql)
            val foreignKeys = foreignKeysSetting(sql, args)
            if (foreignKeys != null) {
                withContext(ioContext) { configureForeignKeys(sql, foreignKeys) }
                return@withLease
            }
            val outsideTransaction = currentCoroutineContext()[transactionKey] == null
            if (outsideTransaction) streamOwner.store(currentCoroutineContext()[Job])
            var statement: SQLiteStatement? = null
            var primary: Throwable? = null
            try {
                withContext(ioContext) {
                    classified(sql, args) {
                        statement = connection.prepareAsync(sql)
                        statement!!.bindArgs(args)
                    }
                }
                val cursor = checkNotNull(statement)
                var names: List<String>? = null
                while (true) {
                    val row = withContext(ioContext) {
                        classified(sql, args) {
                            if (!cursor.stepAsync()) null else {
                                val columns = names ?: List(cursor.getColumnCount()) {
                                    cursor.getColumnName(it)
                                }.also { names = it }
                                SnapshotRow(columns, List(columns.size) { readValue(cursor, it) })
                            }
                        }
                    } ?: break
                    emit(row)
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    withContext(NonCancellable + ioContext) {
                        statement?.let { classified(sql, args) { it.close() } }
                    }
                } catch (closeFailure: Throwable) {
                    if (primary == null) throw closeFailure
                    primary.addSuppressed(closeFailure)
                } finally {
                    if (outsideTransaction) streamOwner.store(null)
                }
            }
        }
    }

    override suspend fun <T> transaction(immediate: Boolean, block: suspend () -> T): T = withDriverContext {
        check(currentCoroutineContext()[transactionKey] == null) {
            "A SQLite transaction is already active in this context; use a savepoint"
        }
        withLease {
            val begin = if (immediate || connection.hasConnectionPool) BEGIN_IMMEDIATE_SQL else BEGIN_SQL
            transactionFrame(begin, END_SQL, ROLLBACK_SQL, block = block)
        }
    }

    /**
     * 在单条物理连接上，SERIALIZABLE 会为延迟事务关闭 read_uncommitted，readOnly 会
     * 打开 query_only，并覆盖 immediate。池化的平台连接只支持默认的可写、immediate
     * 模式。显式设置会限制直接改连接的原始 SQL；readOnly 不是操作系统级的只读文件
     * 句柄，也不是防止直接使用连接的安全边界。
     *
     * On a single physical connection, SERIALIZABLE disables read_uncommitted and
     * readOnly enables query_only for a deferred transaction, overriding immediate.
     * Pooled platform connections support only the default writable, immediate mode.
     * Explicit settings restrict raw connection-changing SQL; readOnly is not an
     * OS-level read-only file handle or a security boundary against direct connection use.
     */
    override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T {
        require(options.isolation == null || options.isolation == TransactionIsolation.SERIALIZABLE) {
            "SQLite does not support the requested isolation level: ${options.isolation}"
        }
        if (connection.hasConnectionPool) {
            require(options.isolation == null && !options.readOnly && options.immediate) {
                "Pooled platform SQLite does not support explicit isolation, read-only, or deferred transactions"
            }
        }
        if (options.isolation == null && !options.readOnly) return transaction(options.immediate, block)

        return withDriverContext {
            check(currentCoroutineContext()[transactionKey] == null) {
                "A SQLite transaction is already active in this context; use a savepoint"
            }
            withLease {
                withTransactionSettings(options) {
                    val begin = if (options.immediate && !options.readOnly) BEGIN_IMMEDIATE_SQL else BEGIN_SQL
                    transactionFrame(begin, END_SQL, ROLLBACK_SQL, protectsSettings = true, block = block)
                }
            }
        }
    }

    private suspend fun <T> withTransactionSettings(options: TransactionOptions, block: suspend () -> T): T {
        check(!connection.inTransaction()) { "SQLite connection already has a transaction" }
        val previous = mutableListOf<Pair<String, Long>>()
        suspend fun configure(name: String, value: Long) {
            val original = readTransactionPragma(name)
            previous += name to original
            if (original != value) setTransactionPragma(name, value)
        }

        var primary: Throwable? = null
        try {
            if (options.isolation != null) configure("read_uncommitted", 0L)
            if (options.readOnly) configure("query_only", 1L)
            return block()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var restoreFailure: Throwable? = null
            for ((name, original) in previous.asReversed()) {
                try {
                    setTransactionPragma(name, original)
                } catch (failure: Throwable) {
                    if (restoreFailure == null) restoreFailure = failure
                    else restoreFailure.addSuppressed(failure)
                }
            }
            if (restoreFailure != null) {
                broken.store(true)
                requestClose()
                if (primary == null) {
                    throw TransactionCommittedException(
                        "SQLite transaction committed but settings could not be restored; connection will close",
                        restoreFailure,
                        this,
                    )
                }
                primary.addSuppressed(IllegalStateException("Could not restore SQLite transaction settings; connection will close", restoreFailure))
            }
        }
    }

    private suspend fun readTransactionPragma(name: String): Long {
        val value = scalarLong("PRAGMA $name;")
        require(value == 0L || value == 1L) { "SQLite connection does not expose PRAGMA $name" }
        return checkNotNull(value)
    }

    private suspend fun setTransactionPragma(name: String, value: Long) {
        execControl("PRAGMA $name = $value;")
        check(readTransactionPragma(name) == value) { "SQLite connection did not apply PRAGMA $name" }
    }

    override suspend fun <T> savepoint(name: String, block: suspend () -> T): T = withDriverContext {
        if (currentCoroutineContext()[transactionKey] == null && connection.hasConnectionPool) {
            transaction(immediate = true) { savepoint(name, block) }
        } else {
            val identifier = "\"${name.replace("\"", "\"\"")}\""
            withLease {
                val release = "RELEASE SAVEPOINT $identifier;"
                val rollback = "ROLLBACK TO SAVEPOINT $identifier;"
                // 较旧的 Android 版本会把 ROLLBACK TO 判定为回滚外层事务。
                // Older Android versions classify ROLLBACK TO as an outer transaction rollback.
                transactionFrame(
                    "SAVEPOINT $identifier;", release,
                    if (connection.hasConnectionPool) ";$rollback" else rollback,
                    release, block,
                )
            }
        }
    }

    private suspend fun <T> transactionFrame(
        begin: String,
        commit: String,
        rollback: String,
        release: String? = null,
        block: suspend () -> T,
        protectsSettings: Boolean = false,
    ): T {
        val frame = TransactionFrame(protectsSettings || currentCoroutineContext()[transactionKey]?.protectsSettings == true)
        execControl(begin)
        try {
            val result = withContext(frame) {
                frame.owner = checkNotNull(currentCoroutineContext()[Job])
                block()
            }
            currentCoroutineContext().ensureActive()
            frame.active.store(false)
            check(!broken.load()) { "SQLite transaction is unusable after a failed rollback" }
            execControl(commit)
            return result
        } catch (primary: Throwable) {
            frame.active.store(false)
            try {
                execControl(rollback)
                if (release != null) execControl(release)
            } catch (rollbackFailure: Throwable) {
                primary.addSuppressed(rollbackFailure)
                // 事务状态未知；不要把这条连接借给其他调用方。
                // The transaction state is unknown; do not lend this connection to another caller.
                broken.store(true)
                requestClose()
            }
            throw primary
        } finally {
            frame.active.store(false)
        }
    }

    private suspend fun <T> withDriverContext(block: suspend () -> T): T {
        if (currentCoroutineContext()[transactionKey] == null) {
            check(!closing.load()) { "SQLite driver is closed" }
        }
        // JVM 上的协程堆栈恢复在复制异常时会丢掉其中的清理失败。
        // JVM coroutine stacktrace recovery can copy exceptions without their cleanup failures.
        return withContext(ioContext) { runCatching { block() } }.getOrThrow()
    }

    private suspend fun <T> withLease(block: suspend () -> T): T {
        val context = currentCoroutineContext()
        val frame = context[transactionKey]
        if (frame != null) {
            check(!broken.load()) { "SQLite transaction is unusable after a failed rollback" }
            check(frame.active.load() && context[Job].isWithin(frame.owner)) {
                "SQLite transaction context is no longer active or is used by a detached coroutine"
            }
            check(frame.gate.tryLock()) {
                "Concurrent SQLite operations in the same transaction scope are not supported while a cursor or savepoint is active"
            }
            try {
                return block()
            } finally {
                frame.gate.unlock()
            }
        }

        check(!context[Job].isWithin(streamOwner.load())) {
            "Finish collecting the SQLite query before starting another operation on this connection"
        }
        check(!closing.load()) { "SQLite driver is closed" }
        connectionGate.lock()
        try {
            check(!closing.load()) { "SQLite driver is closed" }
            if (!initialized) initializeConnection()
            return block()
        } finally {
            connectionGate.unlock()
        }
    }

    private suspend fun initializeConnection() {
        try {
            withContext(ioContext) {
                check(!connection.inTransaction()) { "SQLite driver initialization requires an idle connection" }
                connection.setForeignKeysEnabled(true)
                check(scalarLong("PRAGMA foreign_keys;") == 1L) { "SQLite connection did not enable foreign keys" }
            }
            initialized = true
        } catch (failure: Throwable) {
            requestClose()
            throw failure
        }
    }

    private fun Job?.isWithin(owner: Job?): Boolean {
        if (owner == null) return false
        var job = this
        while (job != null) {
            if (job === owner) return true
            job = job.parent
        }
        return false
    }

    /**
     * 立即拒绝新的租约；用 [closeAsync] 等待物理关闭。
     *
     * Rejects new leases immediately; use [closeAsync] to wait for physical closure.
     */
    override fun close() {
        requestClose()
        if (closeCompletion.isCompleted) closeCompletion.getCompleted()
    }

    override suspend fun closeAsync() {
        val context = currentCoroutineContext()
        check(context[transactionKey] == null && !context[Job].isWithin(streamOwner.load())) {
            "Cannot await SQLite close from a transaction or query using the connection"
        }
        requestClose()
        closeCompletion.await()
    }

    private fun requestClose() {
        if (!closing.compareAndSet(false, true)) return
        CoroutineScope(ioContext).launch {
            connectionGate.lock()
            finishClose()
        }
    }

    private suspend fun finishClose() {
        try {
            try {
                if (broken.load() && connection.requiresThreadAffinity && connection.inTransaction()) {
                    execControl(ROLLBACK_SQL)
                }
            } finally {
                connection.closeAsync()
            }
            closeCompletion.complete(Unit)
        } catch (failure: Throwable) {
            closeCompletion.completeExceptionally(failure)
        } finally {
            try {
                // 关掉所属调度器之前，先在该调度器上恢复所有等待 closeAsync 的协程。
                // Resume any closeAsync waiter on the owned dispatcher before shutting it down.
                ownedAffinity?.close()
            } finally {
                connectionGate.unlock()
            }
        }
    }

    private suspend fun <T> withPinnedConnection(block: suspend () -> T): T {
        if (!connection.hasConnectionPool || connection.inTransaction()) return block()
        // Android 的连接池可能把 DML 和它的 changes()/rowid 查询分到不同连接上。
        // Android's pool can send the DML and its changes()/rowid lookup to different connections.
        execControl(BEGIN_IMMEDIATE_SQL)
        try {
            val result = block()
            execControl(END_SQL)
            return result
        } catch (primary: Throwable) {
            try {
                execControl(ROLLBACK_SQL)
            } catch (rollbackFailure: Throwable) {
                primary.addSuppressed(rollbackFailure)
                broken.store(true)
                requestClose()
            }
            throw primary
        }
    }

    private suspend fun execControl(sql: String) = classified(sql, emptyList()) { connection.executeAsync(sql) }

    private suspend fun execRaw(sql: String, args: List<Any?> = emptyList()) = classified(sql, args) {
        connection.prepareAsync(sql).use {
            it.bindArgs(args)
            while (it.stepAsync()) Unit
        }
    }

    private suspend fun scalarLong(sql: String): Long? = classified(sql, emptyList()) {
        connection.prepareAsync(sql).use { if (it.stepAsync()) it.getLong(0) else null }
    }

    private fun foreignKeysSetting(sql: String, args: List<Any?>): Boolean? {
        if (args.isNotEmpty() || !sql.contains("foreign_keys", ignoreCase = true)) return null
        val match = FOREIGN_KEYS_SETTING.matchEntire(sql) ?: return null
        val value = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
            .removeSurrounding("'").removeSurrounding("\"")
        return when (value.uppercase()) {
            "ON", "TRUE", "YES" -> true
            "OFF", "FALSE", "NO" -> false
            else -> value.toLongOrNull()?.let { it > 0L } ?: run {
                require(!connection.hasConnectionPool) { "Use an explicit boolean value for PRAGMA foreign_keys on a pooled SQLite connection" }
                null
            }
        }
    }

    private suspend fun configureForeignKeys(sql: String, enabled: Boolean) = classified(sql, emptyList()) {
        // SQLite 在事务内会忽略对 foreign_keys 的修改。
        // SQLite ignores changes to foreign_keys inside a transaction.
        if (!connection.inTransaction()) connection.setForeignKeysEnabled(enabled)
    }

    private suspend fun checkTransactionSql(sql: String, type: String? = null) {
        if (!connection.supportsReturning) requireNoSQLiteReturning(sql)
        if (currentCoroutineContext()[transactionKey]?.protectsSettings != true) return
        require((type ?: sqliteStatementCommand(sql)) in OPTION_SAFE_STATEMENTS || READ_PRAGMA.matches(sql)) {
            "Raw transaction control and connection-changing statements are unavailable in a SQLite transaction with explicit settings"
        }
    }

    private suspend inline fun <T> classified(sql: String, args: List<Any?>, block: suspend () -> T): T =
        try {
            block()
        } catch (failure: Throwable) {
            throw ErrorClassifier.classify(failure, SqlFailureContext(sql, args))
        }

    private fun readValue(statement: SQLiteStatement, index: Int): Any? =
        when (statement.getColumnType(index)) {
            DataType.NULL -> null
            DataType.INTEGER -> statement.getLong(index)
            DataType.REAL -> statement.getDouble(index)
            DataType.TEXT -> statement.getText(index)
            DataType.BLOB -> statement.getBlob(index)
            DataType.BOOLEAN -> statement.getLong(index)
            DataType.JSON -> statement.getText(index)
            DataType.TIMESTAMP -> statement.getText(index)
            DataType.UUID -> statement.getText(index)
            DataType.DECIMAL -> statement.getText(index)
        }

    private companion object {
        const val BEGIN_SQL = "BEGIN TRANSACTION;"
        const val BEGIN_IMMEDIATE_SQL = "BEGIN IMMEDIATE TRANSACTION;"
        const val END_SQL = "END TRANSACTION;"
        const val ROLLBACK_SQL = "ROLLBACK TRANSACTION;"
        const val CHANGES_SQL = "SELECT changes()"
        const val TOTAL_CHANGES_SQL = "SELECT total_changes()"
        const val LAST_INSERT_ID_SQL = "SELECT last_insert_rowid()"
        val DML_STATEMENTS = setOf("INSERT", "UPDATE", "DELETE", "REPLACE", "WITH")
        val FOREIGN_KEYS_SETTING = Regex(
            """(?i)\s*PRAGMA\s+(?:\w+\s*\.\s*)?(?:foreign_keys|"foreign_keys"|`foreign_keys`|\[foreign_keys\])\s*(?:=\s*([^;]+?)|\(\s*([^)]*?)\s*\))\s*;?\s*"""
        )
        val OPTION_SAFE_STATEMENTS = DML_STATEMENTS + setOf("SELECT", "VALUES", "CREATE", "DROP", "ALTER", "ANALYZE", "REINDEX")
        val READ_PRAGMA = Regex(
            """(?i)\s*PRAGMA\s+(?:\w+\s*\.\s*)?(?:""" +
                """(?:query_only|read_uncommitted|foreign_keys|journal_mode|synchronous|busy_timeout|user_version|schema_version|""" +
                """application_id|database_list|compile_options|encoding|page_count|freelist_count|page_size|cache_size|locking_mode|data_version|table_list)""" +
                """|(?:table_info|table_xinfo|index_info|index_xinfo|index_list|foreign_key_list)\s*\([^;]*\))\s*;?\s*"""
        )
    }
}
