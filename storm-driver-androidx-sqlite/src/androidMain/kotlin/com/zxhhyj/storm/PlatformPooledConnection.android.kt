package com.zxhhyj.storm

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteConnection
import androidx.sqlite.driver.SupportSQLiteConnection

@Suppress("RestrictedApi")
internal actual fun isPlatformPooledConnection(connection: SQLiteConnection): Boolean =
    connection is SupportSQLiteConnection || connection is AndroidSQLiteConnection

@Suppress("RestrictedApi")
internal actual fun configurePlatformForeignKeys(connection: SQLiteConnection, enabled: Boolean): Boolean {
    when (connection) {
        is SupportSQLiteConnection -> connection.db.setForeignKeyConstraintsEnabled(enabled)
        is AndroidSQLiteConnection -> connection.db.setForeignKeyConstraintsEnabled(enabled)
        else -> return false
    }
    return true
}
