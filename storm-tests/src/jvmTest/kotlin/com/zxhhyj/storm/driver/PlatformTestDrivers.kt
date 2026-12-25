@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.driver

import com.zxhhyj.storm.ExperimentalStormApi
import java.io.File

@OptIn(ExperimentalStormApi::class)
actual fun deleteDbFile(path: String): Boolean {
    val existed = File(path).exists()
    File(path).delete()
    File("$path-journal").delete()
    File("$path-wal").delete()
    File("$path-shm").delete()
    return existed
}