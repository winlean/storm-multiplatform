package com.zxhhyj.storm.dialect.postgresql

import com.zxhhyj.storm.sql.FunctionProvider
import com.zxhhyj.storm.sql.SqlNode

/**
 * PostgreSQL 对 Storm 的 DSL 以 SQLite 拼写发出的那些函数进行重写。
 *
 * 把这段逻辑放在方言上，DSL（`iif`、`groupConcat` 等）就能保持后端中立，
 * 而每个后端用自己的方式命名同一操作。
 *
 * PostgreSQL rewrites for the functions Storm's DSL emits with SQLite spellings.
 *
 * Keeping this on the dialect means the DSL (`iif`, `groupConcat`, …) stays
 * backend-neutral while each backend names the same operation its own way.
 */
public object PostgreSqlFunctionProvider : FunctionProvider {

    override fun render(fn: SqlNode.Func): SqlNode? {
        if (fn.distinct) return null
        return when (fn.name.uppercase()) {
            // PostgreSQL 没有 IIF；可移植的写法是搜索式 CASE。
            // PostgreSQL has no IIF; the portable spelling is a searched CASE.
            "IIF" -> if (fn.args.size == 3) {
                SqlNode.Case(
                    whens = listOf(fn.args[0] to fn.args[1]),
                    otherwise = fn.args[2],
                )
            } else {
                null
            }

            // SQLite 的 GROUP_CONCAT(expr, sep) 对应 PostgreSQL 的 string_agg(expr, sep)。
            // SQLite's GROUP_CONCAT(expr, sep) is PostgreSQL's string_agg(expr, sep).
            "GROUP_CONCAT" -> when (fn.args.size) {
                1 -> SqlNode.Func(
                    "string_agg",
                    listOf(fn.args[0], SqlNode.LiteralT.Text(",")),
                )

                2 -> SqlNode.Func("string_agg", fn.args)
                else -> null
            }

            else -> null
        }
    }
}
