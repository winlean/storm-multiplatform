@file:Suppress("level:noSwallowCancellation")

// 事务完成处理需先捕获驱动调用结果（含取消）以决定提交/回滚，再由外层在调度器返回时抛出优先失败，故此处有意统一处理 CancellationException。
// Transaction completion must capture the driver outcome (including cancellation) to decide commit/rollback and then rethrow priority failures; CancellationException is intentionally handled here.

package com.zxhhyj.storm.database

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.TransactionScopeImpl
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.interfaces.TransactionScope
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.InterceptingDriver
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.internal.runBlockingOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration

/**
 * 具体的读写数据库。
 *
 * 请通过 [ReadWriteDatabase] 工厂函数（驱动形式、SQLite 连接形式或 DSL 形式）构建，
 * 而不是直接调用构造函数；工厂会构建 [ReadWriteDatabaseConfig]，由它驱动模式迁移、
 * 版本记录与生命周期回调。主构造函数暴露为 `internal`，调用方无法绕过模式/迁移机制。
 *
 * 在 [ReadOnlyDatabase] 之上增加写入能力（[execSQL]、[transaction]、迁移记录等）。
 * 所有执行都委托给 [StormDriver]，因此同一个类既能服务嵌入式 SQLite 文件，
 * 也能服务客户端/服务器后端。
 *
 * Concrete read-write database.
 *
 * Construct via the [ReadWriteDatabase] factory functions (driver form, SQLite
 * connection form, or DSL form) rather than calling the constructor directly;
 * the factory builds a [ReadWriteDatabaseConfig] that drives schema migration,
 * version bookkeeping and lifecycle callbacks. The primary constructor is
 * exposed as `internal` so callers cannot bypass the schema/migration
 * machinery.
 *
 * Extends [ReadOnlyDatabase] with write capability ([execSQL], [transaction],
 * migration bookkeeping, etc.). All execution is
 * delegated to a [StormDriver], so the same class serves an embedded SQLite
 * file and a client/server backend.
 */
public open class ReadWriteDatabase internal constructor(
    driver: StormDriver,
    private val config: ReadWriteDatabaseConfig,
) : ReadOnlyDatabase(driver) {

    /**
     * 配置的模式版本；外部模式由调用方自行管理版本。
     *
     * Configured schema version; external schemas are versioned by the caller.
     */
    public val version: Int = config.version

    /** 该数据库配置的模式管理模式。 Schema-management mode this database was configured with. */
    public val schemaManagement: SchemaManagement = config.schemaManagement

    /**
     * 执行 [sql]，但不推断哪些表需要失效通知。
     *
     * Executes [sql] without inferring which tables require invalidation.
     */
    @ExperimentalStormApi
    public suspend fun execSQL(sql: String): Long = driver.execute(sql)

    /**
     * 执行带绑定参数 [args] 的 [sql]，但不推断哪些表需要失效通知。
     *
     * Executes [sql] with bound [args], without inferring which tables require invalidation.
     */
    @ExperimentalStormApi
    public suspend fun execSQL(sql: String, args: List<Any?>): Long =
        driver.execute(sql, args)

    /**
     * 执行原生 SQL，并在写入成功后标记声明过的 [affectedTables]。失效通知在语句返回后广播；
     * 处在事务内时推迟到提交。
     *
     * Executes raw SQL and marks the declared [affectedTables] after a successful write.
     * Invalidation is broadcast when the statement returns, or deferred to commit inside a
     * transaction.
     */
    @ExperimentalStormApi
    public suspend fun execSQL(
        sql: String,
        args: List<Any?> = emptyList(),
        affectedTables: Collection<Table>,
    ): Long = withContext(ioContext) {
        val count = driver.execute(sql, args, affectedTables.mapTo(mutableSetOf()) { it.tableName })
        notifyTablesWritten(affectedTables.mapTo(mutableSetOf()) { it.tableName })
        count
    }

    /**
     * 执行单条插入；后端给出整数主键时返回该主键。
     *
     * Runs a single insert and returns its integer primary key if the backend supplied it.
     */
    public suspend fun insertReturningId(sql: String, args: List<Any?>, table: Table): Long? =
        executeInsertResult(sql, args, table).generatedId

    internal suspend fun executeInsertResult(sql: String, args: List<Any?>, table: Table): InsertResult {
        val tables = setOf(table.tableName)
        val key = table.columns.values.filter { it.isPrimaryKey }.singleOrNull()?.takeIf { it.dataType == DataType.INTEGER }
        val result = when {
            key != null && dialect.supports(SqlFeature.Returning) -> driver.executeInsert(
                dialect.insertReturningKeySql(sql, key.fieldName), args, InsertKeySource.Returning, tables,
            )
            key?.isAutoincrement == true -> driver.executeInsert(sql, args, InsertKeySource.Driver, tables)
            // 没有标识列时，连接上「最后生成的键」可能来自更早的一次插入。
            // Without an identity column, a connection's last generated key can belong to an older insert.
            else -> InsertResult(driver.execute(sql, args, tables), null)
        }
        if (result.rowsAffected > 0L) notifyTablesWritten(tables)
        return result
    }

    protected override fun onClosed() {
        config.onClose(this)
    }

    /** 请求关闭并等待在途工作释放驱动。 Requests shutdown and waits for in-flight work to release the driver. */
    public override suspend fun shutdown() {
        check(!isInTransaction()) { "Cannot await shutdown from an active transaction." }
        super.shutdown()
    }

    private val tableChangeListeners: MutableList<TableChangeListener> = mutableListOf()

    /**
     * 注册一个提交后的变更监听；任何插件/应用都能注册任意多个。关闭返回的句柄即注销。
     *
     * Registers a listener notified when tables are written; any plugin or application can
     * register as many as it likes. Close the returned handle to unregister.
     */
    public fun attachTableChangeListener(listener: TableChangeListener): HookRegistration {
        tableChangeListeners += listener
        return HookRegistration { tableChangeListeners -= listener }
    }

    /**
     * 广播"这些表被写过了"，监听器异常被隔离，不影响写结果。
     *
     * Broadcasts that these tables have been written; listener failures are isolated and do
     * not affect the write result.
     */
    internal fun broadcastTablesWritten(tables: Set<String>) {
        if (tables.isEmpty()) return
        for (listener in tableChangeListeners.toList()) {
            runCatching { listener.onTablesWritten(tables) }
        }
    }

    private companion object {

        const val SCHEMA_VERSION_KEY = "schema_version"

        const val SAVEPOINT_PREFIX = "storm_sp_"
    }

    private object StormMetaTable : Table("storm_meta") {
        val key = varchar("key").primaryKey()
        val value = long("value").notNull()
    }

    private val transactionKey = object : CoroutineContext.Key<TransactionContext> {}
    // 配置的驱动排在可选日志层之前；拦截器同样把物理提交委派给下层。
    // The configured driver precedes optional logging; interceptors also delegate physical commits.
    private val transactionDriver = (config.driver as? InterceptingDriver)?.transactionDriver ?: config.driver

    @OptIn(ExperimentalAtomicApi::class)
    private class TransactionContext(
        key: CoroutineContext.Key<TransactionContext>,
        val scope: TransactionScopeImpl,
        private val parent: TransactionContext?,
    ) : AbstractCoroutineContextElement(key) {
        val active = AtomicBoolean(true)
        lateinit var owner: Job

        private class Completion(val order: Long, val block: (Boolean) -> Unit, val next: Completion?)

        // 在保存点内的两次登记之间，兄弟对象可能已经登记到父级上了。
        // A sibling can register on the parent between two registrations in a savepoint.
        private val nextOrder: AtomicLong = parent?.nextOrder ?: AtomicLong(0L)
        private val completions = AtomicReference<Completion?>(null)

        fun register(block: (Boolean) -> Unit, order: Long = nextOrder.fetchAndAdd(1L)) {
            while (true) {
                val head = completions.load()
                if (completions.compareAndSet(head, Completion(order, block, head))) return
            }
        }

        fun complete(committed: Boolean) {
            val head = completions.exchange(null) ?: return
            val pending = generateSequence(head) { it.next }
            if (committed && parent != null) {
                pending.forEach { parent.register(it.block, it.order) }
            } else {
                val ordered = if (committed) pending.sortedBy { it.order } else pending.sortedByDescending { it.order }
                ordered.forEach { runCatching { it.block(committed) } }
            }
        }
    }

    @OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
    private suspend fun currentTransaction(): TransactionContext? =
        coroutineContext[transactionKey]?.also { transaction ->
            check(transaction.active.load()) { "The transaction has already ended." }
            var job = coroutineContext[Job]
            while (job != null && job !== transaction.owner) job = job.parent
            if (job == null) throw IllegalStateException("Transaction context cannot be used by a detached coroutine.")
        }

    /** 当前协程是否处在本数据库的事务内。 Whether this coroutine is currently inside a transaction on this database. */
    public suspend fun isInTransaction(): Boolean = currentTransaction() != null

    /**
     * 在所在事务或保存点结束时调用一次 [block]：外层提交按 FIFO 顺序，回滚按 LIFO 顺序；
     * 不在事务内时立即以 `true` 调用。回调抛出的异常会被忽略。
     *
     * Runs [block] once the surrounding transaction or savepoint ends: at the outer commit in
     * FIFO order, on rollback in LIFO order, and immediately with `true` outside a transaction.
     * Failures thrown by the callback are ignored.
     */
    public suspend fun onTransactionCompletion(block: (committed: Boolean) -> Unit) {
        val frame = currentTransaction()
        if (frame == null) runCatching { block(true) } else frame.register(block)
    }

    internal suspend fun notifyTableWritten(tableName: String) = notifyTablesWritten(setOf(tableName))

    private suspend fun notifyTablesWritten(tables: Set<String>) {
        if (tables.isEmpty()) return
        val current = currentTransaction()
        if (current != null) {
            current.scope.markDirty(tables)
        } else {
            broadcastTablesWritten(tables)
        }
    }

    /**
     * 标记被原生 SQL 或数据库副作用改动过的表；处在事务内时失效通知推迟到提交。
     *
     * Marks tables changed by raw SQL or database-side effects; inside a transaction the
     * notification is deferred until commit.
     */
    public suspend fun invalidateTables(vararg tables: Table) {
        notifyTablesWritten(tables.mapTo(mutableSetOf()) { it.tableName })
    }

    internal suspend fun initialize(): ReadWriteDatabase {
        try {
            if (schemaManagement != SchemaManagement.OFF) require(version >= 1) { "Database version must be >= 1" }
            initializeSchema()
            return this
        } catch (failure: Throwable) {
            throw failure
        }
    }

    private suspend fun initializeSchema() {
        when (schemaManagement) {
            SchemaManagement.MANAGED -> {
                applyMigrations()
                runOpenCallback()
            }
            SchemaManagement.EXTERNAL -> return runOpenCallback()
            SchemaManagement.VERIFY_ONLY -> verifySchemaVersion()
            SchemaManagement.OFF -> return
        }
        validateSchema(config.validationTables)
    }

    private suspend fun runOpenCallback() {
        transaction { config.onCreate(this@ReadWriteDatabase) }
    }

    private suspend fun applyMigrations() {
        val migrations = config.migrations.steps.toList()

        // 读 → 迁移 → 写由同一个事务覆盖。如果多个进程同时启动，范围只要再小一点，就可能有两个进程
        // 读到同一个版本号，并各自执行同一次迁移。
        // One transaction covers read → migrate → write. With several processes
        // starting at once, anything less lets two of them see the same version and
        // both run the same migration.
        runTransaction(TransactionOptions(), timeout = null, migration = true) {
            createTable(StormMetaTable, ifNotExists = true)
            val currentVersion = readSchemaVersion() ?: 0

            when {
                currentVersion == 0 -> {
                    config.onDatabaseCreate(this@ReadWriteDatabase)
                    writeSchemaVersion(version)
                }

                currentVersion != version -> try {
                    doMigrate(currentVersion, migrations)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "Database initialization failed during migration (v$version): " +
                                "${e.message}. Check your migration chain.",
                        e,
                    )
                }
            }
        }
    }

    private suspend fun verifySchemaVersion() {
        val current = try {
            readSchemaVersion()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            throw IllegalStateException("Cannot verify schema version: failed to read storm_meta.schema_version: ${e.message}", e)
        }
        checkNotNull(current) { "Cannot verify schema version: storm_meta has no '$SCHEMA_VERSION_KEY' row." }
        check(current == version) {
            "Database is at schema version v$current but this build expects v$version. Run migrations before opening in VerifyOnly mode."
        }
    }

    private suspend fun readSchemaVersion(): Int? {
        val frag = Renderer.renderSelect(
            dialect,
            Normalizer.normalize(
                form(StormMetaTable)
                    .select(StormMetaTable.value)
                    .where { key eq SCHEMA_VERSION_KEY }
                    .buildSelectStmt()
            )
        )
        val row = fetch(frag.sql, frag.args).firstOrNull() ?: return null
        val raw = row.value(0)
        check(raw is Long) { "storm_meta.schema_version must be an integer." }
        if (raw < 0L || raw > Int.MAX_VALUE.toLong()) {
            throw IllegalStateException(
                "storm_meta.schema_version = $raw is outside the valid Int range " +
                        "[0, ${Int.MAX_VALUE}]. Storm stores the version as an Int, so any " +
                        "value above ${Int.MAX_VALUE} or below 0 cannot be migrated against. " +
                        "This usually means an external writer (a migration script, a " +
                        "downstream tool, or a corrupted meta row) set a value that " +
                        "does not fit. Inspect the value with " +
                        "`SELECT value FROM storm_meta WHERE key = 'schema_version';` " +
                        "and correct it manually before reopening the database, or bump " +
                        "the version through the normal migration flow."
            )
        }
        return raw.toInt()
    }

    private suspend fun writeSchemaVersion(value: Int) {
        // SQLite 直到 3.24 才支持 UPSERT，而 Android 系统自带的 SQLite 比这更早，因此可移植写法只在
        // 后端不支持 OR REPLACE 的地方使用。标识符按方言加引号：`key` 在 MySQL 中是保留字。
        // SQLite gained UPSERT in 3.24, which Android's system SQLite predates, so
        // the portable spelling is only used where the backend lacks OR REPLACE.
        // Identifiers are quoted per dialect: `key` is reserved in MySQL.
        val table = dialect.quoteIdentifier("storm_meta")
        val keyCol = dialect.quoteIdentifier("key")
        val valueCol = dialect.quoteIdentifier("value")
        val sql = when {
            dialect.supports(SqlFeature.InsertOrReplace) ->
                "INSERT OR REPLACE INTO $table ($keyCol, $valueCol) VALUES (?, ?);"

            dialect.supports(SqlFeature.UpsertOnDuplicateKey) ->
                "INSERT INTO $table ($keyCol, $valueCol) VALUES (?, ?) " +
                        "ON DUPLICATE KEY UPDATE $valueCol = VALUES($valueCol);"

            else ->
                "INSERT INTO $table ($keyCol, $valueCol) VALUES (?, ?) " +
                        "ON CONFLICT ($keyCol) DO UPDATE SET $valueCol = excluded.$valueCol;"
        }
        execSQL(sql, listOf(SCHEMA_VERSION_KEY, value.toLong()))
    }

    private suspend fun doMigrate(current: Int, migrations: List<MigrationStep>) {
        if (current > version) {
            val hint = if (migrations.any { it.from == version && it.to == current })
                "A migration from v$version to v$current IS registered, but you need a " +
                        "downgrade in the OPPOSITE direction (v$current → v$version)."
            else
                "Bump the app's version, add a downgrade migration, or delete the on-disk " +
                        "file and re-open with the correct version."
            error(
                "Database is at schema version v$current but the app expects v$version. " +
                        "Cannot migrate backwards. $hint"
            )
        }
        if (current == version) return
        if (migrations.isEmpty()) {
            val hint = if (current == 0)
                "The database appears to be corrupted (schema version is 0)."
            else
                "Pass a non-empty migrations plan to the ReadWriteDatabase factory, " +
                        "e.g. ReadWriteDatabase(conn, version = 2, " +
                        "migrations = { migrate(1, 2) { ... } }, ...)."
            error("No migrations registered to go from v$current to v$version. $hint")
        }
        val bySource = migrations.associateBy { it.from }
        val path = mutableListOf<MigrationStep>()
        var cursor = current
        while (cursor < version) {
            val step = bySource[cursor] ?: error(
                "Migration chain incomplete: no migration starts at v$cursor to reach v$version."
            )
            check(step.to <= version) {
                "Migration from v${step.from} to v${step.to} overshoots target v$version."
            }
            path += step
            cursor = step.to
        }
        // 执行 DDL 之前先校验完整路径，因为有些后端会立即提交 DDL。
        // Validate the full path before executing DDL, which some backends commit immediately.
        for (step in path) step.block(this@ReadWriteDatabase)
        writeSchemaVersion(version)
    }

    /**
     * 在事务内执行 [block]（嵌套时使用保存点），失败自动回滚，成功后通知观察者。事务原语由
     * [StormDriver] 提供，因此客户端/服务端后端使用自己的事务管理，调用方看到的语义一致。
     * 显式隔离级别与访问模式只作用于外层事务；[timeout] 只限制取得连接之后的函数体，
     * 提交前取消会回滚，但仍受后端的 I/O 超时约束。
     *
     * Runs [block] inside a transaction (or a savepoint if nested), rolling back
     * automatically on failure and notifying observers on success.
     *
     * The transaction primitives themselves are owned by the [StormDriver], so a
     * client/server backend uses its own transaction management while callers see
     * the same semantics. Explicit isolation and access mode apply to the outer
     * transaction only. [timeout] limits the body after acquiring the connection;
     * cancellation before commit rolls back, subject to the backend's I/O timeout.
     */
    public suspend fun <T> transaction(
        options: TransactionOptions = TransactionOptions(),
        timeout: Duration? = null,
        block: suspend TransactionScope.() -> T,
    ): T = runTransaction(options, timeout, migration = false, block = block)

    @OptIn(ExperimentalAtomicApi::class)
    private suspend fun <T> runTransaction(
        options: TransactionOptions,
        timeout: Duration?,
        migration: Boolean,
        block: suspend TransactionScope.() -> T,
    ): T {
        val parent = currentTransaction()
        require(parent == null || options == TransactionOptions()) {
            "Nested transactions inherit the outer transaction's options."
        }
        require(timeout == null || (timeout.isPositive() && timeout.isFinite())) {
            "Transaction timeout must be positive and finite."
        }
        val depth = parent?.scope?.depth?.plus(1) ?: 0
        val savepointName = if (parent == null) "" else SAVEPOINT_PREFIX + depth
        val scope = TransactionScopeImpl(this, depth, savepointName)
        val frame = TransactionContext(transactionKey, scope, parent)
        var bodyCompleted = false
        val work: suspend () -> T = {
            val value = withContext(frame) {
                frame.owner = checkNotNull(coroutineContext[Job])
                if (timeout == null) scope.block() else withTimeout(timeout) { scope.block() }
            }
            bodyCompleted = true
            value
        }
        var driverFailure: Throwable? = null
        val result = try {
            withContext(ioContext) {
                val outcome = runCatching {
                    // 深层嵌套的挂起代码块可能在不重新派发的情况下就跑完，从而耗尽 JVM 栈。
                    // Deeply nested suspend blocks can complete undispatched and exhaust the JVM stack.
                    if (depth > 0 && depth % 16 == 0) yield()
                    when {
                        migration -> {
                            check(parent == null) { "Schema initialization requires an outer transaction." }
                            driver.migrationTransaction(work)
                        }
                        parent == null -> driver.transaction(options, work)
                        else -> driver.savepoint(savepointName, work)
                    }
                }
                frame.active.store(false)
                val failure = outcome.exceptionOrNull()
                driverFailure = failure
                val committed = failure == null || (parent == null && bodyCompleted &&
                        failure is TransactionCommittedException && failure.driver === transactionDriver)
                frame.complete(committed)
                if (committed) {
                    if (parent == null) broadcastTablesWritten(scope.dirtyTables) else parent.scope.markDirty(scope.dirtyTables)
                }
                outcome
            }
        } catch (cancelled: CancellationException) {
            // 返回调度器上的即时取消，不能让一个已经确定的失败被掩盖。
            // Prompt cancellation on the return dispatcher must not hide an already known failure.
            throw driverFailure ?: cancelled
        }
        return result.getOrThrow()
    }
}

/** 控制数据库返回调用方之前的模式初始化。 Controls schema initialization before the database is returned to the caller. */
public enum class SchemaManagement {
    /** 在驱动的迁移事务中创建或迁移模式。 Create or migrate the schema in the driver's migration transaction. */
    MANAGED,

    /**
     * 模式管理交给调用方，但仍会运行其 [ReadWriteDatabaseBuilder.onCreate] 回调。
     *
     * Leave schema management to the caller but still run their [ReadWriteDatabaseBuilder.onCreate] callback.
     */
    EXTERNAL,

    /**
     * 读取已持久化的版本并校验声明的表，但不运行任何模式回调。
     *
     * Read the persisted version and validate the declared tables without running schema callbacks.
     */
    VERIFY_ONLY,

    /** 不检查模式、不开启事务，也不运行模式回调。 Do not inspect the schema, start a transaction or run schema callbacks. */
    OFF,
}

/**
 * 驱动 [ReadWriteDatabase] 的模式版本、迁移计划与生命周期回调的配置。
 *
 * 通常由工厂函数隐式创建；只有需要在两个数据库之间共享同一份配置时才手动构建。
 *
 * Configuration that drives a [ReadWriteDatabase]'s schema version, migration
 * plan and lifecycle callbacks.
 *
 * Typically created implicitly by the factory functions; construct one manually
 * only when you need to share a configuration between two databases.
 */
public class ReadWriteDatabaseConfig internal constructor() {

    /**
     * 启动时如何创建与校验模式；默认为 [SchemaManagement.MANAGED]。
     *
     * How the schema is created and checked at startup; defaults to [SchemaManagement.MANAGED].
     */
    public var schemaManagement: SchemaManagement = SchemaManagement.MANAGED

    /**
     * 在 MANAGED 与 VERIFY_ONLY 模式下对照实际模式校验的表。
     *
     * Tables checked against the live schema in MANAGED and VERIFY_ONLY modes.
     */
    public var validationTables: List<Table> = emptyList()

    /** 数据库将被创建或迁移到的模式版本。 Schema version the database will be created/migrated to. */
    public var version: Int = 1

    /**
     * 磁盘上的版本低于 [version] 时应用的迁移计划。
     *
     * Migration plan applied when the on-disk version is below [version].
     */
    public var migrations: MigrationPlan = MigrationPlan()

    /** 数据库通信的后端。 Backend the database talks to. */
    public var driver: StormDriver? = null

    /** 接收每条已执行的语句；`null` 表示关闭日志。 Receives every executed statement; `null` disables logging. */
    public var logger: com.zxhhyj.storm.logging.SqlLogger? = null

    /**
     * 底层文件被创建时调用一次。用于声明表并写入初始数据。在事务中、
     * [ReadWriteDatabase.ioContext] 上运行；[ReadWriteDatabase.transaction] 与
     * [com.zxhhyj.storm.crud.insert] 等挂起写 API 均可使用。
     *
     * Invoked once when the underlying file is created. Use to declare tables
     * and seed initial data. Runs on [ReadWriteDatabase.ioContext] inside a
     * transaction; suspend write APIs such as [ReadWriteDatabase.transaction]
     * and [com.zxhhyj.storm.crud.insert] are supported.
     */
    public var onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit = {}

    /**
     * 每次以 MANAGED 或 EXTERNAL 方式打开后，在事务中运行；VERIFY_ONLY 与 OFF 会跳过该回调。
     *
     * Runs in a transaction after each MANAGED or EXTERNAL open; VERIFY_ONLY and OFF skip this callback.
     */
    public var onCreate: suspend ReadWriteDatabase.() -> Unit = {}

    /** 数据库关闭时调用，用于释放资源。 Invoked when the database is closed. Use to release resources. */
    public var onClose: ReadWriteDatabase.() -> Unit = {}

    internal fun resolveDriver(): StormDriver {
        val base = driver
            ?: error(
                "ReadWriteDatabase requires a driver. Set `driver = ...` " +
                        "(or `connection = ...` from the SQLite driver module)."
            )
        val logger = logger ?: return base
        return com.zxhhyj.storm.driver.LoggingDriver(base, logger)
    }
}

/**
 * 用显式参数构建 [ReadWriteDatabase]。
 *
 * Builds a [ReadWriteDatabase] from explicit parameters.
 *
 * @param driver 数据库通信的后端。 / backend the database talks to.
 * @param version 数据库将被创建或迁移到的 schema 版本。 / schema version the database will be created/migrated to.
 * @param migrations 用于构建迁移计划的 lambda，默认为空。 / lambda used to build the migration plan. Defaults to no-op.
 * @param onDatabaseCreate 文件首次创建时调用；用于声明表与写入初始数据，支持挂起写 API。 / invoked when the file is first created. Use to declare tables and seed data; suspend write APIs are supported.
 * @param onCreate 每次打开数据库时在迁移之后调用。 / invoked every time the database opens, after migrations.
 * @param onClose 调用 [ReadWriteDatabase.close] 时触发。 / invoked when [ReadWriteDatabase.close] is called.
 */
public fun ReadWriteDatabase(
    driver: StormDriver,
    version: Int,
    migrations: MigrationPlan.() -> Unit = {},
    onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit,
    onCreate: suspend ReadWriteDatabase.() -> Unit,
    onClose: ReadWriteDatabase.() -> Unit,
): ReadWriteDatabase = runBlockingOpen {
    openReadWriteDatabase(driver, version, migrations, onDatabaseCreate, onCreate, onClose)
}

/**
 * 在不阻塞调用方线程的情况下打开并初始化数据库。
 *
 * Opens and initializes a database without blocking the caller's thread.
 */
public suspend fun openReadWriteDatabase(
    driver: StormDriver,
    version: Int,
    migrations: MigrationPlan.() -> Unit = {},
    onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit,
    onCreate: suspend ReadWriteDatabase.() -> Unit,
    onClose: ReadWriteDatabase.() -> Unit,
): ReadWriteDatabase {
    try {
        val config = ReadWriteDatabaseConfig().also { config ->
            config.version = version
            config.migrations = MigrationPlan().apply(migrations)
            config.driver = driver
            config.onDatabaseCreate = onDatabaseCreate
            config.onCreate = onCreate
            config.onClose = onClose
        }
        return ReadWriteDatabase(config.resolveDriver(), config).initialize()
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) { driver.closeAsync() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (closeError: Exception) {
            failure.addSuppressed(closeError)
        }
        throw failure
    }
}

/**
 * DSL 形式的 [ReadWriteDatabase] 工厂用它在 lambda 中收集配置。标注了 [StormDsl]，
 * 使嵌套的构建器调用（例如 [migrations]）被限定在该接收器内。
 *
 * Builder used by the DSL-form [ReadWriteDatabase] factory to collect
 * configuration from a lambda. Annotated with [StormDsl] so nested builder
 * calls (e.g. [migrations]) are scoped to this receiver.
 */
@StormDsl
public class ReadWriteDatabaseBuilder internal constructor() {

    /**
     * 数据库通信的后端。必须在调用 [build] 之前设置。
     *
     * Backend the database talks to. Must be set before [build] is called.
     */
    public var driver: StormDriver? = null

    /** 数据库将被创建或迁移到的模式版本。 Schema version the database will be created/migrated to. */
    public var version: Int = 1

    /**
     * 外部模式会跳过 Storm 的元数据表、创建回调与迁移。
     *
     * External schema mode skips Storm's metadata table, creation callback and migrations.
     */
    public var schemaManagement: SchemaManagement = SchemaManagement.MANAGED

    /**
     * 在 MANAGED 与 VERIFY_ONLY 模式下对照实际模式校验的表。
     *
     * Tables checked against the live schema in MANAGED and VERIFY_ONLY modes.
     */
    public var validationTables: List<Table> = emptyList()

    private var logger: com.zxhhyj.storm.logging.SqlLogger? = null

    private var migrationsBuilder: MigrationPlan.() -> Unit = {}
    private var onDatabaseCreate: (suspend ReadWriteDatabase.() -> Unit)? = null
    private var onCreate: suspend ReadWriteDatabase.() -> Unit = {}
    private var onClose: ReadWriteDatabase.() -> Unit = {}

    /**
     * 构建迁移计划。block 在空的 [MigrationPlan] 上运行；用 [MigrationPlan.migrate] 注册步骤。
     *
     * Builds the migration plan. The block runs against an empty
     * [MigrationPlan]; use [MigrationPlan.migrate] to register steps.
     */
    public fun migrations(block: MigrationPlan.() -> Unit) {
        migrationsBuilder = block
    }

    /** 注册 [onDatabaseCreate] 回调。 Registers the [onDatabaseCreate] callback. */
    public fun onDatabaseCreate(block: suspend ReadWriteDatabase.() -> Unit) {
        onDatabaseCreate = block
    }

    /** 注册 [onCreate] 回调。 Registers the [onCreate] callback. */
    public fun onCreate(block: suspend ReadWriteDatabase.() -> Unit) {
        onCreate = block
    }

    /** 注册接收每条已执行语句的日志器。 Registers a logger that receives every executed statement. */
    public fun logger(logger: com.zxhhyj.storm.logging.SqlLogger) {
        this.logger = logger
    }

    /** 注册 [onClose] 回调。 Registers the [onClose] callback. */
    public fun onClose(block: ReadWriteDatabase.() -> Unit) {
        onClose = block
    }

    internal suspend fun build(): ReadWriteDatabase {
        val migrations = MigrationPlan()
        if (schemaManagement == SchemaManagement.MANAGED || schemaManagement == SchemaManagement.EXTERNAL) {
            migrations.apply(migrationsBuilder)
        }
        require(schemaManagement != SchemaManagement.EXTERNAL || (migrations.steps.isEmpty() && onDatabaseCreate == null)) {
            "External schema management cannot be combined with Storm migrations or onDatabaseCreate."
        }
        val config = ReadWriteDatabaseConfig().also { config ->
            config.version = version
            config.schemaManagement = schemaManagement
            config.validationTables = validationTables.toList()
            config.migrations = migrations
            config.driver = driver
            config.logger = this@ReadWriteDatabaseBuilder.logger
            config.onDatabaseCreate = this@ReadWriteDatabaseBuilder.onDatabaseCreate ?: {}
            config.onCreate = this@ReadWriteDatabaseBuilder.onCreate
            config.onClose = this@ReadWriteDatabaseBuilder.onClose
        }
        return ReadWriteDatabase(config.resolveDriver(), config).initialize()
    }
}

/**
 * 用 DSL 形式构建 [ReadWriteDatabase]。驱动、版本、迁移与生命周期回调等全部配置都经
 * [ReadWriteDatabaseBuilder] 接收器收集。
 *
 * Builds a [ReadWriteDatabase] using the DSL form. All configuration
 * (driver, version, migrations, lifecycle hooks) is collected through the
 * [ReadWriteDatabaseBuilder] receiver.
 */
public fun ReadWriteDatabase(block: ReadWriteDatabaseBuilder.() -> Unit): ReadWriteDatabase =
    runBlockingOpen { openReadWriteDatabase(block) }

/** 用挂起式 DSL 工厂打开并初始化数据库。 Opens and initializes a database using a suspending DSL factory. */
public suspend fun openReadWriteDatabase(block: ReadWriteDatabaseBuilder.() -> Unit): ReadWriteDatabase {
    val builder = ReadWriteDatabaseBuilder()
    try {
        return builder.apply(block).build()
    } catch (failure: Throwable) {
        builder.driver?.let { driver ->
            try {
                withContext(NonCancellable) { driver.closeAsync() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (closeError: Exception) {
                failure.addSuppressed(closeError)
            }
        }
        throw failure
    }
}
