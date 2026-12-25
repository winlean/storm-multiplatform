package com.zxhhyj.storm.sqljs

import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement

/**
 * [SQLiteConnection] 的 sql.js 实现。
 *
 * sql.js 同步执行，所以这些挂起方法不真的挂起——与 JVM/Native 上的实现形态一致。
 * 数据库整体驻留内存，落盘靠 [save] 导出整库字节。
 */
public class SqlJsConnection internal constructor(private val name: String) : SQLiteConnection {

    private var inTransaction: Boolean = false

    override fun inTransaction(): Boolean = inTransaction

    override suspend fun executeAsync(sql: String) {
        SqlJsBridge.run(sql)
        track(sql)
    }

    override suspend fun prepareAsync(sql: String): SQLiteStatement =
        SqlJsStatement(SqlJsBridge.prepare(sql))

    /**
     * 把整库导出并写入存储；调用方决定何时保存。
     *
     * Exports the whole database and writes it to storage; the caller decides when to save.
     */
    public suspend fun save() {
        SqlJsBridge.save()
    }

    override fun close() {
        SqlJsBridge.closeDatabase()
    }

    private fun track(sql: String) {
        val head = sql.trimStart().takeWhile { !it.isWhitespace() }.uppercase()
        when (head) {
            "COMMIT", "END", "ROLLBACK" -> inTransaction = false
            "BEGIN" -> inTransaction = true
        }
    }
}

/**
 * 打开（或新建）一个 sql.js 数据库。名字用于持久化定位。
 *
 * Opens (or creates) a sql.js database; [name] locates its persisted bytes.
 */
public suspend fun openSqlJsConnection(name: String): SqlJsConnection {
    SqlJsBridge.open(name)
    return SqlJsConnection(name)
}
