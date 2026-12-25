package com.zxhhyj.storm

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.prepare as prepareAsync
import androidx.sqlite.async.step as stepAsync

internal actual suspend fun SQLiteConnection.platformExecSQL(sql: String): Unit = executeSQL(sql)
internal actual suspend fun SQLiteConnection.platformPrepare(sql: String): SQLiteStatement = prepareAsync(sql)
internal actual suspend fun SQLiteStatement.platformStep(): Boolean = stepAsync()
