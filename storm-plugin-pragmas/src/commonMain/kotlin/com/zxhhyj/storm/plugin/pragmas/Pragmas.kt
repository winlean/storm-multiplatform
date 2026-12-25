package com.zxhhyj.storm.plugin.pragmas

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.sql.SqlFeature

/**
 * `PRAGMA journal_mode` 取值。
 *
 * Allowed values of `PRAGMA journal_mode`.
 */
public enum class JournalMode(public val sql: String) {
    Delete("DELETE"),
    Truncate("TRUNCATE"),
    Persist("PERSIST"),
    Memory("MEMORY"),
    Wal("WAL"),
    Off("OFF"),
}

/**
 * `PRAGMA synchronous` 等级。
 *
 * Levels of `PRAGMA synchronous`.
 */
public enum class Synchronous(public val level: Int) {
    Off(0),
    Normal(1),
    Full(2),
    Extra(3),
}

/**
 * `PRAGMA temp_store` 模式。
 *
 * Modes of `PRAGMA temp_store`.
 */
public enum class TempStore(public val mode: Int) {
    Default(0),
    File(1),
    Memory(2),
}

/**
 * 配置：每一项留空都表示不动后端的默认值。
 *
 * Configuration: every item left empty keeps the backend default.
 */
public class PragmasConfig {

    /**
     * 设置 `PRAGMA journal_mode`；`null` 保持后端默认值。
     *
     * Sets `PRAGMA journal_mode`; `null` keeps the backend default.
     */
    public var journalMode: JournalMode? = null

    /**
     * 设置 `PRAGMA synchronous`；`null` 保持后端默认值。
     *
     * Sets `PRAGMA synchronous`; `null` keeps the backend default.
     */
    public var synchronous: Synchronous? = null

    /**
     * 通过 `PRAGMA busy_timeout` 设置等待锁的毫秒数；`null` 保持后端默认值。
     *
     * Sets how long SQLite waits for a lock via `PRAGMA busy_timeout`, in milliseconds;
     * `null` keeps the backend default.
     */
    public var busyTimeoutMillis: Int? = null

    /**
     * 通过 `PRAGMA temp_store` 设置临时表的位置；`null` 保持后端默认值。
     *
     * Sets where temporary tables live via `PRAGMA temp_store`; `null` keeps the backend default.
     */
    public var tempStore: TempStore? = null

    /**
     * 通过 `PRAGMA cache_size` 设置页缓存大小（KiB，按 SQLite 的负数形式下发）；
     * `null` 保持后端默认值。
     *
     * Sets the page cache size via `PRAGMA cache_size`, in KiB and issued in SQLite's negative
     * form; `null` keeps the backend default.
     */
    public var cacheSizeKb: Int? = null

    /**
     * 通过 `PRAGMA foreign_keys` 开关外键约束；`null` 保持后端默认值。
     *
     * Turns foreign-key enforcement on or off via `PRAGMA foreign_keys`; `null` keeps the backend
     * default.
     */
    public var foreignKeys: Boolean? = null
}

/**
 * SQLite 连接调优插件。
 *
 * PRAGMA 是 SQLite 方言专属能力：装在非 SQLite 后端上会在 `onOpen` 阶段直接报错，
 * 而不是静默失败。所有设置都在连接就绪、事务之外执行。
 *
 * SQLite connection-tuning plugin.
 *
 * PRAGMA is a SQLite-only capability: installing this plugin on another backend fails during
 * `onOpen` instead of silently doing nothing. Every setting runs once the connection is ready and
 * outside any transaction.
 */
public object Pragmas : StormPlugin<PragmasConfig> {

    override val key: AttributeKey<PragmasConfig> = AttributeKey("pragmas")

    override fun createConfig(): PragmasConfig = PragmasConfig()

    override suspend fun onOpen(database: ReadWriteDatabase, config: PragmasConfig) {
        val dialect = database.dialect
        require(dialect.supports(SqlFeature.SessionPragma)) {
            "Pragmas only applies to SQLite backends; this database speaks '${dialect.name}'. " +
                    "Tune the server with its own configuration instead."
        }
        config.journalMode?.let { database.execSQL("PRAGMA journal_mode = ${it.sql};") }
        config.synchronous?.let { database.execSQL("PRAGMA synchronous = ${it.level};") }
        config.tempStore?.let { database.execSQL("PRAGMA temp_store = ${it.mode};") }
        config.cacheSizeKb?.let { database.execSQL("PRAGMA cache_size = -$it;") }
        config.busyTimeoutMillis?.let { database.execSQL("PRAGMA busy_timeout = $it;") }
        config.foreignKeys?.let { database.execSQL("PRAGMA foreign_keys = ${if (it) 1 else 0};") }
    }
}
