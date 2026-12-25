package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.sql.SqlNode

/** 构建 `COALESCE(arg1, arg2, ...)`。 Builds `COALESCE(arg1, arg2, ...)`. */
public fun coalesce(vararg args: Any?): ConditionalExpression =
    ConditionalExpression(SqlNode.Func("COALESCE", args.map { toFuncArg(it) }))

/** 构建 `NULLIF(column, value)`。 Builds `NULLIF(column, value)`. */
public fun nullif(a: Column<*, *>, b: Any?): ConditionalExpression =
    ConditionalExpression(SqlNode.Func("NULLIF", listOf(toFuncArg(a), toFuncArg(b))))

/** 构建 `NULLIF(columnA, columnB)`。 Builds `NULLIF(columnA, columnB)`. */
public fun nullif(a: Column<*, *>, b: Column<*, *>): ConditionalExpression =
    ConditionalExpression(SqlNode.Func("NULLIF", listOf(toFuncArg(a), toFuncArg(b))))

/**
 * 构建 SQLite 的 `IIF(condition, whenTrue, whenFalse)` 三元表达式。
 *
 * Builds SQLite's `IIF(condition, whenTrue, whenFalse)` ternary expression.
 */
public fun iif(
    condition: ConditionalExpression,
    whenTrue: Any?,
    whenFalse: Any?,
): ConditionalExpression = ConditionalExpression(
    SqlNode.Func(
        "IIF",
        listOf(toFuncArg(condition), toFuncArg(whenTrue), toFuncArg(whenFalse)),
    ),
)

/**
 * 用 [block] 构建 `CASE WHEN ... THEN ... END` 表达式。
 *
 * Builds a `CASE WHEN ... THEN ... END` expression from [block].
 */
public fun caseWhen(block: CaseBuilder.() -> Unit): ConditionalExpression {
    val builder = CaseBuilder().apply(block)
    val whens = builder.cases.map { (cond, result) -> cond.node to toFuncArg(result) }
    require(whens.isNotEmpty()) {
        "caseWhen { … } requires at least one `when` … thenValue clause"
    }
    return ConditionalExpression(
        SqlNode.Case(whens, builder.elseResult?.let { toFuncArg(it) }),
    )
}

/**
 * 在 [caseWhen] 内收集 `when/then` 分支与 `otherwise` 值的构建器。
 *
 * Builder used inside [caseWhen] to collect `when/then` branches and an `otherwise` value.
 */
@StormDsl
public class CaseBuilder internal constructor() {
    internal val cases: MutableList<Pair<ConditionalExpression, Any?>> = mutableListOf()
    internal var elseResult: Any? = null

    /** 开始一个新的 `WHEN condition THEN ...` 分支。 Starts a new `WHEN condition THEN ...` branch. */
    public fun branch(condition: ConditionalExpression): WhenClause = WhenClause(this, condition)

    /** 设置 `CASE` 表达式的 `ELSE` 结果。 Sets the `ELSE` result for the `CASE` expression. */
    public infix fun otherwise(value: Any?) {
        elseResult = value
    }

    internal fun addCase(condition: ConditionalExpression, result: Any?) {
        cases += condition to result
    }
}

/**
 * 由 [CaseBuilder.branch] 返回的续接对象，用于接收 `THEN value`。
 *
 * Continuation token returned by [CaseBuilder.branch] that accepts the `THEN value`.
 */
@StormDsl
public class WhenClause internal constructor(
    private val builder: CaseBuilder,
    private val condition: ConditionalExpression,
) {

    /** 设置当前 `WHEN` 分支的结果。 Sets the result of the current `WHEN` branch. */
    public infix fun thenValue(value: Any?) {
        builder.addCase(condition, value)
    }
}
