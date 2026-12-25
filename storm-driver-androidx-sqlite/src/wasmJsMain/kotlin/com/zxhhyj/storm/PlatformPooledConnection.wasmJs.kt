package com.zxhhyj.storm

import androidx.sqlite.SQLiteConnection

/**
 * 浏览器端用 WebWorkerSQLiteDriver，没有 AndroidX 平台的池化连接可识别，
 * 外键约束也不由平台连接对象管理（由 PRAGMA 自己发）。
 *
 * The browser uses WebWorkerSQLiteDriver, so there is no AndroidX platform-pooled connection
 * to recognise, and foreign keys are not managed by the platform connection object either
 * (this module issues the PRAGMA itself).
 */
internal actual fun isPlatformPooledConnection(connection: SQLiteConnection): Boolean = false

internal actual fun configurePlatformForeignKeys(
    connection: SQLiteConnection,
    enabled: Boolean,
): Boolean = false
