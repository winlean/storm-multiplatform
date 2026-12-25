package com.zxhhyj.storm.dialect.mysql

import com.zxhhyj.storm.sql.FunctionProvider
import com.zxhhyj.storm.sql.SqlNode

/** MySQL 原生支持 `GROUP_CONCAT`，但没有 `IIF`。 MySQL has `GROUP_CONCAT` natively but no `IIF`. */
public object MySqlFunctionProvider : FunctionProvider {

    override fun render(fn: SqlNode.Func): SqlNode? {
        if (fn.distinct) return null
        return when (fn.name.uppercase()) {
            "IIF" -> if (fn.args.size == 3) {
                SqlNode.Case(
                    whens = listOf(fn.args[0] to fn.args[1]),
                    otherwise = fn.args[2],
                )
            } else {
                null
            }

            else -> null
        }
    }
}
