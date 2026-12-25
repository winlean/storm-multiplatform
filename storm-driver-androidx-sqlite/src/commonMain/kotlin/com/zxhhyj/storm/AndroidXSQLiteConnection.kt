package com.zxhhyj.storm

import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.database.sqlite.requireNoSQLiteReturning

/**
 * 由 AndroidX SQLite 驱动支撑的 [SQLiteConnection]。
 *
 * 被包装的 [androidx.sqlite.SQLiteConnection] 既可以来自
 * [androidx.sqlite.driver.bundled.BundledSQLiteDriver]（随包分发、从源码编译的
 * SQLite），也可以来自 [androidx.sqlite.driver.AndroidSQLiteDriver]（委托给平台
 * 内置的 SQLite）。本类不关心连接由哪个驱动产生——它只依赖共享的
 * [androidx.sqlite] 抽象。
 *
 * [SQLiteConnection] backed by an AndroidX SQLite driver.
 *
 * The wrapped [androidx.sqlite.SQLiteConnection] can come from either
 * [androidx.sqlite.driver.bundled.BundledSQLiteDriver] (bundled SQLite,
 * compiled from source) or [androidx.sqlite.driver.AndroidSQLiteDriver]
 * (delegated to the platform's built-in SQLite). This class is agnostic to
 * which driver produced the connection – it only depends on the shared
 * [androidx.sqlite] abstraction.
 */
public class AndroidXSQLiteConnection(private val sqliteConnection: androidx.sqlite.SQLiteConnection) :
    SQLiteConnection {

    public override val hasConnectionPool: Boolean = isPlatformPooledConnection(sqliteConnection)
    public override val requiresThreadAffinity: Boolean get() = hasConnectionPool

    public override fun inTransaction(): Boolean {
        return sqliteConnection.inTransaction()
    }

    public override suspend fun setForeignKeysEnabled(enabled: Boolean) {
        if (!configurePlatformForeignKeys(sqliteConnection, enabled)) {
            super<SQLiteConnection>.setForeignKeysEnabled(enabled)
        }
    }

    public override suspend fun executeAsync(sql: String) {
        if (!supportsReturning) requireNoSQLiteReturning(sql)
        sqliteConnection.platformExecSQL(sql)
    }

    public override suspend fun prepareAsync(sql: String): SQLiteStatement {
        if (!supportsReturning) requireNoSQLiteReturning(sql)
        return AndroidXSQLiteStatement(sqliteConnection.platformPrepare(sql))
    }

    public override fun close() {
        sqliteConnection.close()
    }
}

internal expect suspend fun androidx.sqlite.SQLiteConnection.platformExecSQL(sql: String)
internal expect suspend fun androidx.sqlite.SQLiteConnection.platformPrepare(sql: String): androidx.sqlite.SQLiteStatement
internal expect fun isPlatformPooledConnection(connection: androidx.sqlite.SQLiteConnection): Boolean
internal expect fun configurePlatformForeignKeys(connection: androidx.sqlite.SQLiteConnection, enabled: Boolean): Boolean
