@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.driver

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.zxhhyj.storm.AndroidXSQLiteConnection
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.sqlite.SQLiteConnection

interface TestDriver {

    val name: String

    fun openConnection(path: String): SQLiteConnection
}

object BundledTestDriver : TestDriver {
    override val name: String = "bundled"
    override fun openConnection(path: String): SQLiteConnection =
        AndroidXSQLiteConnection(BundledSQLiteDriver().open(fileName = path))
}

expect fun deleteDbFile(path: String): Boolean

object Drivers {
    val all: List<TestDriver> = listOf(BundledTestDriver)
}
