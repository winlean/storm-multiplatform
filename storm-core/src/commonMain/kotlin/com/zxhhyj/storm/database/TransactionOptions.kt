package com.zxhhyj.storm.database

/**
 * 服务器数据库驱动支持的 SQL 事务隔离级别。
 *
 * SQL transaction isolation levels supported by server database drivers.
 */
public enum class TransactionIsolation {
    READ_UNCOMMITTED,
    READ_COMMITTED,
    REPEATABLE_READ,
    SERIALIZABLE,
}

/** 外层事务的选项；嵌套保存点继承其设置。 Options for an outer transaction; nested savepoints inherit its settings. */
public data class TransactionOptions(
    /** 为 null 时沿用连接已配置的隔离级别。 Null preserves the connection's configured isolation level. */
    public val isolation: TransactionIsolation? = null,
    /**
     * 请求强制只读；为 false 时不改变后端的访问模式。
     *
     * Requests read-only enforcement; false leaves the backend's access mode unchanged.
     */
    public val readOnly: Boolean = false,
    /**
     * 在 SQLite 上请求立即写事务；服务器后端会忽略该标志。
     *
     * Requests an immediate write transaction on SQLite; server backends ignore this flag.
     */
    public val immediate: Boolean = true,
)
