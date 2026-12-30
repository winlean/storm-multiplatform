package com.zxhhyj.storm.client

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.MigrationPlan
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.Attributes
import com.zxhhyj.storm.driver.InterceptingDriver
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.logging.SqlLogger
import com.zxhhyj.storm.schema.Table

/**
 * Storm 的插件（对标 Ktor Client）。
 *
 * - **install**：装配阶段，同步、不做 I/O；校验配置、必要时向 [StormClientScope] 写状态；
 * - **interceptor**：参与 SQL 管线，观察/改写语句（见 [SqlInterceptor]）；
 * - **onOpen / onClose**：数据库就绪后的回调（例如发 PRAGMA），以及关闭前收尾。
 */
public interface StormPlugin<C : Any> {

    /** 插件身份，也是它在 [Attributes] 里的槽位。 */
    public val key: AttributeKey<C>

    /**
     * 产出默认配置；`install(P) { … }` 的 lambda 跑在这个实例上。
     *
     * Produces the default config; the `install(P) { … }` lambda runs against this instance.
     */
    public fun createConfig(): C

    /** 依赖的插件必须在此插件之前声明安装；使用提供者的 `key` 对象，而非同名键。 */
    public val requires: List<AttributeKey<*>> get() = emptyList()

    /**
     * 装配阶段的机会：把配置写进 client（例如 `Migrations` 设置版本与迁移计划）。
     *
     * Assembly-stage hook for writing config into the client, e.g. `Migrations` setting the
     * version and migration plan.
     */
    public fun configure(client: StormClientConfig, config: C) {}

    /**
     * 参与 SQL 管线时返回一个拦截器；返回 `null` 表示这个插件不碰执行路径。
     *
     * Returns an interceptor when the plugin joins the SQL pipeline; `null` means it leaves
     * the execution path untouched.
     */
    public suspend fun interceptor(config: C): SqlInterceptor? = null

    /**
     * 数据库就绪后调用（装在后面的插件后执行）。
     *
     * Called once the database is ready; plugins installed later run after this one.
     */
    public suspend fun onOpen(database: ReadWriteDatabase, config: C) {}

    /** 关闭前调用（逆序）。 Called before the database closes, in reverse install order. */
    public fun onClose(database: ReadWriteDatabase, config: C) {}
}

/** 一次安装：插件 + 它的配置。 One installation: a plugin together with its configuration. */
internal class Install<C : Any>(val plugin: StormPlugin<C>, val config: C) {
    suspend fun open(database: ReadWriteDatabase, installed: Attributes) {
        database.attributes.put(OpeningPlugin, this)
        try {
            plugin.onOpen(database, config)
            installed.put(plugin.key, config)
        } finally {
            database.attributes.remove(OpeningPlugin)
        }
    }
}

private val OpeningPlugin = AttributeKey<Install<*>>("storm.client.openingPlugin")
private val InstalledPlugins = AttributeKey<Attributes>("storm.client.installedPlugins")

/**
 * 插件扩展在接收者上查找状态，而不是去读 client 的可变属性。
 *
 * Plugin extensions look up state on their receiver, not in the client's mutable attributes.
 */
public fun <C : Any> StormPlugin<C>.requireInstalled(database: Database): C =
    checkNotNull(database.attributes[InstalledPlugins]?.get(key)) {
        val name = this::class.simpleName ?: key.name
        "The $name plugin is not active on this database. Call install($name) on the client that opens it."
    }

/**
 * 防止直接调用生命周期方法把插件状态装到不相干的数据库上。
 *
 * Prevents direct lifecycle calls from installing plugin state on an unrelated database.
 */
public fun <C : Any> StormPlugin<C>.requireOpening(database: ReadWriteDatabase, config: C) {
    val install = database.attributes[OpeningPlugin]
    check(install != null && install.plugin === this && install.config === config) {
        "Install '${key.name}' on the StormClient that opens this database instead of calling onOpen directly."
    }
}

/**
 * 插件配置收集器，对标 Ktor 的 `HttpClientConfig`。
 *
 * 构造期只收集，不做任何 I/O；`open()` 才装配驱动、建库、跑迁移。
 */
public class StormClientConfig internal constructor() {

    private val installs: MutableList<Install<*>> = mutableListOf()

    internal var schemaManagement: SchemaManagement = SchemaManagement.MANAGED
    internal var validationTables: List<Table> = emptyList()
    internal var version: Int = 1
    internal var migrations: MigrationPlan.() -> Unit = {}
    internal var onDatabaseCreate: (suspend ReadWriteDatabase.() -> Unit)? = null
    internal var logger: SqlLogger? = null

    /**
     * 安装 [plugin]，并用 [configure] 配置它；重复安装同一个插件会抛错。
     *
     * Installs [plugin] and configures it with [configure]; installing the same plugin twice throws.
     */
    public fun <C : Any> install(plugin: StormPlugin<C>, configure: C.() -> Unit = {}) {
        require(installs.none { it.plugin === plugin }) {
            "Plugin '${plugin.key.name}' is already installed. " +
                    "Use installOrReplace(...) to replace its configuration."
        }
        installs += Install(plugin, plugin.createConfig().apply(configure))
    }

    /** 安装或替换 [plugin] 的配置（保持原有顺序）。 Installs [plugin] or replaces its config, keeping the existing order. */
    public fun <C : Any> installOrReplace(plugin: StormPlugin<C>, configure: C.() -> Unit = {}) {
        val install = Install(plugin, plugin.createConfig().apply(configure))
        val index = installs.indexOfFirst { it.plugin === plugin }
        if (index >= 0) installs[index] = install else installs += install
    }

    /** 是否已安装 [plugin]。 Whether [plugin] is already installed. */
    public fun contains(plugin: StormPlugin<*>): Boolean = installs.any { it.plugin === plugin }

    /**
     * 设置 core 的开库策略，以及 Apply / VerifyOnly 模式要校验的表。
     *
     * Sets the core schema policy and the tables validated in Apply / VerifyOnly mode.
     */
    public fun schemaManagement(mode: SchemaManagement, validationTables: List<Table> = emptyList()) {
        schemaManagement = mode
        this.validationTables = validationTables
    }

    /**
     * 期望的 schema 版本（由 `Migrations` 插件设置；直接设置仅用于无插件场景）。
     *
     * Expected schema version, set by the `Migrations` plugin; set it directly only without that plugin.
     */
    public fun version(version: Int) {
        this.version = version
    }

    /** 旧式迁移计划（由 `Migrations` 插件设置）。 Legacy migration plan, set by the `Migrations` plugin. */
    public fun migrations(block: MigrationPlan.() -> Unit) {
        migrations = block
    }

    /** 首次建库时执行（由 `Migrations` 插件设置）。 Runs on first database creation, set by the `Migrations` plugin. */
    public fun onDatabaseCreate(block: suspend ReadWriteDatabase.() -> Unit) {
        onDatabaseCreate = block
    }

    /** 语句日志（由 `Logging` 插件或调用方设置）。 Statement logger, set by the `Logging` plugin or by the caller. */
    public fun logger(logger: SqlLogger?) {
        this.logger = logger
    }

    internal fun validateDependencies() {
        val provided = mutableSetOf<AttributeKey<*>>()
        for (install in installs) {
            val plugin = install.plugin
            for (required in plugin.requires) {
                check(required in provided) {
                    "Plugin '${plugin.key.name}' requires '${required.name}', which is not " +
                            "installed. Install the providing plugin before it."
                }
            }
            provided += plugin.key
        }
    }

    internal fun installAll(attributes: Attributes): List<Install<*>> =
        installs.onEach {
            it.plugin.configure(this, it.config)
            it.plugin.installInto(attributes, it.config)
        }

    internal val installedCount: Int get() = installs.size
}

private fun <C : Any> StormPlugin<C>.installInto(attributes: Attributes, config: C) {
    attributes.put(key, config)
}

/**
 * 数据库装配容器：持有驱动、插件列表与共享属性，`open()` 是唯一的就绪点。
 *
 * ```kotlin
 * val client = StormClient(driver) {
 *     install(Migrations) { version = 2; onFirstCreate { createTable(NoteTable) } }
 *     install(Metrics)
 * }
 * val db = client.open()
 * client.close()
 * ```
 */
public class StormClient(
    private val driver: StormDriver,
    configure: StormClientConfig.() -> Unit = {},
) : AutoCloseable {

    private val config: StormClientConfig = StormClientConfig().apply(configure)

    /**
     * 本 client 的共享属性表：[open] 把各已安装插件的配置按插件的 `key` 写入这里，
     * [plugin] / [pluginOrNull] 从中读回。
     *
     * Shared attribute store of this client: [open] writes each installed plugin's config here,
     * keyed by the plugin's `key`, and [plugin] / [pluginOrNull] read it back.
     */
    public val attributes: Attributes = Attributes()

    private var database: ReadWriteDatabase? = null

    private val activeInstalls = mutableListOf<Install<*>>()

    private var closed: Boolean = false

    /** `open()` 是否已调用过。 */
    public val isOpen: Boolean get() = database != null

    /**
     * 取已安装插件的配置；插件未安装时抛错。
     *
     * Returns the installed config of [plugin]; throws when the plugin is not installed.
     */
    public fun <C : Any> plugin(plugin: StormPlugin<C>): C = attributes.require(plugin.key)

    /**
     * 取已安装插件的配置，未安装时返回 `null`。
     *
     * Returns the installed config of [plugin], or `null` when it is not installed.
     */
    public fun <C : Any> pluginOrNull(plugin: StormPlugin<C>): C? = attributes[plugin.key]

    /** 是否安装了 [plugin]。 Whether [plugin] is installed on the database opened by this client. */
    public fun isInstalled(plugin: StormPlugin<*>): Boolean = attributes.contains(plugin.key)

    /**
     * 装配并打开数据库：按安装顺序收集拦截器 → 用它们包住驱动 → 建库（迁移、首次建库）→
     * 依次调用插件 `onOpen`。重复调用抛错。
     *
     * 某个插件的 `onOpen` 失败时，先关闭已打开的插件并关库，再把异常抛出。
     *
     * Assembles the client and opens the database: collects interceptors in install order, wraps
     * the driver with them, builds the database (migrations, first creation), then calls each
     * plugin's `onOpen` in install order. Calling it twice throws.
     *
     * When a plugin's `onOpen` fails, the plugins opened so far are closed and the database is
     * closed before the failure propagates.
     */
    // 插件装配失败时清理已打开插件与数据库，清理失败只能附加为 suppressed，不能盖掉根因异常，因此需捕获所有 Throwable。
    // When plugin assembly fails, close cleanup failures must be attached as suppressed so the root failure is preserved; every Throwable is caught on purpose.
    @Suppress("level:noCatchThrowable")
    public suspend fun open(): ReadWriteDatabase {
        check(!closed) { "StormClient is closed; create a new StormClient to open a database." }
        check(database == null) {
            "StormClient is already open. One StormClient opens exactly one database; " +
                    "create a new client for another database."
        }
        config.validateDependencies()
        val installs = config.installAll(attributes)

        val interceptors = installs.mapNotNull { install ->
            install.plugin.interceptor(install.config)
        }
        val effectiveDriver: StormDriver =
            if (interceptors.isEmpty()) driver else InterceptingDriver(driver, interceptors, attributes)

        val db = openReadWriteDatabase {
            this.driver = effectiveDriver
            version = config.version
            schemaManagement = config.schemaManagement
            validationTables = config.validationTables
            migrations(config.migrations)
            config.onDatabaseCreate?.let { onDatabaseCreate(it) }
            config.logger?.let { logger(it) }
            onClose {
                closed = true
                database = null
                closePlugins(this)
            }
        }

        try {
            if (installs.isNotEmpty()) {
                val installed = Attributes()
                db.attributes.put(InstalledPlugins, installed)
                for (install in installs) {
                    install.open(db, installed)
                    activeInstalls += install
                }
            }
        } catch (t: Throwable) {
            // 清理本身失败时不能盖掉原始异常：插件装配失败的根因才是要看到的。
            try {
                closePlugins(db)
            } catch (cleanupError: Throwable) {
                t.addSuppressed(cleanupError)
            }
            try {
                db.close()
            } catch (closeError: Throwable) {
                t.addSuppressed(closeError)
            }
            throw t
        }
        database = db
        return db
    }

    /** 逆序调用插件 `onClose`，然后关库（连接）。幂等。 */
    override fun close() {
        if (closed) return
        closed = true
        val db = database
        database = null
        if (db == null) {
            runCatching { driver.close() }
            return
        }
        closePlugins(db)
        db.close()
    }

    private fun closePlugins(db: ReadWriteDatabase) {
        val installed = db.attributes[InstalledPlugins]
        while (activeInstalls.isNotEmpty()) {
            // 不用 removeLast()：那是 API 35 / JDK 21 的 SequencedCollection 成员，
            // 库的 minSdk 低于 35，编译期可见、运行期 NoSuchMethodError。
            val install = activeInstalls.removeAt(activeInstalls.lastIndex)
            runCatching { install.plugin.onClose(db, install.config) }
            installed?.remove(install.plugin.key)
        }
        db.attributes.remove(InstalledPlugins)
    }
}
