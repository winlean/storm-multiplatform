package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.internal.toStorageValue
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteDialect
import kotlin.jvm.JvmName

/**
 * 用于 `WHERE`、`HAVING` 等子句的布尔表达式节点。
 *
 * Boolean expression node used in `WHERE`, `HAVING` and similar clauses.
 */
public class ConditionalExpression internal constructor(
    internal val node: SqlNode,
) {

    internal fun buildFragment(dialect: Dialect = SqliteDialect): SqlFragment {
        val normalized = Normalizer.normalizeExpr(node)
        return Renderer.renderExpr(dialect, normalized, Renderer.Precedence.OR)
    }

    /**
     * 把本表达式渲染成 SQL 字符串并内联绑定参数，便于诊断；执行时请使用参数绑定。
     *
     * Renders this expression to a SQL string with bound parameters
     * inlined. Useful for diagnostics; use parameter binding at execution time.
     */
    public fun build(): String = build(SqliteDialect)

    /**
     * 为 [dialect] 渲染本表达式并内联参数，便于诊断。
     *
     * Renders this expression for [dialect] with parameters inlined for diagnostics.
     */
    public fun build(dialect: Dialect): String {
        val frag = buildFragment(dialect)
        if (frag.args.isEmpty()) return frag.sql
        val rendered = frag.args.fold(frag.sql) { acc, arg ->
            val replacement = when (arg) {
                null -> "NULL"
                is Number -> arg.toString()
                is Boolean -> if (arg) "1" else "0"
                is ByteArray -> "X'${
                    arg.joinToString("") {
                        it.toInt().and(0xFF).toString(16).padStart(2, '0')
                    }
                }'"

                else -> "'${arg.toString().replace("'", "''")}'"
            }
            acc.replaceFirst("?", replacement)
        }
        return rendered
    }

    /** 用 SQL `AND` 把本表达式与 [other] 组合。 Combines this expression with [other] using SQL `AND`. */
    public infix fun and(other: ConditionalExpression): ConditionalExpression =
        ConditionalExpression(SqlNode.And(node, other.node))

    /** 用 SQL `OR` 把本表达式与 [other] 组合。 Combines this expression with [other] using SQL `OR`. */
    public infix fun or(other: ConditionalExpression): ConditionalExpression =
        ConditionalExpression(SqlNode.Or(node, other.node))

    /** 用 SQL `NOT` 取反本表达式。 Negates this expression using SQL `NOT`. */
    public fun not(): ConditionalExpression =
        ConditionalExpression(SqlNode.Not(node))

    /** 构建与 [value] 的 SQL `=` 比较。 Builds a SQL `=` comparison with [value]. */
    public infix fun eq(value: Any?): ConditionalExpression =
        ConditionalExpression(SqlNode.Cmp("=", node, SqlNode.Param(value)))

    /** 构建与 [value] 的 SQL `<>` 比较。 Builds a SQL `<>` comparison with [value]. */
    public infix fun neq(value: Any?): ConditionalExpression =
        ConditionalExpression(SqlNode.Cmp("<>", node, SqlNode.Param(value)))

    /** 构建 `IS NULL` 判断。 Builds an `IS NULL` check. */
    public fun isNull(): ConditionalExpression =
        ConditionalExpression(SqlNode.IsNull(node, negated = false))

    /** 构建 `IS NOT NULL` 判断。 Builds an `IS NOT NULL` check. */
    public fun isNotNull(): ConditionalExpression =
        ConditionalExpression(SqlNode.IsNull(node, negated = true))

    public companion object {

        internal fun of(node: SqlNode): ConditionalExpression =
            ConditionalExpression(node)

        /** 构建 `column = value` 比较条件。 Builds `column = value`. */
        public infix fun <T> Column<T, *>.eq(value: T?): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("=", this.toIdent(), comparisonParam(value)))

        /** 构建 `column <> value` 比较条件。 Builds `column <> value`. */
        public infix fun <T> Column<T, *>.neq(value: T?): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<>", this.toIdent(), comparisonParam(value)))

        /** 构建 `column > value` 比较条件。 Builds `column > value`. */
        public infix fun <T : Number> Column<T, *>.gt(value: T): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">", this.toIdent(), comparisonParam(value)))

        /** 构建 `column < value` 比较条件。 Builds `column < value`. */
        public infix fun <T : Number> Column<T, *>.lt(value: T): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<", this.toIdent(), comparisonParam(value)))

        /** 构建 `column >= value` 比较条件。 Builds `column >= value`. */
        public infix fun <T : Number> Column<T, *>.gte(value: T): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">=", this.toIdent(), comparisonParam(value)))

        /** 构建 `column <= value` 比较条件。 Builds `column <= value`. */
        public infix fun <T : Number> Column<T, *>.lte(value: T): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<=", this.toIdent(), comparisonParam(value)))

        /** 构建精确小数 `column > value` 比较条件。 Builds an exact decimal `column > value` comparison. */
        @JvmName("gtDecimalValue")
        public infix fun Column<out Decimal?, *>.gt(value: Decimal): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">", toIdent(), comparisonParam(value)))

        /** 构建精确小数 `column < value` 比较条件。 Builds an exact decimal `column < value` comparison. */
        @JvmName("ltDecimalValue")
        public infix fun Column<out Decimal?, *>.lt(value: Decimal): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<", toIdent(), comparisonParam(value)))

        /** 构建精确小数 `column >= value` 比较条件。 Builds an exact decimal `column >= value` comparison. */
        @JvmName("gteDecimalValue")
        public infix fun Column<out Decimal?, *>.gte(value: Decimal): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">=", toIdent(), comparisonParam(value)))

        /** 构建精确小数 `column <= value` 比较条件。 Builds an exact decimal `column <= value` comparison. */
        @JvmName("lteDecimalValue")
        public infix fun Column<out Decimal?, *>.lte(value: Decimal): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<=", toIdent(), comparisonParam(value)))

        /** 构建 `column IS NULL` 判断。 Builds `column IS NULL`. */
        public fun <T> Column<T, *>.isNull(): ConditionalExpression =
            ConditionalExpression(SqlNode.IsNull(this.toIdent(), negated = false))

        /** 构建 `column IS NOT NULL` 判断。 Builds `column IS NOT NULL`. */
        public fun <T> Column<T, *>.isNotNull(): ConditionalExpression =
            ConditionalExpression(SqlNode.IsNull(this.toIdent(), negated = true))

        /** 构建使用当前方言的 NULL 安全相等比较。 Builds a NULL-safe equality comparison using the active dialect. */
        public infix fun <T> Column<T, *>.eqDistinct(value: T?): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("IS", toIdent(), comparisonParam(value)))

        /** 构建使用当前方言的 NULL 安全不等比较。 Builds a NULL-safe inequality comparison using the active dialect. */
        public infix fun <T> Column<T, *>.neqDistinct(value: T?): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("IS NOT", toIdent(), comparisonParam(value)))

        /** 构建 `column LIKE pattern` 匹配条件。 Builds `column LIKE pattern`. */
        public infix fun Column<String, *>.like(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Like(this.toIdent(), SqlNode.Param(pattern), negated = false),
            )

        /** 构建 `column NOT LIKE pattern` 匹配条件。 Builds `column NOT LIKE pattern`. */
        public infix fun Column<String, *>.notLike(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Like(this.toIdent(), SqlNode.Param(pattern), negated = true),
            )

        /** 构建带转义符的 `column LIKE pattern ESCAPE escape` 匹配。 Builds `column LIKE pattern ESCAPE escape`. */
        public fun Column<String, *>.likeEscape(
            pattern: String,
            escape: String,
        ): ConditionalExpression = ConditionalExpression(
            SqlNode.Like(
                this.toIdent(),
                SqlNode.Param(pattern),
                negated = false,
                escape = SqlNode.Param(escape),
            ),
        )

        /** 构建 `column GLOB pattern` 匹配条件。 Builds `column GLOB pattern`. */
        public infix fun Column<String, *>.glob(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Glob(this.toIdent(), SqlNode.Param(pattern), negated = false),
            )

        /** 构建 `column NOT GLOB pattern` 匹配条件。 Builds `column NOT GLOB pattern`. */
        public infix fun Column<String, *>.notGlob(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Glob(this.toIdent(), SqlNode.Param(pattern), negated = true),
            )

        /** 构建 `column REGEXP pattern` 匹配条件。 Builds `column REGEXP pattern`. */
        public infix fun Column<String, *>.regexp(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Regexp(this.toIdent(), SqlNode.Param(pattern), negated = false),
            )

        /** 构建 `column NOT REGEXP pattern` 匹配条件。 Builds `column NOT REGEXP pattern`. */
        public infix fun Column<String, *>.notRegexp(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Regexp(this.toIdent(), SqlNode.Param(pattern), negated = true),
            )

        /** 构建 `column MATCH pattern` 匹配条件。 Builds `column MATCH pattern`. */
        public infix fun Column<String, *>.match(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Match(this.toIdent(), SqlNode.Param(pattern), negated = false),
            )

        /** 构建 `column NOT MATCH pattern` 匹配条件。 Builds `column NOT MATCH pattern`. */
        public infix fun Column<String, *>.notMatch(pattern: String): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Match(this.toIdent(), SqlNode.Param(pattern), negated = true),
            )

        /** 构建 `column IS TRUE` 判断。 Builds `column IS TRUE`. */
        public fun <B : Boolean?> Column<B, *>.isTrue(): ConditionalExpression =
            ConditionalExpression(
                SqlNode.IsTruthy(this.toIdent(), truthy = true, unknown = false, negated = false),
            )

        /** 构建 `column IS FALSE` 判断。 Builds `column IS FALSE`. */
        public fun <B : Boolean?> Column<B, *>.isFalse(): ConditionalExpression =
            ConditionalExpression(
                SqlNode.IsTruthy(this.toIdent(), truthy = false, unknown = false, negated = false),
            )

        /** 构建 `column IN (values...)` 条件。 Builds `column IN (values...)`. */
        public fun <T> Column<T, *>.`in`(values: Collection<T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.InList(
                    this.toIdent(),
                    values.map { comparisonParam(it) },
                    negated = false,
                ),
            )

        /** 构建 `column NOT IN (values...)` 条件。 Builds `column NOT IN (values...)`. */
        public fun <T> Column<T, *>.notIn(values: Collection<T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.InList(
                    this.toIdent(),
                    values.map { comparisonParam(it) },
                    negated = true,
                ),
            )

        /** 构建 `column IN (subquery)` 条件。 Builds `column IN (subquery)`. */
        public infix fun <T> Column<T, *>.`in`(query: QueryBuilder<*>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.InSubquery(
                    this.toIdent(),
                    query.buildSelectStmt(),
                    negated = false,
                ),
            )

        /** 构建 `column NOT IN (subquery)` 条件。 Builds `column NOT IN (subquery)`. */
        public infix fun <T> Column<T, *>.notIn(query: QueryBuilder<*>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.InSubquery(
                    this.toIdent(),
                    query.buildSelectStmt(),
                    negated = true,
                ),
            )

        /** 构建 `EXISTS (subquery)` 条件。 Builds `EXISTS (subquery)`. */
        public fun exists(query: QueryBuilder<*>): ConditionalExpression =
            ConditionalExpression(SqlNode.Exists(query.buildSelectStmt(), negated = false))

        /** 构建 `NOT EXISTS (subquery)` 条件。 Builds `NOT EXISTS (subquery)`. */
        public fun notExists(query: QueryBuilder<*>): ConditionalExpression =
            ConditionalExpression(SqlNode.Exists(query.buildSelectStmt(), negated = true))

        /** 构建 `column = otherColumn` 比较条件。 Builds `column = otherColumn`. */
        public infix fun <T> Column<T, *>.eq(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("=", this.toIdent(), other.toIdent()))

        /** 构建 `column <> otherColumn` 比较条件。 Builds `column <> otherColumn`. */
        public infix fun <T> Column<T, *>.neq(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<>", this.toIdent(), other.toIdent()))

        /** 构建 `column > otherColumn` 比较条件。 Builds `column > otherColumn`. */
        public infix fun <T : Number> Column<T, *>.gt(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">", this.toIdent(), other.toIdent()))

        /** 构建 `column < otherColumn` 比较条件。 Builds `column < otherColumn`. */
        public infix fun <T : Number> Column<T, *>.lt(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<", this.toIdent(), other.toIdent()))

        /** 构建 `column >= otherColumn` 比较条件。 Builds `column >= otherColumn`. */
        public infix fun <T : Number> Column<T, *>.gte(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">=", this.toIdent(), other.toIdent()))

        /** 构建 `column <= otherColumn` 比较条件。 Builds `column <= otherColumn`. */
        public infix fun <T : Number> Column<T, *>.lte(other: Column<T, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<=", this.toIdent(), other.toIdent()))

        /** 构建精确小数 `column > otherColumn` 比较条件。 Builds an exact decimal `column > otherColumn` comparison. */
        @JvmName("gtDecimalColumn")
        public infix fun Column<out Decimal?, *>.gt(other: Column<out Decimal?, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">", toIdent(), other.toIdent()))

        /** 构建精确小数 `column < otherColumn` 比较条件。 Builds an exact decimal `column < otherColumn` comparison. */
        @JvmName("ltDecimalColumn")
        public infix fun Column<out Decimal?, *>.lt(other: Column<out Decimal?, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<", toIdent(), other.toIdent()))

        /** 构建精确小数 `column >= otherColumn` 比较条件。 Builds an exact decimal `column >= otherColumn` comparison. */
        @JvmName("gteDecimalColumn")
        public infix fun Column<out Decimal?, *>.gte(other: Column<out Decimal?, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp(">=", toIdent(), other.toIdent()))

        /** 构建精确小数 `column <= otherColumn` 比较条件。 Builds an exact decimal `column <= otherColumn` comparison. */
        @JvmName("lteDecimalColumn")
        public infix fun Column<out Decimal?, *>.lte(other: Column<out Decimal?, *>): ConditionalExpression =
            ConditionalExpression(SqlNode.Cmp("<=", toIdent(), other.toIdent()))

        /**
         * 构建边界为字面量的 `column BETWEEN lower AND upper` 条件。
         *
         * Builds `column BETWEEN lower AND upper` with literal bounds.
         */
        @JvmName("betweenValues")
        public infix fun <T : Comparable<T>> Column<T, *>.between(bounds: Pair<T, T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    comparisonParam(bounds.first),
                    comparisonParam(bounds.second),
                    negated = false,
                ),
            )

        /**
         * 构建边界为列的 `column BETWEEN lowerColumn AND upperColumn` 条件。
         *
         * Builds `column BETWEEN lowerColumn AND upperColumn`.
         */
        @JvmName("betweenColumns")
        public infix fun <T : Comparable<T>> Column<T, *>.between(bounds: Pair<Column<T, *>, Column<T, *>>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    bounds.first.toIdent(),
                    bounds.second.toIdent(),
                    negated = false,
                ),
            )

        /**
         * 构建边界为字面量的 `column NOT BETWEEN lower AND upper` 条件。
         *
         * Builds `column NOT BETWEEN lower AND upper` with literal bounds.
         */
        @JvmName("notBetweenValues")
        public infix fun <T : Comparable<T>> Column<T, *>.notBetween(bounds: Pair<T, T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    comparisonParam(bounds.first),
                    comparisonParam(bounds.second),
                    negated = true,
                ),
            )

        /**
         * 构建边界为列的 `column NOT BETWEEN lowerColumn AND upperColumn` 条件。
         *
         * Builds `column NOT BETWEEN lowerColumn AND upperColumn`.
         */
        @JvmName("notBetweenColumns")
        public infix fun <T : Comparable<T>> Column<T, *>.notBetween(bounds: Pair<Column<T, *>, Column<T, *>>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    bounds.first.toIdent(),
                    bounds.second.toIdent(),
                    negated = true,
                ),
            )

        /**
         * 构建 `column BETWEEN range.start AND range.endInclusive` 条件，两端均取自 [range]。
         *
         * Builds `column BETWEEN range.start AND range.endInclusive`.
         */
        @JvmName("betweenRange")
        public infix fun <T : Comparable<T>> Column<T, *>.between(range: ClosedRange<T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    comparisonParam(range.start),
                    comparisonParam(range.endInclusive),
                    negated = false,
                ),
            )

        /**
         * 构建 `column NOT BETWEEN range.start AND range.endInclusive` 条件，两端均取自 [range]。
         *
         * Builds `column NOT BETWEEN range.start AND range.endInclusive`.
         */
        @JvmName("notBetweenRange")
        public infix fun <T : Comparable<T>> Column<T, *>.notBetween(range: ClosedRange<T>): ConditionalExpression =
            ConditionalExpression(
                SqlNode.Between(
                    this.toIdent(),
                    comparisonParam(range.start),
                    comparisonParam(range.endInclusive),
                    negated = true,
                ),
            )

        /**
         * 构建边界为精确小数字面量的 `column BETWEEN lower AND upper` 条件。
         *
         * Builds `column BETWEEN lower AND upper` with exact decimal literal bounds.
         */
        @JvmName("betweenNullableDecimalValues")
        public infix fun Column<Decimal?, *>.between(bounds: Pair<Decimal, Decimal>): ConditionalExpression =
            ConditionalExpression(SqlNode.Between(toIdent(), comparisonParam(bounds.first), comparisonParam(bounds.second)))

        /**
         * 构建边界为精确小数字面量的 `column NOT BETWEEN lower AND upper` 条件。
         *
         * Builds `column NOT BETWEEN lower AND upper` with exact decimal literal bounds.
         */
        @JvmName("notBetweenNullableDecimalValues")
        public infix fun Column<Decimal?, *>.notBetween(bounds: Pair<Decimal, Decimal>): ConditionalExpression =
            ConditionalExpression(SqlNode.Between(toIdent(), comparisonParam(bounds.first), comparisonParam(bounds.second), negated = true))

        /**
         * 构建边界为精确小数列的 `column BETWEEN lowerColumn AND upperColumn` 条件。
         *
         * Builds `column BETWEEN lowerColumn AND upperColumn` with exact decimal column bounds.
         */
        @JvmName("betweenNullableDecimalColumns")
        public infix fun Column<Decimal?, *>.between(bounds: Pair<Column<out Decimal?, *>, Column<out Decimal?, *>>): ConditionalExpression =
            ConditionalExpression(SqlNode.Between(toIdent(), bounds.first.toIdent(), bounds.second.toIdent()))

        /**
         * 构建边界为精确小数列的 `column NOT BETWEEN lowerColumn AND upperColumn` 条件。
         *
         * Builds `column NOT BETWEEN lowerColumn AND upperColumn` with exact decimal column bounds.
         */
        @JvmName("notBetweenNullableDecimalColumns")
        public infix fun Column<Decimal?, *>.notBetween(bounds: Pair<Column<out Decimal?, *>, Column<out Decimal?, *>>): ConditionalExpression =
            ConditionalExpression(SqlNode.Between(toIdent(), bounds.first.toIdent(), bounds.second.toIdent(), negated = true))

        /**
         * 构建 `column BETWEEN range.start AND range.endInclusive` 条件，边界为精确小数字面量，两端均取自 [range]。
         *
         * Builds `column BETWEEN range.start AND range.endInclusive` with exact decimal literal bounds.
         */
        @JvmName("betweenNullableDecimalRange")
        public infix fun Column<Decimal?, *>.between(range: ClosedRange<Decimal>): ConditionalExpression =
            this between (range.start to range.endInclusive)

        /**
         * 构建 `column NOT BETWEEN range.start AND range.endInclusive` 条件，边界为精确小数字面量，两端均取自 [range]。
         *
         * Builds `column NOT BETWEEN range.start AND range.endInclusive` with exact decimal literal bounds.
         */
        @JvmName("notBetweenNullableDecimalRange")
        public infix fun Column<Decimal?, *>.notBetween(range: ClosedRange<Decimal>): ConditionalExpression =
            this notBetween (range.start to range.endInclusive)
    }
}

internal fun Column<*, *>.toIdent(): SqlNode {
    val table = tableName
    val type = dataType.takeIf { it == DataType.DECIMAL }
    return if (table != null) SqlNode.QualifiedIdent(listOf(table, fieldName), type)
    else SqlNode.Ident(fieldName, type)
}

private fun Column<*, *>.comparisonParam(value: Any?): SqlNode.Param =
    SqlNode.Param(toStorageValue(this, value), dataType.takeIf { it == DataType.DECIMAL })

internal fun toFuncArg(arg: Any?): SqlNode = when (arg) {
    is Column<*, *> -> arg.toIdent()
    is ConditionalExpression -> arg.node
    null -> SqlNode.LiteralT.Null
    else -> SqlNode.Param(arg)
}
