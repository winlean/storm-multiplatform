package com.zxhhyj.storm.sql.renderer

import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.ReferentialAction
import com.zxhhyj.storm.sql.RenderEngine
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteRenderer

internal val HEX: CharArray =
    charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')

internal fun renderType(t: DataType): String = when (t) {
    DataType.INTEGER -> "INTEGER"
    DataType.REAL -> "REAL"
    DataType.TEXT -> "TEXT"
    DataType.BLOB -> "BLOB"
    DataType.NULL -> "NULL"
    DataType.BOOLEAN -> "INTEGER"
    DataType.JSON -> "TEXT"
    DataType.UUID -> "TEXT"
    DataType.DECIMAL -> "TEXT"
    DataType.TIMESTAMP -> "TEXT"
}

internal fun renderRefAction(a: ReferentialAction): String = when (a) {
    ReferentialAction.SET_NULL -> "SET NULL"
    ReferentialAction.SET_DEFAULT -> "SET DEFAULT"
    ReferentialAction.CASCADE -> "CASCADE"
    ReferentialAction.RESTRICT -> "RESTRICT"
    ReferentialAction.NO_ACTION -> "NO ACTION"
}

internal fun cmpOp(op: String): String = op

internal fun requireSqlIdentifier(name: String): String {
    require(name.isNotEmpty()) { "SQL identifier must not be empty" }
    val first = name[0]
    require(first == '_' || first == '\$' || first in 'a'..'z' || first in 'A'..'Z') {
        "SQL identifier must start with a letter, underscore or dollar sign: $name"
    }
    for (i in 1 until name.length) {
        val c = name[i]
        require(c == '_' || c == '\$' || c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z') {
            "SQL identifier contains illegal character '${c}' at position $i: $name"
        }
    }
    return name
}

internal inline fun <T> joinTo(
    items: List<T>,
    sep: String,
    out: SqlFragment.Builder,
    render: (T) -> Unit,
) {
    for ((i, item) in items.withIndex()) {
        if (i > 0) out.append(sep)
        render(item)
    }
}

internal fun SqliteRenderer.renderBinaryTo(
    out: SqlFragment.Builder,
    left: SqlNode,
    op: String,
    right: SqlNode,
    precedence: RenderEngine.Precedence,
    parent: RenderEngine.Precedence,
) {
    val needParens = precedence.ordinal < parent.ordinal
    if (needParens) out.append('(')
    renderExprTo(left, precedence, out)
    out.append(' ').append(op).append(' ')
    renderExprTo(right, precedence, out)
    if (needParens) out.append(')')
}
