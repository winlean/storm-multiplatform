package com.zxhhyj.storm

import androidx.sqlite.SQLiteConnection

internal actual fun isPlatformPooledConnection(connection: SQLiteConnection): Boolean = false
internal actual fun configurePlatformForeignKeys(connection: SQLiteConnection, enabled: Boolean): Boolean = false
