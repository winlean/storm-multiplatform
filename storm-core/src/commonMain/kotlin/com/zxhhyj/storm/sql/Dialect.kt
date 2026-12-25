package com.zxhhyj.storm.sql

/**
 * 描述 Storm 如何为特定后端渲染 SQL 与声明 schema。
 *
 * 该接口上的默认值描述的是 **SQLite**，因为它是 Storm 最初且约束最多的目标：
 * 双引号标识符、`INTEGER` / `REAL` / `TEXT` / `BLOB` 存储类、`AUTOINCREMENT`
 * 以及 SQLite 风格的能力集。不同的后端只覆盖有差异的部分，
 * 调用方随后可以询问 [supports]，而不必从驱动层的语法错误中发现差异。
 *
 * 方言以独立构件（`storm-dialect-postgresql` 等）发布，因此客户端构建不会引入
 * 仅服务端使用的代码，而传输模块（SQLite、sqlx4k、JDBC）只需接受一个方言，
 * 而无需依赖某个方言。
 *
 * Describes how Storm renders SQL and declares schema for a specific backend.
 *
 * The defaults on this interface describe **SQLite**, because that is Storm's
 * original and most constrained target: double-quoted identifiers, the
 * `INTEGER` / `REAL` / `TEXT` / `BLOB` storage classes, `AUTOINCREMENT`, and
 * SQLite-style capabilities. A backend that differs overrides only what
 * differs, and callers can then ask [supports] instead of discovering the gap
 * from a driver-level syntax error.
 *
 * Dialects are published as their own artifacts (`storm-dialect-postgresql`,
 * …) so a client build never pulls server-only code, and a transport module
 * (SQLite, sqlx4k, JDBC) only has to accept a dialect, not depend on one.
 */
public interface Dialect {

    /** 方言标识（例如 `"sqlite"`、`"postgresql"`）。 Identifier for the dialect (e.g. `"sqlite"`, `"postgresql"`). */
    public val name: String

    /** 该方言渲染表达式时使用的默认运算符优先级。 Default operator precedence used by this dialect when rendering expressions. */
    public val defaultPrecedence: Renderer.Precedence
        get() = Renderer.Precedence.OR

    /** 给 [name] 加引号，即使它是保留字也能正常使用。 Quotes [name] so it survives being a reserved word. */
    public fun quoteIdentifier(name: String): String =
        "\"" + name.replace("\"", "\"\"") + "\""

    /**
     * 在没有显式 LIMIT 的 OFFSET 之前所需的无界 LIMIT 字面量；返回 null 表示省略 LIMIT。
     *
     * Unbounded LIMIT literal required before an OFFSET without an explicit LIMIT, or null to omit LIMIT.
     */
    public val offsetOnlyLimitLiteral: String? get() = "-1"

    /** 仅大小写不同的带引号投影标签是否视为不同。 Whether quoted projection labels differing only in case are distinct. */
    public val quotedLabelsAreCaseSensitive: Boolean get() = false

    /**
     * WITH 子句（[recursive] 为 true 时是 `WITH RECURSIVE`）是否让后面的 CTE 对更早的定义可见。
     *
     * Whether a WITH clause (WITH RECURSIVE if [recursive]) makes later CTEs visible to earlier definitions.
     */
    public fun allowsForwardCteReferences(recursive: Boolean): Boolean = false

    /**
     * 表依赖追踪是否要求带引号的 CTE 名称大小写完全匹配。
     *
     * Whether table dependency tracking requires an exact case match for quoted CTE names.
     */
    public val cteNamesAreCaseSensitive: Boolean get() = true

    /** Storm 的 [type] 存储类在 DDL 中使用的列类型。 Column type used in DDL for Storm's [type] storage class. */
    public fun columnType(type: DataType): String = when (type) {
        DataType.NULL -> "NULL"
        DataType.INTEGER -> "INTEGER"
        DataType.REAL -> "REAL"
        DataType.TEXT -> "TEXT"
        DataType.BLOB -> "BLOB"
        DataType.BOOLEAN -> "INTEGER"
        DataType.JSON -> "TEXT"
        DataType.UUID -> "TEXT"
        DataType.DECIMAL -> "TEXT"
        DataType.TIMESTAMP -> "TEXT"
    }

    /**
     * 元数据查询以不带限定的表名作为唯一的绑定参数。
     *
     * Metadata queries resolve the unqualified table name (the sole bound parameter).
     */
    public fun tableMetadataQuery(): String =
        "SELECT CASE WHEN table_type = 'BASE TABLE' THEN 'TABLE' ELSE table_type END " +
                "FROM information_schema.tables WHERE table_schema = CURRENT_SCHEMA AND table_name = ?"

    /**
     * 返回行：名称、含参数的存储类型、可空（0/1）、生成方式、自增（0/1）。
     *
     * Rows: name, storage type including parameters, nullable (0/1), generation kind, auto-increment (0/1).
     */
    public fun columnMetadataQuery(): String =
        "SELECT column_name, data_type, CASE WHEN is_nullable = 'YES' THEN 1 ELSE 0 END, NULL, NULL " +
                "FROM information_schema.columns WHERE table_schema = CURRENT_SCHEMA AND table_name = ? " +
                "ORDER BY ordinal_position"

    /** 返回行：按主键顺序排列的主键列名。 Rows: primary-key column names in key order. */
    public fun primaryKeyMetadataQuery(): String? =
        "SELECT k.column_name FROM information_schema.table_constraints c " +
                "JOIN information_schema.key_column_usage k ON c.constraint_catalog = k.constraint_catalog " +
                "AND c.constraint_schema = k.constraint_schema AND c.constraint_name = k.constraint_name " +
                "AND c.table_schema = k.table_schema AND c.table_name = k.table_name " +
                "WHERE c.constraint_type = 'PRIMARY KEY' AND c.table_schema = CURRENT_SCHEMA " +
                "AND c.table_name = ? ORDER BY k.ordinal_position"

    /**
     * 按索引键顺序返回行：索引名、是否唯一（0/1）、列名或 null、是否降序（0/1 或 null）、
     * 是否简单（0/1）。不含主键索引。
     *
     * Rows in key order: index name, unique (0/1), column name or null, descending (0/1 or null),
     * simple (0/1). Excludes primary indexes.
     */
    public fun indexMetadataQuery(): String? = null

    /**
     * 按约束键顺序返回行：约束 ID、本表列、目标表、目标列、更新/删除动作、
     * 目标是否可见（0/1）、是否简单（0/1）。
     *
     * Rows in key order: constraint ID, local column, target table, target column, update/delete
     * actions, target visible (0/1), simple (0/1).
     */
    public fun foreignKeyMetadataQuery(): String? = null

    /** 归一化后端特有的等价引用动作。 Normalizes backend-specific equivalent referential actions. */
    public fun normalizeForeignKeyAction(action: String): String = action.uppercase()

    /**
     * 后端报告的存储类型及其参数是否与声明的 Storm 类型匹配。
     *
     * Whether the reported backend storage type and its parameters match the declared Storm type.
     */
    public fun matchesColumnType(type: DataType, actualType: String): Boolean =
        columnType(type).substringBefore('(').trim().equals(actualType.substringBefore('(').trim(), ignoreCase = true)

    /**
     * 渲染 `DROP INDEX` 语句，不带结尾分号。
     *
     * Renders a DROP INDEX statement, without a trailing semicolon.
     */
    public fun dropIndexSql(indexName: String, ifExists: Boolean = false, tableName: String? = null): String {
        require(!ifExists || supports(SqlFeature.DropIndexIfExists)) {
            "Dialect '$name' does not support DROP INDEX IF EXISTS."
        }
        require(!supports(SqlFeature.DropIndexRequiresTable) || tableName != null) {
            "Dialect '$name' requires the table name for DROP INDEX."
        }
        return "DROP INDEX " + (if (ifExists) "IF EXISTS " else "") + quoteIdentifier(indexName) +
                (if (supports(SqlFeature.DropIndexRequiresTable)) " ON ${quoteIdentifier(requireNotNull(tableName))}" else "")
    }

    /**
     * 单条语句可携带的绑定参数数量。
     *
     * SQLite 在旧版本中默认为 999，从 3.32 起为 32766；PostgreSQL 允许 65535。
     * 当一批数据会超出此限制时，Storm 会把批量插入拆成多条语句，
     * 从而让大批量导入不会因驱动限制而失败。
     *
     * How many bound parameters one statement may carry.
     *
     * SQLite's default is 999 on older builds and 32766 from 3.32 on; PostgreSQL
     * allows 65535. Storm splits a batch insert into several statements when a batch
     * would exceed this, so a large import does not fail on a driver limit.
     */
    public val maxBoundParameters: Int get() = 999

    /**
     * 写入时用于转换 JSON 参数的类型；后端完全不应看到转换时返回 `null`
     * （MySQL 的 `JSON` 不是合法的 `CAST` 目标）。
     *
     * Type used to cast a JSON parameter on write; `null` when the backend must not
     * see a cast at all (MySQL's `JSON` is not a valid `CAST` target).
     */
    public fun jsonParameterCastType(): String? = columnType(DataType.JSON)

    /**
     * 十进制参数的精确数值转换类型；Decimal 只有文本存储时返回 null。
     *
     * Exact numeric cast for Decimal parameters, or null when Decimal has text-only storage.
     */
    public fun decimalParameterCastType(): String? = null

    /**
     * 用给定的值 SQL 渲染聚合函数；片段的参数属于分隔符。
     *
     * Renders an aggregate using the supplied value SQL; the fragment arguments belong to the separator.
     */
    public fun groupConcatSql(valueSql: String, separator: String): SqlFragment =
        SqlFragment("GROUP_CONCAT($valueSql, ?)", listOf(separator))

    /**
     * 重写空值安全的比较；返回 null 时沿用 SQLite 的 IS/IS NOT 语法。
     *
     * Rewrites a null-safe comparison; null retains SQLite's IS/IS NOT syntax.
     */
    public fun nullSafeComparison(left: SqlNode, right: SqlNode, negated: Boolean): SqlNode? = null

    /**
     * 后端的 timestamp 列是否带时区。
     *
     * 对于 `TIMESTAMPTZ` 为 `true`。不带时区的列（MySQL `DATETIME`）改为写入其
     * UTC 挂钟时间，因此读回的值仍是同一瞬时。
     *
     * Whether the backend's timestamp column carries a zone.
     *
     * `true` for `TIMESTAMPTZ`. A zone-less column (MySQL `DATETIME`) is written as
     * its UTC wall clock instead, so a value read back is the same instant.
     */
    public val timestampIsZoneAware: Boolean get() = true

    /** 未指定任何列的单行 `INSERT` 数据源。 INSERT source for a single row with no assigned columns. */
    public val insertDefaultValuesClause: String get() = "DEFAULT VALUES"

    /**
     * 为支持 [SqlFeature.Returning] 的方言渲染主键投影。
     *
     * Renders the key projection for a dialect supporting [SqlFeature.Returning].
     */
    public fun insertReturningKeySql(sql: String, column: String): String =
        "${sql.trimEnd().removeSuffix(";")} RETURNING ${quoteIdentifier(column)};"

    /** 追加到自增列定义之后的后缀。 Suffix appended to an auto-increment column definition. */
    public fun autoincrementClause(): String = " AUTOINCREMENT"

    /** 该后端是否支持 [feature]。 Whether this backend supports [feature]. */
    public fun supports(feature: SqlFeature): Boolean =
        feature != SqlFeature.DropIndexRequiresTable && feature != SqlFeature.SessionPragma

    /**
     * 对无法按原样移植的函数调用进行转换。
     *
     * DSL 通过 Kotlin 辅助函数（`iif`、聚合函数等）构建 `SqlNode.Func` 节点。
     * 若某方言对函数的拼写不同或缺少该函数，可在此替换节点，
     * 这样任何调用点都不必知道自己面对的是哪个后端。
     *
     * Translation of function calls that are not portable as written.
     *
     * The DSL builds `SqlNode.Func` nodes from Kotlin helpers (`iif`, aggregates, …).
     * A dialect that spells a function differently — or lacks it — replaces the node
     * here, so no call site has to know which backend it is talking to.
     */
    public val functionProvider: FunctionProvider get() = StandardFunctionProvider

    /**
     * 在当前事务持续期间获取咨询锁的语句；后端不需要时返回 `null`。
     *
     * Storm 在一个事务内完成模式初始化与迁移，因此事务级的锁会串行化并发进程
     * （例如多个服务端副本同时启动），且锁不会比它保护的工作活得更久。
     *
     * Statement that takes an advisory lock for the duration of the current
     * transaction, or `null` when the backend needs none.
     *
     * Storm runs schema initialisation and migrations inside one transaction, so a
     * transaction-scoped lock serialises concurrent processes (e.g. several server
     * replicas starting at once) without the lock outliving the work it protects.
     */
    public fun migrationLockStatement(): String? = null

    /** 驱动在迁移提交/回滚期间必须持有的会话锁。 Session lock that a driver must hold across migration commit/rollback. */
    public fun migrationSessionLock(): MigrationSessionLock? = null
}

/**
 * 在提交或回滚期间持有迁移锁所需的获取与释放语句。
 *
 * The statements that acquire and release a migration lock held across commit or rollback.
 */
public data class MigrationSessionLock(public val acquireSql: String, public val releaseSql: String)

/**
 * 对 [SqlNode.Func] 节点进行方言特定的重写。
 *
 * 它以 [Dialect] 上的扩展点形式存在，而不是每种方言一个渲染器类，这样
 * `RenderEngine` 仍留在 core 内部：方言模块可以贡献行为，
 * 但无法访问 Storm 的渲染内部实现。
 *
 * Dialect-specific rewriting of [SqlNode.Func] nodes.
 *
 * Kept as an extension point on [Dialect] rather than a per-dialect renderer class so
 * that `RenderEngine` stays internal to core: a dialect module contributes behaviour
 * without gaining access to Storm's rendering internals.
 */
public interface FunctionProvider {

    /**
     * 返回代替 [fn] 渲染的节点；返回 `null` 时使用标准的 `NAME(args)` 形式。
     *
     * Returns a node to render instead of [fn], or `null` for the standard `NAME(args)` form.
     */
    public fun render(fn: SqlNode.Func): SqlNode?
}

/**
 * 空操作提供者：每个函数都按原样渲染（即 SQLite 的写法）。
 *
 * The no-op provider: every function renders exactly as written (SQLite's spelling).
 */
public object StandardFunctionProvider : FunctionProvider {
    override fun render(fn: SqlNode.Func): SqlNode? = null
}

/**
 * Storm 用来约束所生成 SQL 的后端能力。
 *
 * 它是接口而非枚举，这样方言模块可以引入自己的需求而无需改动 core：
 * `Dialect.supports` 接收该标记，只需对它所认识的能力给出答复。
 *
 * A backend capability Storm gates generated SQL on.
 *
 * An interface rather than an enum so a dialect module can introduce its own
 * requirements without touching core: `Dialect.supports` receives the marker and only
 * has to answer for the ones it knows.
 */
public interface SqlFeature {
    /**
     * 支持 `INSERT` / `UPDATE` / `DELETE … RETURNING`。
     *
     * `INSERT` / `UPDATE` / `DELETE … RETURNING` is supported.
     */
    public object Returning : SqlFeature

    /** 支持 `UPDATE … LIMIT` / `DELETE … LIMIT`。 `UPDATE … LIMIT` / `DELETE … LIMIT` are supported. */
    public object UpdateDeleteLimit : SqlFeature

    /** 支持 `CREATE TABLE … WITHOUT ROWID`。 `CREATE TABLE … WITHOUT ROWID` is supported. */
    public object WithoutRowId : SqlFeature

    /** 支持 `CREATE TABLE … STRICT`。 `CREATE TABLE … STRICT` is supported. */
    public object Strict : SqlFeature

    /**
     * SQLite 特有的文本运算符 `GLOB` / `MATCH` / `REGEXP`。
     *
     * SQLite-specific text operators `GLOB` / `MATCH` / `REGEXP`.
     */
    public object GlobOperators : SqlFeature

    /** `SELECT … FOR UPDATE` 行锁。 `SELECT … FOR UPDATE` row locking. */
    public object SelectForUpdate : SqlFeature

    /**
     * SQLite `PRAGMA` 会话设置（`case_sensitive_like`、`foreign_keys`）。
     *
     * SQLite `PRAGMA` session settings (`case_sensitive_like`, `foreign_keys`).
     */
    public object SessionPragma : SqlFeature

    /**
     * `INSERT OR REPLACE`，不支持 SQL 标准的 `ON CONFLICT` 语法。
     *
     * `INSERT OR REPLACE`, without the SQL standard `ON CONFLICT` syntax.
     */
    public object InsertOrReplace : SqlFeature

    /** SQLite 的 `PRAGMA table_info` schema 内省。 SQLite's `PRAGMA table_info` schema introspection. */
    public object TableInfoPragma : SqlFeature

    /**
     * 通过后端等价的 GROUP_CONCAT/STRING_AGG 实现带分隔符的字符串聚合。
     *
     * Delimited string aggregation via the backend's GROUP_CONCAT/STRING_AGG equivalent.
     */
    public object GroupConcat : SqlFeature

    /**
     * Upsert 使用 `ON DUPLICATE KEY UPDATE` 而非 `ON CONFLICT`。
     *
     * Upserts use `ON DUPLICATE KEY UPDATE` instead of `ON CONFLICT`.
     */
    public object UpsertOnDuplicateKey : SqlFeature

    /** 支持 `CREATE INDEX IF NOT EXISTS`。 `CREATE INDEX IF NOT EXISTS` is supported. */
    public object CreateIndexIfNotExists : SqlFeature
    /** 支持 `DROP INDEX IF EXISTS`。 `DROP INDEX IF EXISTS` is supported. */
    public object DropIndexIfExists : SqlFeature
    /** `DROP INDEX` 必须给出所属表名。 `DROP INDEX` must name the owning table. */
    public object DropIndexRequiresTable : SqlFeature
    /** 支持带 `WHERE` 子句的索引。 Indexes with a `WHERE` clause are supported. */
    public object PartialIndex : SqlFeature
    /** 支持 `GENERATED … VIRTUAL` 生成列。 `GENERATED … VIRTUAL` generated columns are supported. */
    public object VirtualGeneratedColumns : SqlFeature
    /** `REFERENCES` 可写在列定义内。 `REFERENCES` may be declared inline in a column definition. */
    public object InlineForeignKeys : SqlFeature
    /**
     * 支持 `ON DELETE`/`ON UPDATE SET DEFAULT` 动作。
     *
     * `ON DELETE`/`ON UPDATE SET DEFAULT` actions are supported.
     */
    public object ForeignKeySetDefault : SqlFeature
    /** 支持 `NOCASE` 等 SQLite 排序规则名。 SQLite collation names such as `NOCASE` are supported. */
    public object SqliteCollations : SqlFeature
    /** 可观测本地表变更，observe 插件依赖该能力。 Local table changes can be observed, which the observe plugin relies on. */
    public object LocalObservation : SqlFeature
}
