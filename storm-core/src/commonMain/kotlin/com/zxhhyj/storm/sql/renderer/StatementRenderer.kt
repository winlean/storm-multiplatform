package com.zxhhyj.storm.sql.renderer

import com.zxhhyj.storm.sql.Cte
import com.zxhhyj.storm.sql.FromClause
import com.zxhhyj.storm.sql.JoinClause
import com.zxhhyj.storm.sql.JoinKind
import com.zxhhyj.storm.sql.OnConflictClause
import com.zxhhyj.storm.sql.RenderEngine
import com.zxhhyj.storm.sql.SelectItem
import com.zxhhyj.storm.sql.SelectStmt
import com.zxhhyj.storm.sql.SetOp
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteRenderer
import com.zxhhyj.storm.sql.Statement

internal fun SqliteRenderer.renderStatementDispatchTo(stmt: Statement, out: SqlFragment.Builder) {
    when (stmt) {
        is Statement.SelectStmt -> renderSelectTo(stmt, out)
        is Statement.InsertStmt -> renderInsertTo(stmt, out)
        is Statement.UpdateStmt -> renderUpdateTo(stmt, out)
        is Statement.DeleteStmt -> renderDeleteTo(stmt, out)
        is Statement.Cte -> error("Cte is rendered inline by SelectStmt.withClauses or UpdateStmt/DeleteStmt.with")
        is Statement.CreateTableStmt -> renderCreateTableTo(stmt, out)
        is Statement.DropTableStmt -> {
            out.append("DROP TABLE ")
            if (stmt.ifExists) out.append("IF EXISTS ")
            out.append(quoteIdent(stmt.name))
        }

        is Statement.CreateIndexStmt -> renderCreateIndexTo(stmt, out)
        is Statement.DropIndexStmt -> out.append(dialect.dropIndexSql(stmt.name, stmt.ifExists))

        is Statement.CreateViewStmt -> renderCreateViewTo(stmt, out)
        is Statement.DropViewStmt -> {
            out.append("DROP VIEW ")
            if (stmt.ifExists) out.append("IF EXISTS ")
            out.append(quoteIdent(stmt.name))
        }

        is Statement.CreateTriggerStmt -> renderCreateTriggerTo(stmt, out)
        is Statement.DropTriggerStmt -> {
            out.append("DROP TRIGGER ")
            if (stmt.ifExists) out.append("IF EXISTS ")
            out.append(quoteIdent(stmt.name))
        }

        is Statement.CreateVirtualTableStmt -> renderCreateVirtualTableTo(stmt, out)
        is Statement.AttachStmt -> {
            out.append("ATTACH DATABASE ")
            renderExprTo(stmt.database, RenderEngine.Precedence.OR, out)
            out.append(" AS ").append(quoteIdent(stmt.name))
        }

        is Statement.DetachStmt -> out.append("DETACH DATABASE ").append(quoteIdent(stmt.name))
        is Statement.PragmaStmt -> renderPragmaTo(stmt, out)
        is Statement.ExplainStmt -> {
            out.append("EXPLAIN")
            out.append(if (stmt.queryPlan) " QUERY PLAN " else " ")
            renderStatementTo(stmt.inner, out)
        }

        is Statement.VacuumStmt -> renderVacuumTo(stmt, out)
        is Statement.ReindexStmt -> {
            out.append("REINDEX")
            if (stmt.target != null) out.append(' ').append(quoteIdent(stmt.target))
        }

        is Statement.AnalyzeStmt -> {
            out.append("ANALYZE")
            if (stmt.target != null) out.append(' ').append(quoteIdent(stmt.target))
        }

        is Statement.SavepointStmt -> {
            if (stmt.release) out.append("RELEASE ") else out.append("SAVEPOINT ")
            out.append(quoteIdent(stmt.name))
        }

        is Statement.ReleaseSavepointStmt -> out.append("RELEASE ").append(quoteIdent(stmt.name))
        is Statement.RollbackStmt -> {
            out.append("ROLLBACK")
            if (stmt.toSavepoint != null) out.append(" TO SAVEPOINT ")
                .append(quoteIdent(stmt.toSavepoint))
        }

        is Statement.BeginStmt -> out.append("BEGIN ").append(stmt.mode.name).append(" TRANSACTION")
        is Statement.CommitStmt -> out.append(if (stmt.end) "END TRANSACTION" else "COMMIT TRANSACTION")
        is Statement.AlterTableStmt -> renderAlterTableTo(stmt, out)
    }
}

internal fun SqliteRenderer.renderSelectTo(stmt: SelectStmt, out: SqlFragment.Builder) {
    renderWithTo(stmt.withClauses, out)
    val compound = stmt.compound
    if (compound == null) {
        renderSelectInnerTo(stmt, out)
    } else {
        check(stmt.forUpdate == null) { "FOR UPDATE is not supported on compound queries." }
        if (compound.op != SetOp.UNION || !compound.all) {
            requireExactDecimalOperation(compound.op.name, stmt.setProjectionExpressions())
        }
        renderSelectInnerTo(stmt.copy(orderBy = emptyList(), limit = null, offset = null), out)
        out.append(' ').append(compound.op.name)
        if (compound.all) out.append(" ALL")
        out.append(' ')
        val right = compound.select
        if (right.compound != null || right.withClauses.isNotEmpty() || right.orderBy.isNotEmpty() ||
            right.limit != null || right.offset != null || right.forUpdate != null
        ) {
            out.append("SELECT * FROM (")
            renderSelectTo(right, out)
            out.append(") AS ").append(quoteIdent("storm_compound_rhs"))
        } else {
            renderSelectTo(right, out)
        }
        if (stmt.orderBy.isNotEmpty()) {
            out.append(" ORDER BY ")
            renderOrderByListTo(stmt.orderBy.map { it.copy(expr = compoundOrderExpr(stmt, it.expr)) }, ", ", out)
        }
        renderPagingTo(stmt, out)
    }
}

private fun SelectStmt.setProjectionExpressions(): List<SqlNode> =
    columns.map { it.expr } + compound?.select?.setProjectionExpressions().orEmpty()

internal fun SqliteRenderer.renderSelectInnerTo(stmt: SelectStmt, out: SqlFragment.Builder) {
    if (stmt.distinct) requireExactDecimalOperation("DISTINCT", stmt.columns.map { it.expr })
    requireExactDecimalOperation("GROUP BY", stmt.groupBy)
    out.append("SELECT")
    if (stmt.distinct) out.append(" DISTINCT")
    if (stmt.columns.isEmpty()) {
        out.append(" *")
    } else {
        out.append(' ')
        renderSelectItemListTo(stmt.columns, ", ", out)
    }
    if (stmt.from != null) {
        out.append(" FROM ")
        renderFromTo(stmt.from, out)
    }
    if (stmt.where != null) {
        out.append(" WHERE ")
        renderExprTo(stmt.where, RenderEngine.Precedence.OR, out)
    }
    if (stmt.groupBy.isNotEmpty()) {
        out.append(" GROUP BY ")
        out.appendAll(stmt.groupBy, ", ", engine = this)
    }
    if (stmt.having != null) {
        out.append(" HAVING ")
        renderExprTo(stmt.having, RenderEngine.Precedence.OR, out)
    }
    if (stmt.orderBy.isNotEmpty()) {
        requireExactOrderByProjection(stmt)
        out.append(" ORDER BY ")
        renderOrderByListTo(stmt.orderBy, ", ", out)
    }
    renderPagingTo(stmt, out)
    stmt.forUpdate?.let { renderForUpdateTo(it, out) }
}

private fun SqliteRenderer.renderPagingTo(stmt: SelectStmt, out: SqlFragment.Builder) {
    if (stmt.limit != null) {
        out.append(" LIMIT ")
        renderExprTo(stmt.limit, RenderEngine.Precedence.PRIMARY, out)
    } else if (stmt.offset != null) {
        dialect.offsetOnlyLimitLiteral?.let { out.append(" LIMIT ").append(it) }
    }
    if (stmt.offset != null) {
        out.append(" OFFSET ")
        renderExprTo(stmt.offset, RenderEngine.Precedence.PRIMARY, out)
    }
}

private fun SelectItem.unaliasedExpr(): SqlNode = (expr as? SqlNode.Aliased)?.expr ?: expr

private fun SelectItem.outputLabel(): String? = alias ?: when (val node = expr) {
    is SqlNode.Aliased -> node.alias
    is SqlNode.Ident -> node.name
    is SqlNode.QualifiedIdent -> node.parts.last()
    else -> null
}

private fun SqliteRenderer.requireExactOrderByProjection(stmt: SelectStmt) {
    for (item in stmt.orderBy) {
        val projection = when (val expr = item.expr) {
            is SqlNode.LiteralT.Integer -> if (expr.value in 1L..stmt.columns.size.toLong()) {
                listOf(stmt.columns[expr.value.toInt() - 1].expr)
            } else emptyList()
            is SqlNode.Ident -> stmt.columns.filter {
                it.outputLabel()?.equals(expr.name, ignoreCase = !dialect.quotedLabelsAreCaseSensitive) == true
            }.map { it.expr }
            else -> emptyList()
        }
        requireExactDecimalOperation("ORDER BY", projection)
    }
}

private fun SqliteRenderer.compoundOrderExpr(stmt: SelectStmt, expr: SqlNode): SqlNode {
    requireExactDecimalOperation("ORDER BY", listOf(expr))
    val columns = stmt.columns
    if (expr is SqlNode.LiteralT.Integer) {
        check(expr.value > 0 && (columns.isEmpty() || expr.value <= columns.size.toLong())) {
            "Compound ORDER BY position is outside the result projection."
        }
        if (columns.isNotEmpty()) requireExactDecimalOperation("ORDER BY", listOf(columns[expr.value.toInt() - 1].expr))
        return expr
    }
    val exact = columns.indices.filter { columns[it].unaliasedExpr() == expr }
    val label = when (expr) {
        is SqlNode.Ident -> expr.name
        is SqlNode.QualifiedIdent -> expr.parts.last()
        else -> null
    }
    if (columns.isEmpty() && label != null) return SqlNode.Ident(label)
    val matches = if (exact.isNotEmpty()) exact else columns.indices.filter { index ->
        val candidate = columns[index].outputLabel()
        label != null && candidate?.equals(label, ignoreCase = !dialect.quotedLabelsAreCaseSensitive) == true
    }
    val index = checkNotNull(matches.singleOrNull()) {
        "Compound ORDER BY must identify one projected output column or its position."
    }
    requireExactDecimalOperation("ORDER BY", listOf(columns[index].expr))
    return SqlNode.LiteralT.Integer(index.toLong() + 1)
}

private fun SqliteRenderer.renderForUpdateTo(
    clause: Statement.ForUpdateClause,
    out: SqlFragment.Builder,
) {
    check(dialect.supports(SqlFeature.SelectForUpdate)) {
        "Dialect '${dialect.name}' does not support SELECT … FOR UPDATE."
    }
    out.append(" FOR UPDATE")
    if (clause.columns.isNotEmpty()) {
        out.append(" OF ")
        out.appendAll(clause.columns, ", ", engine = this)
    }
    when {
        clause.nowait -> out.append(" NOWAIT")
        clause.skipLocked -> out.append(" SKIP LOCKED")
    }
}

internal fun SqliteRenderer.renderAggregateTo(
    stmt: SelectStmt,
    funcSql: String,
    out: SqlFragment.Builder
) {
    out.append("SELECT ").append(funcSql).append(" FROM (")
    renderSelectTo(stmt.copy(forUpdate = null), out)
    out.append(") AS ").append(quoteIdent("storm_aggregate_rows"))
}

internal fun SqliteRenderer.renderWithTo(with: List<Cte>, out: SqlFragment.Builder) {
    if (with.isEmpty()) return
    out.append("WITH ")
    if (with.any { it.recursive }) out.append("RECURSIVE ")
    for ((i, cte) in with.withIndex()) {
        if (i > 0) out.append(", ")
        out.append(quoteIdent(cte.name))
        if (cte.columns.isNotEmpty()) {
            out.append('(')
            for ((j, col) in cte.columns.withIndex()) {
                if (j > 0) out.append(", ")
                out.append(quoteIdent(col))
            }
            out.append(')')
        }
        out.append(" AS ")
        cte.materialised?.let { out.append(it.name.replace('_', ' ')).append(' ') }
        out.append('(')
        renderSelectTo(cte.stmt, out)
        out.append(')')
    }
    out.append(' ')
}

internal fun SqliteRenderer.renderInsertTo(s: Statement.InsertStmt, out: SqlFragment.Builder) {
    out.append("INSERT")
    if (s.conflictResolution != null) out.append(" OR ").append(s.conflictResolution.name)
    out.append(" INTO ")
    renderExprTo(s.table, RenderEngine.Precedence.OR, out)
    if (s.columns.isNotEmpty()) {
        out.append(" (")
        out.appendAll(s.columns, ", ", engine = this)
        out.append(')')
    }
    when (val src = s.source) {
        Statement.InsertSource.Empty -> {}
        Statement.InsertSource.DefaultValues -> out.append(' ').append(dialect.insertDefaultValuesClause)
        is Statement.InsertSource.Select -> {
            out.append(' ')
            renderSelectTo(src.select, out)
        }

        is Statement.InsertSource.Values -> {
            out.append(" VALUES ")
            for ((i, row) in src.rows.withIndex()) {
                if (i > 0) out.append(", ")
                out.append('(')
                out.appendAll(row, ", ", engine = this)
                out.append(')')
            }
        }
    }
    if (s.onConflict != null) {
        out.append(' ')
        renderOnConflictTo(s.onConflict, out)
    }
    if (!s.returning.isNullOrEmpty()) {
        out.append(" RETURNING ")
        out.appendAll(s.returning, ", ", engine = this)
    }
}

internal fun SqliteRenderer.renderUpdateTo(s: Statement.UpdateStmt, out: SqlFragment.Builder) {
    renderWithTo(s.with, out)
    out.append("UPDATE ")
    renderExprTo(s.table, RenderEngine.Precedence.OR, out)
    out.append(" SET ")
    renderSetListTo(s.sets, out)
    if (s.from.isNotEmpty()) {
        out.append(" FROM ")
        joinTo(s.from, ", ", out) { renderJoinTo(it, out) }
    }
    if (s.where != null) {
        out.append(" WHERE ")
        renderExprTo(s.where, RenderEngine.Precedence.OR, out)
    }
    if (s.orderBy.isNotEmpty()) {
        out.append(" ORDER BY ")
        renderOrderByListTo(s.orderBy, ", ", out)
    }
    if (s.limit != null) {
        out.append(" LIMIT ")
        renderExprTo(s.limit, RenderEngine.Precedence.PRIMARY, out)
    }
    if (!s.returning.isNullOrEmpty()) {
        out.append(" RETURNING ")
        out.appendAll(s.returning, ", ", engine = this)
    }
}

internal fun SqliteRenderer.renderDeleteTo(s: Statement.DeleteStmt, out: SqlFragment.Builder) {
    renderWithTo(s.with, out)
    out.append("DELETE FROM ")
    renderExprTo(s.table, RenderEngine.Precedence.OR, out)
    if (s.using.isNotEmpty()) {
        out.append(" USING ")
        joinTo(s.using, ", ", out) { renderJoinTo(it, out) }
    }
    if (s.where != null) {
        out.append(" WHERE ")
        renderExprTo(s.where, RenderEngine.Precedence.OR, out)
    }
    if (s.orderBy.isNotEmpty()) {
        out.append(" ORDER BY ")
        renderOrderByListTo(s.orderBy, ", ", out)
    }
    if (s.limit != null) {
        out.append(" LIMIT ")
        renderExprTo(s.limit, RenderEngine.Precedence.PRIMARY, out)
    }
    if (!s.returning.isNullOrEmpty()) {
        out.append(" RETURNING ")
        out.appendAll(s.returning, ", ", engine = this)
    }
}

internal fun SqliteRenderer.renderSetListTo(
    sets: List<Pair<SqlNode, SqlNode>>,
    out: SqlFragment.Builder,
) {
    joinTo(sets, ", ", out) { (c, v) ->
        renderExprTo(c, RenderEngine.Precedence.OR, out)
        out.append(" = ")
        renderExprTo(v, RenderEngine.Precedence.OR, out)
    }
}

private fun SqliteRenderer.renderOnConflictTo(o: OnConflictClause, out: SqlFragment.Builder) {
    if (dialect.supports(SqlFeature.UpsertOnDuplicateKey)) {
        renderOnDuplicateKeyTo(o, out)
        return
    }
    out.append("ON CONFLICT")
    if (o.target.isNotEmpty()) {
        out.append(" (")
        out.appendAll(o.target, ", ", engine = this)
        out.append(')')
    }
    out.append(' ')
    when (o) {
        is OnConflictClause.DoNothing -> out.append("DO NOTHING")
        is OnConflictClause.DoUpdate -> renderOnConflictDoUpdateTo(o, out)
    }
}

/**
 * MySQL 没有冲突目标：任何唯一键都会触发更新，插入的行可通过
 * `VALUES(column)` 访问。
 *
 * MySQL has no conflict target: any unique key triggers the update, and the inserted
 * row is reachable through `VALUES(column)`.
 */
private fun SqliteRenderer.renderOnDuplicateKeyTo(
    o: OnConflictClause,
    out: SqlFragment.Builder,
) {
    check(o is OnConflictClause.DoUpdate) {
        "MySQL-style upserts require DO UPDATE; DO NOTHING has no equivalent."
    }
    out.append("ON DUPLICATE KEY UPDATE ")
    joinTo(o.sets, ", ", out) { (column, value) ->
        renderExprTo(column, RenderEngine.Precedence.OR, out)
        out.append(" = ")
        renderExprTo(value, RenderEngine.Precedence.OR, out)
    }
}

private fun SqliteRenderer.renderOnConflictDoUpdateTo(
    action: OnConflictClause.DoUpdate,
    out: SqlFragment.Builder,
) {
    out.append("DO UPDATE SET ")
    renderSetListTo(action.sets, out)
    if (action.where != null) {
        out.append(" WHERE ")
        renderExprTo(action.where, RenderEngine.Precedence.OR, out)
    }
}

private fun SqliteRenderer.renderFromTo(f: FromClause, out: SqlFragment.Builder) {
    if (f.lateral) out.append("LATERAL ")
    renderExprTo(f.table, RenderEngine.Precedence.OR, out)
    if (f.tableAlias != null) out.append(" AS ").append(quoteIdent(f.tableAlias))
    for (j in f.joins) {
        out.append(' ')
        renderJoinTo(j, out)
    }
}

private fun SqliteRenderer.renderJoinTo(j: JoinClause, out: SqlFragment.Builder) {
    val kind = when (j.kind) {
        JoinKind.INNER -> "INNER JOIN"
        JoinKind.LEFT -> "LEFT JOIN"
        JoinKind.RIGHT -> "RIGHT JOIN"
        JoinKind.FULL -> "FULL JOIN"
        JoinKind.CROSS -> "CROSS JOIN"
        JoinKind.NATURAL_INNER -> "NATURAL JOIN"
        JoinKind.NATURAL_LEFT -> "NATURAL LEFT JOIN"
        JoinKind.NATURAL_RIGHT -> "NATURAL RIGHT JOIN"
    }
    out.append(kind)
    if (j.lateral) out.append(" LATERAL")
    out.append(' ')
    renderExprTo(j.table, RenderEngine.Precedence.OR, out)
    if (j.tableAlias != null) out.append(" AS ").append(quoteIdent(j.tableAlias))
    if (j.using.isNotEmpty()) {
        out.append(" USING (")
        out.appendAll(j.using, ", ", engine = this)
        out.append(')')
    }
    if (j.on != null) {
        out.append(" ON ")
        renderExprTo(j.on, RenderEngine.Precedence.OR, out)
    }
}

private fun SqliteRenderer.renderSelectItemListTo(
    items: List<SelectItem>,
    sep: String,
    out: SqlFragment.Builder,
) {
    joinTo(items, sep, out) { item ->
        renderExprTo(item.expr, RenderEngine.Precedence.OR, out)
        if (item.alias != null) out.append(" AS ").append(quoteIdent(item.alias))
    }
}

private fun SqliteRenderer.renderPragmaTo(stmt: Statement.PragmaStmt, out: SqlFragment.Builder) {
    out.append("PRAGMA ").append(quoteIdent(stmt.name))
    if (stmt.value != null) {
        if (stmt.asCall) {
            out.append('(')
            renderExprTo(stmt.value, RenderEngine.Precedence.OR, out)
            out.append(')')
        } else {
            out.append(" = ")
            renderExprTo(stmt.value, RenderEngine.Precedence.OR, out)
        }
    }
}

private fun SqliteRenderer.renderVacuumTo(stmt: Statement.VacuumStmt, out: SqlFragment.Builder) {
    out.append("VACUUM")
    if (stmt.schema != null) out.append(' ').append(quoteIdent(stmt.schema))
    if (stmt.intoFile != null) {
        out.append(" INTO ")
        renderExprTo(stmt.intoFile, RenderEngine.Precedence.OR, out)
    }
}
