package com.zxhhyj.storm.dialect.postgresql

import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.FunctionProvider
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode

/**
 * PostgreSQL 的 [Dialect]。
 *
 * 类型映射依据 Storm 的存储类别，而非 PostgreSQL 原生目录：`INTEGER` 在 SQLite
 * 侧同时覆盖 `int` 与 `long` 列，因此这里拓宽为 `BIGINT`；`REAL` 出于同样的
 * 原因拓宽为 `DOUBLE PRECISION`。拓宽不会丢失 Storm 可能存下的值，收窄则会。
 *
 * The [Dialect] for PostgreSQL.
 *
 * Type mapping follows Storm's storage classes, not PostgreSQL's native
 * catalogue: `INTEGER` covers both `int` and `long` columns on the SQLite
 * side, so it widens to `BIGINT` here; `REAL` widens to `DOUBLE PRECISION`
 * for the same reason. Widening never loses a value Storm could have stored,
 * while narrowing could.
 */
public object PostgreSqlDialect : Dialect {

    override val name: String = "postgresql"

    override val offsetOnlyLimitLiteral: String? = null
    override val quotedLabelsAreCaseSensitive: Boolean = true
    override fun allowsForwardCteReferences(recursive: Boolean): Boolean = recursive

    override fun columnType(type: DataType): String = when (type) {
        DataType.NULL -> "TEXT"
        DataType.INTEGER -> "BIGINT"
        DataType.REAL -> "DOUBLE PRECISION"
        DataType.TEXT -> "TEXT"
        DataType.BLOB -> "BYTEA"
        DataType.BOOLEAN -> "BOOLEAN"
        DataType.JSON -> "JSONB"
        DataType.UUID -> "UUID"
        DataType.DECIMAL -> "NUMERIC(18,6)"
        DataType.TIMESTAMP -> "TIMESTAMPTZ"
    }

    private const val RESOLVED_TABLE = "pg_catalog.to_regclass(pg_catalog.quote_ident(CAST(? AS text)))"

    override fun tableMetadataQuery(): String =
        "SELECT CASE WHEN c.relkind IN ('r', 'p') THEN 'TABLE' ELSE c.relkind::text END " +
                "FROM pg_catalog.pg_class c WHERE c.oid = $RESOLVED_TABLE"

    override fun columnMetadataQuery(): String = """
        SELECT a.attname::text, pg_catalog.format_type(a.atttypid, a.atttypmod),
               CASE WHEN a.attnotnull THEN 0 ELSE 1 END,
               CASE a.attgenerated WHEN 's' THEN 'STORED' WHEN 'v' THEN 'VIRTUAL' ELSE 'NONE' END,
               CASE WHEN a.attidentity <> '' OR
                    (pg_catalog.pg_get_serial_sequence(c.oid::regclass::text, a.attname) IS NOT NULL AND
                     pg_catalog.pg_get_expr(d.adbin, d.adrelid) LIKE 'nextval(%') THEN 1 ELSE 0 END
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = $RESOLVED_TABLE AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attnum
    """.trimIndent()

    override fun primaryKeyMetadataQuery(): String = """
        SELECT a.attname::text FROM pg_catalog.pg_constraint c
        CROSS JOIN LATERAL unnest(c.conkey) WITH ORDINALITY AS k(attnum, pos)
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
        WHERE c.conrelid = $RESOLVED_TABLE AND c.contype = 'p'
        ORDER BY k.pos
    """.trimIndent()

    override fun indexMetadataQuery(): String = """
        SELECT idx.relname::text, CASE WHEN i.indisunique THEN 1 ELSE 0 END, a.attname::text,
               CASE WHEN (i.indoption[(k.pos - 1)::int] & 1) <> 0 THEN 1 ELSE 0 END,
               CASE WHEN i.indpred IS NULL AND i.indexprs IS NULL AND i.indisvalid AND i.indisready
                    AND am.amname = 'btree' THEN 1 ELSE 0 END
        FROM pg_catalog.pg_index i
        JOIN pg_catalog.pg_class idx ON idx.oid = i.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = idx.relam
        CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
        LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
        WHERE i.indrelid = $RESOLVED_TABLE AND NOT i.indisprimary AND k.pos <= i.indnkeyatts
        ORDER BY idx.relname, k.pos
    """.trimIndent()

    override fun foreignKeyMetadataQuery(): String = """
        SELECT c.oid::text, src.attname::text, target.relname::text, dst.attname::text,
               CASE c.confupdtype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE'
                    WHEN 'n' THEN 'SET NULL' WHEN 'd' THEN 'SET DEFAULT' END,
               CASE c.confdeltype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE'
                    WHEN 'n' THEN 'SET NULL' WHEN 'd' THEN 'SET DEFAULT' END,
               CASE WHEN pg_catalog.pg_table_is_visible(target.oid) THEN 1 ELSE 0 END,
               CASE WHEN c.convalidated AND NOT c.condeferrable AND c.confmatchtype = 's' THEN 1 ELSE 0 END
        FROM pg_catalog.pg_constraint c
        JOIN pg_catalog.pg_class target ON target.oid = c.confrelid
        CROSS JOIN LATERAL unnest(c.conkey, c.confkey) WITH ORDINALITY AS k(srcnum, dstnum, pos)
        JOIN pg_catalog.pg_attribute src ON src.attrelid = c.conrelid AND src.attnum = k.srcnum
        JOIN pg_catalog.pg_attribute dst ON dst.attrelid = c.confrelid AND dst.attnum = k.dstnum
        WHERE c.conrelid = $RESOLVED_TABLE AND c.contype = 'f'
        ORDER BY c.oid, k.pos
    """.trimIndent()

    override fun matchesColumnType(type: DataType, actualType: String): Boolean {
        val actual = actualType.trim().lowercase().replace(Regex("\\s*,\\s*"), ",")
        return when (type) {
            DataType.INTEGER -> actual in setOf("bigint", "int8")
            DataType.REAL -> actual in setOf("double precision", "float8")
            DataType.TEXT, DataType.NULL -> actual in setOf("text", "varchar", "character varying")
            DataType.TIMESTAMP -> actual in setOf("timestamp with time zone", "timestamp(6) with time zone", "timestamptz", "timestamptz(6)")
            DataType.DECIMAL -> actual in setOf("numeric(18,6)", "decimal(18,6)")
            DataType.BOOLEAN -> actual in setOf("boolean", "bool")
            else -> columnType(type).equals(actual, ignoreCase = true)
        }
    }

    override fun decimalParameterCastType(): String = "NUMERIC"

    override fun groupConcatSql(valueSql: String, separator: String): SqlFragment =
        SqlFragment("STRING_AGG(CAST($valueSql AS TEXT), ?)", listOf(separator))

    override fun nullSafeComparison(left: SqlNode, right: SqlNode, negated: Boolean): SqlNode =
        SqlNode.Cmp(if (negated) "IS DISTINCT FROM" else "IS NOT DISTINCT FROM", left, right)

    override val maxBoundParameters: Int = 65_535

    override fun autoincrementClause(): String = " GENERATED BY DEFAULT AS IDENTITY"

    override val functionProvider: FunctionProvider get() = PostgreSqlFunctionProvider

    override fun migrationLockStatement(): String =
        "SELECT pg_advisory_xact_lock(4815162342);"

    override fun supports(feature: SqlFeature): Boolean = feature !in UNSUPPORTED

    private val UNSUPPORTED = setOf(
        // 没有 rowid：生成的 id 通过 RETURNING 返回。
        // `UPDATE … LIMIT` / `DELETE … LIMIT` 不是 PostgreSQL 语法。
        // No rowid: the generated id comes back through RETURNING.
        // `UPDATE … LIMIT` / `DELETE … LIMIT` are not PostgreSQL syntax.
        SqlFeature.UpdateDeleteLimit,
        SqlFeature.WithoutRowId,
        SqlFeature.Strict,
        SqlFeature.GlobOperators,
        SqlFeature.SessionPragma,
        SqlFeature.InsertOrReplace,
        SqlFeature.TableInfoPragma,
        // PostgreSQL 的 upsert 使用标准的 `ON CONFLICT`。
        // PostgreSQL upserts use the standard `ON CONFLICT`.
        SqlFeature.UpsertOnDuplicateKey,
        SqlFeature.DropIndexRequiresTable,
        SqlFeature.VirtualGeneratedColumns,
        SqlFeature.SqliteCollations,
        SqlFeature.LocalObservation,
    )
}
