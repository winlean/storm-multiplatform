package com.zxhhyj.storm.sql

import com.zxhhyj.storm.sql.renderer.renderAggregateTo
import com.zxhhyj.storm.sql.renderer.renderDeleteTo
import com.zxhhyj.storm.sql.renderer.renderExprDispatchTo
import com.zxhhyj.storm.sql.renderer.renderInsertTo
import com.zxhhyj.storm.sql.renderer.renderSelectInnerTo
import com.zxhhyj.storm.sql.renderer.renderSelectTo
import com.zxhhyj.storm.sql.renderer.renderStatementDispatchTo
import com.zxhhyj.storm.sql.renderer.renderUpdateTo

internal open class SqliteRenderer(
    override val dialect: Dialect = SqliteDialect,
) : RenderEngine() {

    override fun render(node: SqlNode): SqlFragment = renderExpr(node, Precedence.OR)

    override fun renderExpr(node: SqlNode, parentPrecedence: Precedence): SqlFragment =
        SqlFragment.build { renderExprTo(node, parentPrecedence, this) }

    override fun render(stmt: Statement): SqlFragment =
        SqlFragment.build { renderStatementTo(stmt, this); append(';') }

    override fun renderSelect(stmt: SelectStmt): SqlFragment =
        SqlFragment.build { renderSelectTo(stmt, this); append(';') }

    override fun renderSelectInner(stmt: SelectStmt): SqlFragment =
        SqlFragment.build { renderSelectInnerTo(stmt, this) }

    override fun renderSelectStar(stmt: SelectStmt): SqlFragment {
        val stmt2 = stmt.copy(columns = listOf(SelectItem(SqlNode.Star)))
        return renderSelect(stmt2)
    }

    override fun renderAggregate(stmt: SelectStmt, funcSql: String): SqlFragment =
        SqlFragment.build { renderAggregateTo(stmt, funcSql, this); append(';') }

    override fun renderInsert(s: InsertStmt): SqlFragment =
        SqlFragment.build { renderInsertTo(s, this); append(';') }

    override fun renderUpdate(s: UpdateStmt): SqlFragment =
        SqlFragment.build { renderUpdateTo(s, this); append(';') }

    override fun renderDelete(s: DeleteStmt): SqlFragment =
        SqlFragment.build { renderDeleteTo(s, this); append(';') }

    override fun renderExprTo(node: SqlNode, parent: Precedence, out: SqlFragment.Builder) {
        renderExprDispatchTo(node, parent, out)
    }

    override fun renderStatementTo(stmt: Statement, out: SqlFragment.Builder) {
        renderStatementDispatchTo(stmt, out)
    }

    companion object Default : SqliteRenderer()
}
