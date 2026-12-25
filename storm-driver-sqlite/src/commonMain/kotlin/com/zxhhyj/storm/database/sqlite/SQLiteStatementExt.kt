package com.zxhhyj.storm.database.sqlite

import com.zxhhyj.storm.ExperimentalStormApi

/**
 * 按位置把 [args] 绑定到当前语句，并把 Kotlin 类型转换成 SQLite 类型。
 *
 * Binds [args] to this statement positionally, converting Kotlin types to SQLite types.
 */
public fun SQLiteStatement.bindArgs(args: List<Any?>) {
    for ((i, value) in args.withIndex()) {
        val index = i + 1
        when (value) {
            null -> bindNull(index)
            is Long -> bindLong(index, value)
            is Int -> bindLong(index, value.toLong())
            is Boolean -> bindLong(index, if (value) 1L else 0L)
            is Double -> bindDouble(index, value)
            is Float -> bindDouble(index, value.toDouble())
            is String -> bindText(index, value)
            is ByteArray -> bindBlob(index, value)
            is kotlin.time.Instant -> bindText(index, value.toString())
            is kotlin.uuid.Uuid -> bindText(index, value.toString())
            is com.zxhhyj.storm.schema.Decimal -> bindText(index, value.toString())
            else -> bindText(index, value.toString())
        }
    }
}

/**
 * 返回顶层命令；遇到 `WITH` 子句时返回其后真正的命令。
 *
 * Returns the top-level command, including the command following a WITH clause.
 */
@ExperimentalStormApi
public fun sqliteStatementCommand(sql: String): String {
    val tokens = sqliteTopLevelTokens(sql).dropWhile { it == ";" }.iterator()
    fun next(): String = if (tokens.hasNext()) tokens.next() else ""
    val first = next()
    if (first != "WITH") return first
    var name = next()
    if (name == "RECURSIVE") name = next()
    while (name.isNotEmpty()) {
        var token = next()
        if (token == "()") token = next()
        if (token != "AS") return "WITH"
        token = next()
        if (token == "NOT") token = next()
        if (token == "MATERIALIZED") token = next()
        if (token != "()") return "WITH"
        token = next()
        if (token != ",") return token.ifEmpty { "WITH" }
        name = next()
    }
    return "WITH"
}

/**
 * 在只支持游标的后端上准备语句之前，先拒绝带顶层 DML `RETURNING` 子句的 SQL。
 *
 * Rejects a top-level DML RETURNING clause before preparing a statement on a cursor-only backend.
 */
@ExperimentalStormApi
public fun requireNoSQLiteReturning(sql: String) {
    val command = sqliteStatementCommand(sql)
    if (command in setOf("INSERT", "UPDATE", "DELETE", "REPLACE", "WITH")) {
        require(sqliteTopLevelTokens(sql).none { it == "RETURNING" }) {
            "This SQLite connection does not safely support DML RETURNING"
        }
    }
}

/**
 * 只看顶层词元；字符串、带引号的标识符、注释和子查询里不会出现命令关键字。
 *
 * Only inspect top-level tokens; strings, quoted identifiers, comments and subqueries do not contain command keywords.
 */
private fun sqliteTopLevelTokens(sql: String): Sequence<String> = sequence {
    var i = 0
    var depth = 0
    while (i < sql.length) {
        val ch = sql[i]
        when {
            ch.isWhitespace() || ch == '\uFEFF' -> i++
            sql.startsWith("--", i) -> {
                i = sql.indexOf('\n', i + 2).let { if (it < 0) sql.length else it + 1 }
            }
            sql.startsWith("/*", i) -> {
                i = sql.indexOf("*/", i + 2).let { if (it < 0) sql.length else it + 2 }
            }
            ch == '\'' || ch == '"' || ch == '`' || ch == '[' -> {
                val end = if (ch == '[') ']' else ch
                i++
                while (i < sql.length) {
                    if (sql[i++] == end) {
                        if (i < sql.length && sql[i] == end && end != ']') i++ else break
                    }
                }
                if (depth == 0) yield("<quoted>")
            }
            ch == '(' -> {
                if (depth++ == 0) yield("()")
                i++
            }
            ch == ')' -> {
                if (depth > 0) depth--
                i++
            }
            (ch == ':' || ch == '@' || ch == '$') && i + 1 < sql.length && sql[i + 1].isSqlIdentifierPart() -> {
                i += 2
                while (i < sql.length && sql[i].isSqlIdentifierPart()) i++
                if (depth == 0) yield("<parameter>")
            }
            ch.isSqlIdentifierPart() -> {
                val start = i++
                while (i < sql.length && sql[i].isSqlIdentifierPart()) i++
                if (depth == 0) yield(sql.substring(start, i).uppercase())
            }
            else -> {
                if (depth == 0) yield(ch.toString())
                i++
            }
        }
    }
}

private fun Char.isSqlIdentifierPart(): Boolean = isLetterOrDigit() || this == '_' || this == '$' || code >= 128
