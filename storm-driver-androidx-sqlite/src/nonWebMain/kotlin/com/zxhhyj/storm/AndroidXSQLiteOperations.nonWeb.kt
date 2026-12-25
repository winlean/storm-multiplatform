package com.zxhhyj.storm

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL

internal actual suspend fun SQLiteConnection.platformExecSQL(sql: String): Unit = execSQL(sql)
internal actual suspend fun SQLiteConnection.platformPrepare(sql: String): SQLiteStatement = prepare(sql)
internal actual suspend fun SQLiteStatement.platformStep(): Boolean = step()
