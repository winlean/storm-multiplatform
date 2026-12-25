package com.zxhhyj.storm.sql

/** 把 SQL AST 节点转换成参数化片段的公共入口。 Public entry point for converting SQL AST nodes into parameterised fragments. */
public object Renderer {

    /** 渲染表达式时使用的运算符优先级层级。 Operator precedence levels used when rendering expressions. */
    public enum class Precedence { OR, AND, CMP, PRIMARY }

    init {

    }

    private fun Precedence.toEngine(): RenderEngine.Precedence = when (this) {
        Precedence.OR -> RenderEngine.Precedence.OR
        Precedence.AND -> RenderEngine.Precedence.AND
        Precedence.CMP -> RenderEngine.Precedence.CMP
        Precedence.PRIMARY -> RenderEngine.Precedence.PRIMARY
    }

    /** 把任意 [SqlNode] 渲染成片段。 Renders an arbitrary [SqlNode] into a SQL fragment. */
    public fun render(node: SqlNode): SqlFragment = render(SqliteDialect, node)

    /** 用 [dialect] 渲染任意 [SqlNode]。 Renders an arbitrary [SqlNode] using [dialect]. */
    public fun render(dialect: Dialect, node: SqlNode): SqlFragment =
        RenderEngine.of(dialect).render(node)

    /**
     * 按 [parentPrecedence] 渲染布尔表达式，据此决定是否加括号。
     *
     * Renders a boolean expression respecting [parentPrecedence] for parenthesis insertion.
     */
    public fun renderExpr(node: SqlNode, parentPrecedence: Precedence): SqlFragment =
        renderExpr(SqliteDialect, node, parentPrecedence)

    /** 用 [dialect] 渲染布尔表达式。 Renders a boolean expression using [dialect]. */
    public fun renderExpr(
        dialect: Dialect,
        node: SqlNode,
        parentPrecedence: Precedence,
    ): SqlFragment = RenderEngine.of(dialect).renderExpr(node, parentPrecedence.toEngine())

    /** 把完整的 [Statement] 渲染成片段。 Renders a full [Statement] into a SQL fragment. */
    public fun render(stmt: Statement): SqlFragment = render(SqliteDialect, stmt)

    /** 用 [dialect] 渲染完整的 [Statement]。 Renders a full [Statement] using [dialect]. */
    public fun render(dialect: Dialect, stmt: Statement): SqlFragment =
        RenderEngine.of(dialect).render(stmt)

    /** 把 `SELECT` 语句渲染成片段。 Renders a `SELECT` statement into a SQL fragment. */
    public fun renderSelect(stmt: SelectStmt): SqlFragment = renderSelect(SqliteDialect, stmt)

    /** 用 [dialect] 渲染 `SELECT` 语句。 Renders a `SELECT` statement using [dialect]. */
    public fun renderSelect(dialect: Dialect, stmt: SelectStmt): SqlFragment =
        RenderEngine.of(dialect).renderSelect(stmt)

    /**
     * 渲染 `SELECT` 的内部投影（不含外层的 `SELECT ...` 包裹）。
     *
     * Renders the inner projection of a `SELECT` (without the outer `SELECT ...` wrapper).
     */
    public fun renderSelectInner(stmt: SelectStmt): SqlFragment =
        renderSelectInner(SqliteDialect, stmt)

    /** 用 [dialect] 渲染 `SELECT` 的内部投影。 Renders the inner projection of a `SELECT` using [dialect]. */
    public fun renderSelectInner(dialect: Dialect, stmt: SelectStmt): SqlFragment =
        RenderEngine.of(dialect).renderSelectInner(stmt)

    /** 渲染该语句的 `SELECT *` 投影。 Renders a `SELECT *` projection of the statement. */
    public fun renderSelectStar(stmt: SelectStmt): SqlFragment =
        renderSelectStar(SqliteDialect, stmt)

    /** 用 [dialect] 渲染 `SELECT *` 投影。 Renders a `SELECT *` projection using [dialect]. */
    public fun renderSelectStar(dialect: Dialect, stmt: SelectStmt): SqlFragment =
        RenderEngine.of(dialect).renderSelectStar(stmt)

    /**
     * 渲染包裹 [stmt] 的聚合查询（例如 `SELECT COUNT(*)`）。
     *
     * Renders an aggregate query (e.g. `SELECT COUNT(*)`) wrapping [stmt].
     */
    public fun renderAggregate(stmt: SelectStmt, funcSql: String): SqlFragment =
        renderAggregate(SqliteDialect, stmt, funcSql)

    /** 用 [dialect] 渲染聚合查询。 Renders an aggregate query using [dialect]. */
    public fun renderAggregate(dialect: Dialect, stmt: SelectStmt, funcSql: String): SqlFragment =
        RenderEngine.of(dialect).renderAggregate(stmt, funcSql)

    /** 把 `INSERT` 语句渲染成片段。 Renders an `INSERT` statement into a SQL fragment. */
    public fun renderInsert(s: InsertStmt): SqlFragment = renderInsert(SqliteDialect, s)

    /** 用 [dialect] 渲染 `INSERT`。 Renders an `INSERT` using [dialect]. */
    public fun renderInsert(dialect: Dialect, s: InsertStmt): SqlFragment =
        RenderEngine.of(dialect).renderInsert(s)

    /** 把 `UPDATE` 语句渲染成片段。 Renders an `UPDATE` statement into a SQL fragment. */
    public fun renderUpdate(s: UpdateStmt): SqlFragment = renderUpdate(SqliteDialect, s)

    /** 用 [dialect] 渲染 `UPDATE`。 Renders an `UPDATE` using [dialect]. */
    public fun renderUpdate(dialect: Dialect, s: UpdateStmt): SqlFragment =
        RenderEngine.of(dialect).renderUpdate(s)

    /** 把 `DELETE` 语句渲染成片段。 Renders a `DELETE` statement into a SQL fragment. */
    public fun renderDelete(s: DeleteStmt): SqlFragment = renderDelete(SqliteDialect, s)

    /** 用 [dialect] 渲染 `DELETE`。 Renders a `DELETE` using [dialect]. */
    public fun renderDelete(dialect: Dialect, s: DeleteStmt): SqlFragment =
        RenderEngine.of(dialect).renderDelete(s)

    internal fun renderExprTo(
        node: SqlNode,
        parent: Precedence,
        out: SqlFragment.Builder,
    ) {
        RenderEngine.Default.renderExprTo(node, parent.toEngine(), out)
    }

    internal fun renderStatementTo(stmt: Statement, out: SqlFragment.Builder) {
        RenderEngine.Default.renderStatementTo(stmt, out)
    }
}
