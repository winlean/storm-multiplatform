package com.zxhhyj.storm.sql

/** SQL 表达式树的根节点；每个节点都渲染成一段 SQL。 Root of the SQL expression tree; every node renders to a fragment of SQL. */
public sealed interface SqlNode {

    /**
     * 单段标识符，例如列名，可选携带其 [DataType]。
     *
     * A single-part identifier such as a column name, optionally carrying its [DataType].
     */
    public data class Ident(val name: String, val dataType: DataType? = null) : SqlNode

    /**
     * 由 [parts] 以点连接的标识符，例如 `schema.table`。
     *
     * A dotted identifier such as `schema.table`, built by joining [parts].
     */
    public data class QualifiedIdent(val parts: List<String>, val dataType: DataType? = null) : SqlNode

    /** 选择全部列的 `*` 通配符。 The `*` wildcard that selects every column. */
    public data object Star : SqlNode

    /** 绑定 [value] 的 `?` 占位符。 A `?` placeholder bound to [value]. */
    public data class Param(val value: Any?, val dataType: DataType? = null) : SqlNode

    /** 直接写入 SQL 文本的常量值。 A constant value written directly into the SQL text. */
    public sealed interface LiteralT : SqlNode {
        /** 单引号文本字面量。 A single-quoted text literal. */
        public data class Text(val value: String) : LiteralT
        /** 整数字面量。 An integer literal. */
        public data class Integer(val value: Long) : LiteralT
        /** 浮点数字面量。 A floating-point literal. */
        public data class Real(val value: Double) : LiteralT
        /** 十六进制 `X'…'` 二进制字面量，按内容比较。 A hexadecimal `X'…'` blob literal, compared by content. */
        public data class Blob(val value: ByteArray) : LiteralT {
            override fun equals(other: Any?): Boolean =
                other is Blob && value.contentEquals(other.value)

            override fun hashCode(): Int = value.contentHashCode()
        }

        /** `NULL` 字面量。 The `NULL` literal. */
        public data object Null : LiteralT
    }

    /** [left] 与 [right] 的逻辑 `AND`。 A logical `AND` of [left] and [right]. */
    public data class And(val left: SqlNode, val right: SqlNode) : SqlNode

    /** [left] 与 [right] 的逻辑 `OR`。 A logical `OR` of [left] and [right]. */
    public data class Or(val left: SqlNode, val right: SqlNode) : SqlNode

    /** 对 [operand] 的逻辑取反。 A logical negation of [operand]. */
    public data class Not(val operand: SqlNode) : SqlNode

    /** 二元比较；[op] 存放 `=`、`>=` 等运算符。 A binary comparison; [op] holds the operator such as `=` or `>=`. */
    public data class Cmp(val op: String, val left: SqlNode, val right: SqlNode) : SqlNode

    /** 对 [expr] 的 `IS [NOT] NULL` 判断。 An `IS [NOT] NULL` test on [expr]. */
    public data class IsNull(val expr: SqlNode, val negated: Boolean = false) : SqlNode

    /** 对 [expr] 的 `IS [NOT] TRUE|FALSE|UNKNOWN` 判断。 An `IS [NOT] TRUE|FALSE|UNKNOWN` test on [expr]. */
    public data class IsTruthy(
        val expr: SqlNode,
        val truthy: Boolean = true,
        val unknown: Boolean = false,
        val negated: Boolean = false,
    ) : SqlNode

    /** 针对固定列表 [values] 的 `[NOT] IN (…)` 判断。 An `[NOT] IN (…)` test against the fixed list [values]. */
    public data class InList(
        val expr: SqlNode,
        val values: List<SqlNode>,
        val negated: Boolean = false,
    ) : SqlNode

    /** 针对 [query] 的 `[NOT] IN (SELECT …)` 判断。 An `[NOT] IN (SELECT …)` test against [query]. */
    public data class InSubquery(
        val expr: SqlNode,
        val query: SelectStmt,
        val negated: Boolean = false,
    ) : SqlNode

    /** 对 [query] 的 `[NOT] EXISTS (SELECT …)` 判断。 An `[NOT] EXISTS (SELECT …)` test on [query]. */
    public data class Exists(
        val query: SelectStmt,
        val negated: Boolean = false,
    ) : SqlNode

    /**
     * [expr] 与 [pattern] 的 `[NOT] LIKE` 匹配，可带 `ESCAPE`。
     *
     * A `[NOT] LIKE` match of [expr] against [pattern], with an optional `ESCAPE`.
     */
    public data class Like(
        val expr: SqlNode,
        val pattern: SqlNode,
        val negated: Boolean = false,
        val escape: SqlNode? = null,
    ) : SqlNode

    /** [expr] 与 [pattern] 的 `[NOT] GLOB` 匹配。 A `[NOT] GLOB` match of [expr] against [pattern]. */
    public data class Glob(
        val expr: SqlNode,
        val pattern: SqlNode,
        val negated: Boolean = false,
    ) : SqlNode

    /** [expr] 与 [pattern] 的 `[NOT] REGEXP` 匹配。 A `[NOT] REGEXP` match of [expr] against [pattern]. */
    public data class Regexp(
        val expr: SqlNode,
        val pattern: SqlNode,
        val negated: Boolean = false,
    ) : SqlNode

    /** [expr] 与 [pattern] 的 `[NOT] MATCH` 匹配。 A `[NOT] MATCH` match of [expr] against [pattern]. */
    public data class Match(
        val expr: SqlNode,
        val pattern: SqlNode,
        val negated: Boolean = false,
    ) : SqlNode

    /**
     * 对 [expr] 的 `[NOT] BETWEEN [low] AND [high]` 区间判断。
     *
     * A `[NOT] BETWEEN [low] AND [high]` range test on [expr].
     */
    public data class Between(
        val expr: SqlNode,
        val low: SqlNode,
        val high: SqlNode,
        val negated: Boolean = false,
    ) : SqlNode

    /**
     * 搜索式 `CASE WHEN … THEN … END` 表达式，条件对来自 [whens]。
     *
     * A searched `CASE WHEN … THEN … END` expression over [whens].
     */
    public data class Case(
        val whens: List<Pair<SqlNode, SqlNode>>,
        val otherwise: SqlNode? = null,
    ) : SqlNode

    /** `CASE [expr] WHEN … THEN … END` 表达式。 A `CASE [expr] WHEN … THEN … END` expression. */
    public data class SimpleCase(
        val expr: SqlNode,
        val whens: List<Pair<SqlNode, SqlNode>>,
        val otherwise: SqlNode? = null,
    ) : SqlNode

    /**
     * 函数调用，例如 `COUNT(col)`；[distinct] 会在参数前渲染 `DISTINCT`。
     *
     * A function call such as `COUNT(col)`; [distinct] renders `DISTINCT` before the arguments.
     */
    public data class Func(
        val name: String,
        val args: List<SqlNode>,
        val distinct: Boolean = false,
    ) : SqlNode

    /** 窗口函数：[func] 后接 `OVER (…)` 子句。 A window function: [func] followed by an `OVER (…)` clause. */
    public data class FuncOver(
        val func: Func,
        val window: WindowDef,
    ) : SqlNode

    /** `CAST([expr] AS [type])` 表达式。 A `CAST([expr] AS [type])` expression. */
    public data class Cast(val expr: SqlNode, val type: DataType) : SqlNode

    /** 为 [expr] 应用 [collation] 的 `COLLATE` 后缀。 A `COLLATE` postfix applying [collation] to [expr]. */
    public data class Collate(val expr: SqlNode, val collation: String) : SqlNode

    /** 用作值的括号子查询 `(SELECT …)`。 A parenthesised `(SELECT …)` used as a value. */
    public data class Subquery(val query: SelectStmt) : SqlNode

    /** `FROM` 中使用的 `(SELECT …) AS [alias]` 派生表。 A `(SELECT …) AS [alias]` derived table used in `FROM`. */
    public data class DerivedTable(val query: SelectStmt, val alias: String) : SqlNode

    /** 渲染为 `AS [alias]` 的表达式。 An expression rendered with `AS [alias]`. */
    public data class Aliased(val expr: SqlNode, val alias: String) : SqlNode

    /** `OVER (…)` 子句的内容：分区、排序与窗口帧。 The body of an `OVER (…)` clause: partitioning, ordering and frame. */
    public data class WindowDef(
        val partitionBy: List<SqlNode> = emptyList(),
        val orderBy: List<OrderByItem> = emptyList(),
        val frame: FrameClause? = null,
    ) : SqlNode

    /** 窗口帧声明。 A window frame specification. */
    public sealed interface FrameClause : SqlNode {

        /** 窗口帧的计量单位：行、值范围或同级组。 The unit a frame counts in: rows, value ranges or peer groups. */
        public enum class Unit { ROWS, RANGE, GROUPS }

        /** 以 [unit] 从 [start] 到 [end] 的窗口帧。 A `BETWEEN [start] AND [end]` frame counted in [unit]. */
        public data class Between(
            val unit: Unit,
            val start: Bound,
            val end: Bound? = null,
        ) : FrameClause
    }

    /** 窗口帧的一个边界。 One boundary of a window frame. */
    public sealed interface Bound : SqlNode {
        /** `<expr> PRECEDING` 边界。 A `<expr> PRECEDING` boundary. */
        public data class Preceding(val expr: SqlNode) : Bound
        /** `<expr> FOLLOWING` 边界。 A `<expr> FOLLOWING` boundary. */
        public data class Following(val expr: SqlNode) : Bound
        /** `CURRENT ROW` 边界。 The `CURRENT ROW` boundary. */
        public data object CurrentRow : Bound
        /** `UNBOUNDED PRECEDING` 边界。 The `UNBOUNDED PRECEDING` boundary. */
        public data object UnboundedPreceding : Bound
        /** `UNBOUNDED FOLLOWING` 边界。 The `UNBOUNDED FOLLOWING` boundary. */
        public data object UnboundedFollowing : Bound
    }

    /** 表示一条 `ORDER BY` 项。 Represents an `ORDER BY` item. */
    public data class OrderByItem(
        val expr: SqlNode,
        val direction: SortDirection = SortDirection.ASC,
        val nulls: NullsOrder? = null,
    ) : SqlNode

    /** `ORDER BY` 项的排序方向。 The direction an `ORDER BY` item sorts in. */
    public enum class SortDirection { ASC, DESC }

    /** `ORDER BY` 项中 `NULL` 值的位置。 Where an `ORDER BY` item places `NULL` values. */
    public enum class NullsOrder { FIRST, LAST }
}

/** `SqlNode.OrderByItem` 的顶层别名。 Top-level alias for [SqlNode.OrderByItem]. */
public typealias OrderByItem = SqlNode.OrderByItem
/** `SqlNode.SortDirection` 的顶层别名。 Top-level alias for [SqlNode.SortDirection]. */
public typealias SortDirection = SqlNode.SortDirection
/** `SqlNode.NullsOrder` 的顶层别名。 Top-level alias for [SqlNode.NullsOrder]. */
public typealias NullsOrder = SqlNode.NullsOrder
/** `SqlNode.FrameClause` 的顶层别名。 Top-level alias for [SqlNode.FrameClause]. */
public typealias FrameClause = SqlNode.FrameClause
/** `SqlNode.WindowDef` 的顶层别名。 Top-level alias for [SqlNode.WindowDef]. */
public typealias WindowDef = SqlNode.WindowDef
/** `SqlNode.LiteralT` 的顶层别名。 Top-level alias for [SqlNode.LiteralT]. */
public typealias LiteralT = SqlNode.LiteralT
