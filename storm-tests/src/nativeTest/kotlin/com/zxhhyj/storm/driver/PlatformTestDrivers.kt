@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.driver

import com.zxhhyj.storm.ExperimentalStormApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.unlink

@OptIn(ExperimentalStormApi::class, ExperimentalForeignApi::class)
actual fun deleteDbFile(path: String): Boolean {
    val existed = unlink(path) == 0
    unlink("$path-journal")
    unlink("$path-wal")
    unlink("$path-shm")
    return existed
}
