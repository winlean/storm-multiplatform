package com.zxhhyj.storm.sql.renderer

import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.RenderEngine
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteRenderer

internal fun SqliteRenderer.renderExprDispatchTo(
    node: SqlNode,
    parent: RenderEngine.Precedence,
    out: SqlFragment.Builder,
) {
    when (node) {
        is SqlNode.Ident -> out.append(quoteIdent(node.name))
        is SqlNode.QualifiedIdent -> renderQualifiedIdentTo(node, out)
        is SqlNode.Star -> out.append('*')
        is SqlNode.Param -> renderParamTo(node, out)
        is SqlNode.LiteralT.Null -> out.append("NULL")
        is SqlNode.LiteralT.Text -> out.append('\'').append(node.value.replace("'", "''"))
            .append('\'')

        is SqlNode.LiteralT.Integer -> out.append(node.value.toString())
        is SqlNode.LiteralT.Real -> out.append(node.value.toString())
        is SqlNode.LiteralT.Blob -> renderBlobTo(node, out)
        is SqlNode.And -> renderBinaryTo(
            out,
            node.left,
            "AND",
            node.right,
            RenderEngine.Precedence.AND,
            parent
        )

        is SqlNode.Or -> renderBinaryTo(
            out,
            node.left,
            "OR",
            node.right,
            RenderEngine.Precedence.OR,
            parent
        )

        is SqlNode.Not -> {
            out.append("NOT (")
            renderExprTo(node.operand, RenderEngine.Precedence.OR, out)
            out.append(')')
        }

        is SqlNode.Cmp -> {
            requireExactDecimalOperation("comparison", listOf(node.left, node.right))
            val rewritten = if (node.op == "IS" || node.op == "IS NOT") {
                dialect.nullSafeComparison(node.left, node.right, negated = node.op == "IS NOT")
            } else null
            if (rewritten != null && rewritten != node) {
                renderExprTo(rewritten, parent, out)
            } else {
                renderBinaryTo(out, node.left, cmpOp(node.op), node.right, RenderEngine.Precedence.CMP, parent)
            }
        }

        is SqlNode.IsNull -> {
            renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
            out.append(if (node.negated) " IS NOT NULL" else " IS NULL")
        }

        is SqlNode.IsTruthy -> renderIsTruthyTo(node, out)
        is SqlNode.InList -> renderInListTo(node, out)
        is SqlNode.InSubquery -> renderInSubqueryTo(node, out)
        is SqlNode.Exists -> renderExistsTo(node, out)
        is SqlNode.Like -> renderLikeTo(node, out)
        is SqlNode.Glob -> renderMatchTo(node, "GLOB", out)
        is SqlNode.Regexp -> renderMatchTo(node, "REGEXP", out)
        is SqlNode.Match -> renderMatchTo(node, "MATCH", out)
        is SqlNode.Between -> renderBetweenTo(node, out)
        is SqlNode.Case -> renderCaseTo(node, out)
        is SqlNode.SimpleCase -> renderSimpleCaseTo(node, out)
        is SqlNode.Func -> renderFuncTo(node, out)
        is SqlNode.FuncOver -> renderFuncOverTo(node, out)
        is SqlNode.Cast -> renderCastTo(node, out)
        is SqlNode.Collate -> renderCollateTo(node, out)
        is SqlNode.Subquery -> renderSubqueryTo(node, out)
        is SqlNode.DerivedTable -> renderDerivedTableTo(node, out)
        is SqlNode.Aliased -> renderAliasedTo(node, out)
        is SqlNode.WindowDef -> renderWindowTo(node, out)
        is SqlNode.FrameClause.Between -> renderFrameTo(node, out)
        is SqlNode.Bound -> renderFrameBoundTo(node, out)
        is SqlNode.OrderByItem -> renderOrderByItemTo(node, out)
    }
}

internal fun SqlNode.hasDecimalValue(): Boolean = when (this) {
    is SqlNode.Ident -> dataType == DataType.DECIMAL
    is SqlNode.QualifiedIdent -> dataType == DataType.DECIMAL
    is SqlNode.Param -> dataType == DataType.DECIMAL || value is Decimal
    is SqlNode.Cast -> type == DataType.DECIMAL
    is SqlNode.Aliased -> expr.hasDecimalValue()
    is SqlNode.Collate -> expr.hasDecimalValue()
    is SqlNode.Case -> whens.any { it.second.hasDecimalValue() } || otherwise?.hasDecimalValue() == true
    is SqlNode.SimpleCase -> whens.any { it.second.hasDecimalValue() } || otherwise?.hasDecimalValue() == true
    is SqlNode.Func -> name.uppercase() in decimalResultFunctions && args.any { it.hasDecimalValue() }
    is SqlNode.FuncOver -> func.hasDecimalValue()
    is SqlNode.Subquery -> query.columns.singleOrNull()?.expr?.hasDecimalValue() == true
    else -> false
}

private val decimalResultFunctions = setOf(
    "COALESCE", "NULLIF", "IIF", "IF", "SUM", "AVG", "MIN", "MAX", "TOTAL", "ABS", "ROUND",
    "LAG", "LEAD", "FIRST_VALUE", "LAST_VALUE", "NTH_VALUE",
)

private val decimalComparisonFunctions = setOf("SUM", "AVG", "MIN", "MAX", "TOTAL", "ABS", "ROUND", "NULLIF")

internal fun SqliteRenderer.requireExactDecimalOperation(operation: String, expressions: Iterable<SqlNode>) {
    if (dialect.decimalParameterCastType() == null && expressions.any { it.hasDecimalValue() }) {
        throw UnsupportedOperationException(
            "Dialect '${dialect.name}' does not support exact Decimal $operation; Decimal TEXT storage only preserves values for round trips."
        )
    }
}

private fun SqliteRenderer.decimalCastType(): String =
    dialect.decimalParameterCastType() ?: dialect.columnType(DataType.DECIMAL)

private fun SqliteRenderer.renderParamTo(node: SqlNode.Param, out: SqlFragment.Builder) {
    if (node.hasDecimalValue()) {
        out.append("CAST(").appendParam(node.value).append(" AS ").append(decimalCastType()).append(')')
    } else {
        out.appendParam(node.value)
    }
}

private fun SqliteRenderer.renderQualifiedIdentTo(
    node: SqlNode.QualifiedIdent,
    out: SqlFragment.Builder
) {
    for ((i, part) in node.parts.withIndex()) {
        if (i > 0) out.append('.')
        out.append(quoteIdent(part))
    }
}

private fun SqliteRenderer.renderBlobTo(node: SqlNode.LiteralT.Blob, out: SqlFragment.Builder) {
    out.append("X'")
    for (b in node.value) {
        val n = b.toInt() and 0xFF
        out.append(HEX[n ushr 4]).append(HEX[n and 0xF])
    }
    out.append('\'')
}

private fun SqliteRenderer.renderIsTruthyTo(node: SqlNode.IsTruthy, out: SqlFragment.Builder) {
    renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
    val keyword = when {
        node.unknown -> "UNKNOWN"
        node.truthy -> "TRUE"
        else -> "FALSE"
    }
    out.append(" IS ")
    if (node.negated) out.append("NOT ")
    out.append(keyword)
}

private fun SqliteRenderer.renderInListTo(node: SqlNode.InList, out: SqlFragment.Builder) {
    requireExactDecimalOperation("IN comparison", listOf(node.expr) + node.values)
    renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
    out.append(if (node.negated) " NOT IN (" else " IN (")
    out.appendAll(node.values, ", ", engine = this)
    out.append(')')
}

private fun SqliteRenderer.renderInSubqueryTo(node: SqlNode.InSubquery, out: SqlFragment.Builder) {
    requireExactDecimalOperation("IN comparison", listOf(node.expr) + node.query.columns.map { it.expr })
    renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
    out.append(if (node.negated) " NOT IN (" else " IN (")
    renderSelectTo(node.query, out)
    out.append(')')
}

private fun SqliteRenderer.renderExistsTo(node: SqlNode.Exists, out: SqlFragment.Builder) {
    out.append(if (node.negated) "NOT EXISTS (" else "EXISTS (")
    renderSelectTo(node.query, out)
    out.append(')')
}

private fun SqliteRenderer.renderLikeTo(node: SqlNode.Like, out: SqlFragment.Builder) {
    renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
    out.append(if (node.negated) " NOT LIKE " else " LIKE ")
    renderExprTo(node.pattern, RenderEngine.Precedence.PRIMARY, out)
    if (node.escape != null) {
        out.append(" ESCAPE ")
        renderExprTo(node.escape, RenderEngine.Precedence.PRIMARY, out)
    }
}

private fun SqliteRenderer.renderMatchTo(node: SqlNode, op: String, out: SqlFragment.Builder) {
    val (expr, pattern, negated) = when (node) {
        is SqlNode.Glob -> Triple(node.expr, node.pattern, node.negated)
        is SqlNode.Regexp -> Triple(node.expr, node.pattern, node.negated)
        is SqlNode.Match -> Triple(node.expr, node.pattern, node.negated)
        else -> error("unexpected node: $node")
    }
    renderExprTo(expr, RenderEngine.Precedence.CMP, out)
    out.append(if (negated) " NOT $op " else " $op ")
    renderExprTo(pattern, RenderEngine.Precedence.PRIMARY, out)
}

private fun SqliteRenderer.renderBetweenTo(node: SqlNode.Between, out: SqlFragment.Builder) {
    requireExactDecimalOperation("BETWEEN comparison", listOf(node.expr, node.low, node.high))
    renderExprTo(node.expr, RenderEngine.Precedence.CMP, out)
    out.append(if (node.negated) " NOT BETWEEN " else " BETWEEN ")
    renderExprTo(node.low, RenderEngine.Precedence.CMP, out)
    out.append(" AND ")
    renderExprTo(node.high, RenderEngine.Precedence.CMP, out)
}

private fun SqliteRenderer.renderCaseTo(node: SqlNode.Case, out: SqlFragment.Builder) {
    out.append("CASE")
    for ((c, t) in node.whens) {
        out.append(" WHEN ")
        renderExprTo(c, RenderEngine.Precedence.OR, out)
        out.append(" THEN ")
        renderExprTo(t, RenderEngine.Precedence.OR, out)
    }
    if (node.otherwise != null) {
        out.append(" ELSE ")
        renderExprTo(node.otherwise, RenderEngine.Precedence.OR, out)
    }
    out.append(" END")
}

private fun SqliteRenderer.renderSimpleCaseTo(node: SqlNode.SimpleCase, out: SqlFragment.Builder) {
    requireExactDecimalOperation("CASE comparison", listOf(node.expr) + node.whens.map { it.first })
    out.append("CASE ")
    renderExprTo(node.expr, RenderEngine.Precedence.OR, out)
    for ((v, t) in node.whens) {
        out.append(" WHEN ")
        renderExprTo(v, RenderEngine.Precedence.OR, out)
        out.append(" THEN ")
        renderExprTo(t, RenderEngine.Precedence.OR, out)
    }
    if (node.otherwise != null) {
        out.append(" ELSE ")
        renderExprTo(node.otherwise, RenderEngine.Precedence.OR, out)
    }
    out.append(" END")
}

private fun SqliteRenderer.renderFuncTo(node: SqlNode.Func, out: SqlFragment.Builder) {
    if (node.distinct || node.name.uppercase() in decimalComparisonFunctions) {
        requireExactDecimalOperation(node.name.uppercase(), node.args)
    }
    // 函数写法不同的方言在这里替换节点，从而让 DSL（`iif`、聚合等）在调用处保持与后端无关。
    // Dialects that spell a function differently replace the node here, so the DSL
    // (`iif`, aggregates, …) stays backend-neutral at the call site.
    val rewritten = dialect.functionProvider.render(node)
    if (rewritten != null && rewritten != node) {
        renderExprTo(rewritten, RenderEngine.Precedence.PRIMARY, out)
        return
    }

    out.append(requireSqlIdentifier(node.name)).append('(')
    if (node.distinct) out.append("DISTINCT ")
    out.appendAll(node.args, ", ", engine = this)
    out.append(')')
}

private fun SqliteRenderer.renderFuncOverTo(node: SqlNode.FuncOver, out: SqlFragment.Builder) {
    renderExprTo(node.func, RenderEngine.Precedence.OR, out)
    out.append(" OVER (")
    renderWindowTo(node.window, out)
    out.append(')')
}

private fun SqliteRenderer.renderCastTo(node: SqlNode.Cast, out: SqlFragment.Builder) {
    out.append("CAST(")
    if (node.type == DataType.DECIMAL && node.expr is SqlNode.Param) {
        out.appendParam(node.expr.value)
    } else {
        renderExprTo(node.expr, RenderEngine.Precedence.OR, out)
    }
    val type = if (node.type == DataType.DECIMAL) decimalCastType() else dialect.columnType(node.type)
    out.append(" AS ").append(type).append(')')
}

private fun SqliteRenderer.renderCollateTo(node: SqlNode.Collate, out: SqlFragment.Builder) {
    renderExprTo(node.expr, RenderEngine.Precedence.PRIMARY, out)

    out.append(" COLLATE ").append(quoteIdent(node.collation))
}

private fun SqliteRenderer.renderSubqueryTo(node: SqlNode.Subquery, out: SqlFragment.Builder) {
    out.append('(')
    renderSelectTo(node.query, out)
    out.append(')')
}

private fun SqliteRenderer.renderDerivedTableTo(
    node: SqlNode.DerivedTable,
    out: SqlFragment.Builder
) {
    out.append('(')
    renderSelectTo(node.query, out)
    out.append(") AS ").append(quoteIdent(node.alias))
}

private fun SqliteRenderer.renderAliasedTo(node: SqlNode.Aliased, out: SqlFragment.Builder) {
    renderExprTo(node.expr, RenderEngine.Precedence.OR, out)
    out.append(" AS ").append(quoteIdent(node.alias))
}

private fun SqliteRenderer.renderWindowTo(w: SqlNode.WindowDef, out: SqlFragment.Builder) {
    requireExactDecimalOperation("PARTITION BY", w.partitionBy)
    if (w.partitionBy.isNotEmpty()) {
        out.append("PARTITION BY ")
        out.appendAll(w.partitionBy, ", ", engine = this)
    }
    if (w.orderBy.isNotEmpty()) {
        if (w.partitionBy.isNotEmpty()) out.append(' ')
        out.append("ORDER BY ")
        renderOrderByListTo(w.orderBy, ", ", out)
    }
    if (w.frame != null) {
        if (w.partitionBy.isNotEmpty() || w.orderBy.isNotEmpty()) out.append(' ')
        renderFrameTo(w.frame, out)
    }
}

private fun SqliteRenderer.renderOrderByItemTo(o: SqlNode.OrderByItem, out: SqlFragment.Builder) {
    requireExactDecimalOperation("ORDER BY", listOf(o.expr))
    renderExprTo(o.expr, RenderEngine.Precedence.PRIMARY, out)
    out.append(' ').append(o.direction.name)
    if (o.nulls != null) out.append(" NULLS ")
        .append(if (o.nulls == SqlNode.NullsOrder.FIRST) "FIRST" else "LAST")
}

internal fun SqliteRenderer.renderOrderByListTo(
    items: List<SqlNode.OrderByItem>,
    sep: String,
    out: SqlFragment.Builder,
) {
    joinTo(items, sep, out) { renderOrderByItemTo(it, out) }
}

private fun SqliteRenderer.renderFrameTo(f: SqlNode.FrameClause, out: SqlFragment.Builder) {
    require(f is SqlNode.FrameClause.Between) { "Unsupported frame clause: $f" }
    out.append(f.unit.name)
    if (f.end == null) {
        out.append(' ')
        renderFrameBoundTo(f.start, out)
    } else {
        out.append(" BETWEEN ")
        renderFrameBoundTo(f.start, out)
        out.append(" AND ")
        renderFrameBoundTo(f.end, out)
    }
}

private fun SqliteRenderer.renderFrameBoundTo(b: SqlNode.Bound, out: SqlFragment.Builder) {
    when (b) {
        is SqlNode.Bound.Preceding -> {
            renderExprTo(b.expr, RenderEngine.Precedence.PRIMARY, out)
            out.append(" PRECEDING")
        }

        is SqlNode.Bound.Following -> {
            renderExprTo(b.expr, RenderEngine.Precedence.PRIMARY, out)
            out.append(" FOLLOWING")
        }

        SqlNode.Bound.CurrentRow -> out.append("CURRENT ROW")
        SqlNode.Bound.UnboundedPreceding -> out.append("UNBOUNDED PRECEDING")
        SqlNode.Bound.UnboundedFollowing -> out.append("UNBOUNDED FOLLOWING")
    }
}
