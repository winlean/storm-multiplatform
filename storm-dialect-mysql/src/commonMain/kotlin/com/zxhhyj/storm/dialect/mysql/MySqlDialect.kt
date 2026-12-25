package com.zxhhyj.storm.dialect.mysql

import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.FunctionProvider
import com.zxhhyj.storm.sql.MigrationSessionLock
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode

/**
 * MySQL / MariaDB。
 *
 * 对 Storm 有影响的差异：
 *  - 标识符用反引号引用；
 *  - upsert 使用 `ON DUPLICATE KEY UPDATE`，而非 `ON CONFLICT`；
 *  - `JSON` 不是合法的 `CAST` 目标类型，因此 JSON 参数绑定时不加 cast；
 *  - 通用 MySQL/MariaDB 语法没有 `INSERT ... RETURNING`；
 *  - 布尔类型是 `TINYINT(1)`，时间点是 `DATETIME(6)`（按 UTC 存储）；
 *  - 索引 DDL 使用通用 MySQL/MariaDB 语法，不用 MariaDB 专有的 `IF [NOT] EXISTS`。
 *
 * 初始化使用由驱动持有、跨越 commit/rollback 的数据库级 advisory 会话锁。
 * MySQL 的 DDL 仍会隐式提交；迁移在 DDL 与 schema 版本更新之间不具备原子性。
 *
 * MySQL / MariaDB.
 *
 * Differences that matter to Storm:
 *  - identifiers are quoted with backticks;
 *  - upserts use `ON DUPLICATE KEY UPDATE` instead of `ON CONFLICT`;
 *  - `JSON` is not a valid `CAST` target, so JSON parameters are bound without a cast;
 *  - the common MySQL/MariaDB syntax has no `INSERT ... RETURNING`;
 *  - booleans are `TINYINT(1)`, instants are `DATETIME(6)` (stored as UTC);
 *  - index DDL uses the common MySQL/MariaDB syntax, not MariaDB-only `IF [NOT] EXISTS`.
 *
 * Initialisation uses a database-scoped advisory session lock held by the driver
 * through commit/rollback. MySQL DDL still implicitly commits; migrations are not
 * atomic across DDL and schema version updates.
 */
public object MySqlDialect : Dialect {

    override val name: String = "mysql"

    override val offsetOnlyLimitLiteral: String = "18446744073709551615"

    override val maxBoundParameters: Int = 65_535

    override fun quoteIdentifier(identifier: String): String =
        "`" + identifier.replace("`", "``") + "`"

    override fun columnType(dataType: DataType): String = when (dataType) {
        DataType.NULL -> ""
        DataType.INTEGER -> "BIGINT"
        DataType.REAL -> "DOUBLE"
        // MySQL 无法为没有前缀长度的 TEXT 列建索引，而 Storm 并没有声明长度。用 VARCHAR(255)
        // 可以让键保持可用；严格模式下超长值会报错，而不是被静默截断。
        // MySQL cannot index a TEXT column without a prefix length, and Storm has no
        // declared length. VARCHAR(255) keeps keys usable; strict mode turns an
        // over-long value into an error rather than silent truncation.
        DataType.TEXT -> "VARCHAR(255)"
        DataType.BLOB -> "BLOB"
        DataType.BOOLEAN -> "TINYINT(1)"
        DataType.JSON -> "JSON"
        DataType.TIMESTAMP -> "DATETIME(6)"
        DataType.UUID -> "CHAR(36)"
        DataType.DECIMAL -> "DECIMAL(18,6)"
    }

    override fun tableMetadataQuery(): String =
        "SELECT CASE WHEN table_type = 'BASE TABLE' THEN 'TABLE' ELSE table_type END " +
                "FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?"

    override fun columnMetadataQuery(): String = """
        SELECT column_name,
               CASE WHEN data_type = 'longtext' AND LOWER(VERSION()) LIKE '%mariadb%'
                    THEN 'mariadb longtext' ELSE column_type END,
               CASE WHEN is_nullable = 'YES' THEN 1 ELSE 0 END,
               CASE WHEN UPPER(extra) LIKE '%VIRTUAL GENERATED%' THEN 'VIRTUAL'
                    WHEN UPPER(extra) LIKE '%STORED GENERATED%' THEN 'STORED' ELSE 'NONE' END,
               CASE WHEN LOWER(extra) LIKE '%auto_increment%' THEN 1 ELSE 0 END
        FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position
    """.trimIndent()

    override fun primaryKeyMetadataQuery(): String =
        "SELECT column_name FROM information_schema.statistics WHERE table_schema = DATABASE() " +
                "AND table_name = ? AND index_name = 'PRIMARY' ORDER BY seq_in_index"

    override fun indexMetadataQuery(): String = """
        SELECT index_name, CASE WHEN non_unique = 0 THEN 1 ELSE 0 END, column_name,
               CASE collation WHEN 'D' THEN 1 WHEN 'A' THEN 0 ELSE NULL END,
               CASE WHEN sub_part IS NULL AND column_name IS NOT NULL AND index_type = 'BTREE' THEN 1 ELSE 0 END
        FROM information_schema.statistics
        WHERE table_schema = DATABASE() AND table_name = ? AND index_name <> 'PRIMARY'
        ORDER BY index_name, seq_in_index
    """.trimIndent()

    override fun foreignKeyMetadataQuery(): String = """
        SELECT k.constraint_name, k.column_name, k.referenced_table_name, k.referenced_column_name,
               r.update_rule, r.delete_rule,
               CASE WHEN k.referenced_table_schema = DATABASE() THEN 1 ELSE 0 END, 1
        FROM information_schema.key_column_usage k
        JOIN information_schema.referential_constraints r ON r.constraint_schema = k.constraint_schema
             AND r.constraint_name = k.constraint_name AND r.table_name = k.table_name
        WHERE k.table_schema = DATABASE() AND k.table_name = ? AND k.referenced_table_name IS NOT NULL
        ORDER BY k.constraint_name, k.ordinal_position
    """.trimIndent()

    override fun normalizeForeignKeyAction(action: String): String =
        if (action.equals("NO ACTION", ignoreCase = true)) "RESTRICT" else action.uppercase()

    override fun matchesColumnType(type: DataType, actualType: String): Boolean {
        val actual = actualType.trim().lowercase().replace(Regex("\\s*,\\s*"), ",")
        return when (type) {
            // 整数的显示宽度随服务器版本而变，并且不改变取值范围。
            // Integer display widths vary by server version and don't change the value range.
            DataType.INTEGER -> actual.matches(Regex("bigint(?:\\(\\d+\\))?"))
            DataType.BOOLEAN -> actual.matches(Regex("tinyint(?:\\(\\d+\\))?")) || actual in setOf("boolean", "bool")
            // MariaDB 的 JSON 别名底层是 LONGTEXT 存储；这里不会校验 JSON 的 CHECK 约束。
            // MariaDB's JSON alias uses LONGTEXT storage; this does not validate JSON CHECK constraints.
            DataType.JSON -> actual == "json" || actual == "mariadb longtext"
            else -> columnType(type).equals(actual, ignoreCase = true)
        }
    }

    override val insertDefaultValuesClause: String = "() VALUES ()"

    override fun autoincrementClause(): String = " AUTO_INCREMENT"

    override fun jsonParameterCastType(): String? = null

    override fun decimalParameterCastType(): String = "DECIMAL(38,18)"

    override fun groupConcatSql(valueSql: String, separator: String): SqlFragment {
        val hex = separator.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return SqlFragment("GROUP_CONCAT($valueSql SEPARATOR X'$hex')", emptyList())
    }

    override fun nullSafeComparison(left: SqlNode, right: SqlNode, negated: Boolean): SqlNode {
        val equals = SqlNode.Cmp("<=>", left, right)
        return if (negated) SqlNode.Not(equals) else equals
    }

    // DATETIME 不带时区；Storm 存的是 UTC 墙上时间，所以读回时能原样往返。
    // DATETIME has no zone; Storm stores the UTC wall clock so reads round-trip.
    override val timestampIsZoneAware: Boolean = false

    override fun migrationSessionLock(): MigrationSessionLock = MigrationSessionLock(
        "SELECT GET_LOCK(CONCAT('storm:migration:', MD5(DATABASE())), 30);",
        "SELECT RELEASE_LOCK(CONCAT('storm:migration:', MD5(DATABASE())));",
    )

    override val functionProvider: FunctionProvider get() = MySqlFunctionProvider

    override fun supports(feature: SqlFeature): Boolean = feature !in UNSUPPORTED

    private val UNSUPPORTED = setOf(
        // MariaDB 10.5 支持 RETURNING，MySQL 8 不支持。
        // MariaDB 10.5 supports RETURNING, but MySQL 8 does not.
        SqlFeature.Returning,
        SqlFeature.WithoutRowId,
        SqlFeature.Strict,
        SqlFeature.GlobOperators,
        SqlFeature.SessionPragma,
        SqlFeature.InsertOrReplace,
        SqlFeature.TableInfoPragma,
        SqlFeature.CreateIndexIfNotExists,
        SqlFeature.DropIndexIfExists,
        SqlFeature.PartialIndex,
        SqlFeature.InlineForeignKeys,
        SqlFeature.ForeignKeySetDefault,
        SqlFeature.SqliteCollations,
        SqlFeature.LocalObservation,
    )
}
