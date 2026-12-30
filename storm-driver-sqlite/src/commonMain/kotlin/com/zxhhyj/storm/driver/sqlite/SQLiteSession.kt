@file:Suppress("level:noCatchThrowable")

// 会话收尾既要捕获任意清理失败又保留主异常，清理异常以 suppressed 形式附加。
// Session teardown captures any cleanup failure while preserving the primary exception, attaching cleanup errors as suppressed.

package com.zxhhyj.storm.driver.sqlite

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.sql.SqlFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull

/** 在事务之外开启 SQLite 的 LIKE 大小写敏感匹配。 Enables SQLite's case-sensitive LIKE matching outside a transaction. */
public suspend fun ReadWriteDatabase.enableCaseSensitiveLike(): Unit = setCaseSensitiveLike(true)

/** 在事务之外关闭 SQLite 的 LIKE 大小写敏感匹配。 Disables SQLite's case-sensitive LIKE matching outside a transaction. */
public suspend fun ReadWriteDatabase.disableCaseSensitiveLike(): Unit = setCaseSensitiveLike(false)

private suspend fun ReadWriteDatabase.setCaseSensitiveLike(enabled: Boolean) {
    check(!isInTransaction()) { "Change case_sensitive_like in autocommit mode, outside a transaction." }
    pragma("case_sensitive_like", if (enabled) 1 else 0)
}

/** 当前连接上 SQLite 是否强制外键约束。 Whether SQLite enforces foreign keys on this connection. */
public suspend fun Database.foreignKeysEnabled(): Boolean {
    requireSQLitePragma("foreign_keys")
    val row = try {
        fetch("PRAGMA foreign_keys;").firstOrNull()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        throw IllegalStateException("Failed to read PRAGMA foreign_keys: ${failure.message}", failure)
    }
    return row?.value(0).let { it == 1L || it == true }
}

/** 执行不带参数的 SQLite PRAGMA。 Executes a SQLite PRAGMA without an argument. */
public suspend fun ReadWriteDatabase.pragma(name: String) {
    execSQL("PRAGMA ${validatedPragmaName(name)}")
}

/** 执行带整数值的 SQLite PRAGMA。 Executes a SQLite PRAGMA with an integer value. */
public suspend fun ReadWriteDatabase.pragma(name: String, value: Int) {
    execSQL("PRAGMA ${validatedPragmaName(name)} = $value")
}

/** 执行带字符串值的 SQLite PRAGMA。 Executes a SQLite PRAGMA with a string value. */
public suspend fun ReadWriteDatabase.pragma(name: String, value: String) {
    execSQL("PRAGMA ${validatedPragmaName(name)} = '${value.replace("'", "''")}'")
}

/**
 * 读取 `user_version`、`database_list` 等 SQLite PRAGMA 返回的行。
 *
 * Reads the rows of a SQLite PRAGMA such as `user_version` or `database_list`.
 */
public suspend fun Database.pragmaQuery(name: String): List<QueryBuilder.ResultSet> =
    rawQuery("PRAGMA ${validatedPragmaName(name)}")

private val PRAGMA_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

private fun Database.validatedPragmaName(name: String): String {
    require(PRAGMA_NAME.matches(name)) { "Invalid PRAGMA name '$name'. Expected an identifier like 'user_version'." }
    requireSQLitePragma(name)
    return name
}

private fun Database.requireSQLitePragma(name: String) {
    check(dialect.supports(SqlFeature.SessionPragma)) {
        "PRAGMA $name is SQLite-specific; dialect '${dialect.name}' does not support it."
    }
}
