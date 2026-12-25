package com.zxhhyj.storm.sql

internal abstract class RenderEngine {

    internal abstract val dialect: Dialect

    internal enum class Precedence { OR, AND, CMP, PRIMARY }

    internal open fun render(node: SqlNode): SqlFragment = renderExpr(node, Precedence.OR)

    internal abstract fun renderExpr(node: SqlNode, parentPrecedence: Precedence): SqlFragment

    internal abstract fun render(stmt: Statement): SqlFragment

    internal abstract fun renderSelect(stmt: SelectStmt): SqlFragment

    internal abstract fun renderSelectInner(stmt: SelectStmt): SqlFragment

    internal abstract fun renderSelectStar(stmt: SelectStmt): SqlFragment

    internal abstract fun renderAggregate(stmt: SelectStmt, funcSql: String): SqlFragment

    internal abstract fun renderInsert(s: InsertStmt): SqlFragment

    internal abstract fun renderUpdate(s: UpdateStmt): SqlFragment

    internal abstract fun renderDelete(s: DeleteStmt): SqlFragment

    /**
     * 标识符加引号的方式遵循方言：默认为双引号，MySQL 上为反引号。经由该引擎渲染的
     * 一切都在此处加引号，因此引号风格不同的方言在每条语句中都能得到正确处理。
     *
     * Identifier quoting follows the dialect: double quotes by default, backticks on
     * MySQL. Everything rendered through this engine is quoted here, so a dialect
     * that quotes differently gets it right in every statement.
     */
    internal open fun quoteIdent(name: String): String = dialect.quoteIdentifier(name)


    internal abstract fun renderExprTo(node: SqlNode, parent: Precedence, out: SqlFragment.Builder)

    internal abstract fun renderStatementTo(stmt: Statement, out: SqlFragment.Builder)

    internal companion object {

        internal val Default: RenderEngine = SqliteRenderer()

        /**
         * [dialect] 的渲染器；SQLite 是其他所有方言的基准。
         *
         * Renderer for [dialect]; SQLite is the baseline every other dialect starts from.
         */
        internal fun of(dialect: Dialect): RenderEngine =
            if (dialect === SqliteDialect) Default else SqliteRenderer(dialect)
    }
}
