package com.zxhhyj.storm.driver

import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.MigrationPlan
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.plugin.observe.Observe
import com.zxhhyj.storm.schema.Table

abstract class MultiDriverTest {

    protected fun runOnEachDriver(block: suspend (TestDriver) -> Unit) {
        kotlinx.coroutines.runBlocking {
            Drivers.all.forEach { driver ->
                try {
                    block(driver)
                } catch (t: Throwable) {
                    throw AssertionError(
                        "Driver '${driver.name}' failed: ${t.message}",
                        t,
                    )
                }
            }
        }
    }

    protected fun runOnEachObservedDatabase(
        vararg tables: Table,
        block: suspend (ReadWriteDatabase) -> Unit,
    ) = runOnEachDriver { driver ->
        useObservedDatabase(SQLiteDriver(driver.openConnection(":memory:")), *tables, block = block)
    }

    protected suspend fun useObservedDatabase(
        driver: StormDriver,
        vararg tables: Table,
        block: suspend (ReadWriteDatabase) -> Unit,
    ) {
        val client = StormClient(driver) {
            install(Observe)
            onDatabaseCreate { tables.forEach { createTable(it) } }
        }
        try {
            block(client.open())
        } finally {
            client.close()
        }
    }

    protected fun TestDriver.fileConnection(path: String) = openConnection(path)

    protected fun TestDriver.openDb(
        version: Int = 1,
        onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit = {},
        onCreate: suspend ReadWriteDatabase.() -> Unit = {},
        onClose: ReadWriteDatabase.() -> Unit = {},
        migrations: MigrationPlan.() -> Unit = {},
    ): ReadWriteDatabase = ReadWriteDatabase(
        connection = openConnection(":memory:"),
        version = version,
        migrations = migrations,
        onDatabaseCreate = onDatabaseCreate,
        onCreate = onCreate,
        onClose = onClose,
    )

    protected fun TestDriver.openFileDb(
        path: String,
        version: Int = 1,
        onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit = {},
        onCreate: suspend ReadWriteDatabase.() -> Unit = {},
        onClose: ReadWriteDatabase.() -> Unit = {},
        migrations: MigrationPlan.() -> Unit = {},
    ): ReadWriteDatabase = ReadWriteDatabase(
        connection = openConnection(path),
        version = version,
        migrations = migrations,
        onDatabaseCreate = onDatabaseCreate,
        onCreate = onCreate,
        onClose = onClose,
    )
}
