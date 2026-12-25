package com.zxhhyj.storm.database

import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver

/**
 * 打开数据库的 SQLite 专属方式。
 *
 * 通用工厂位于 core（[ReadWriteDatabase] 配 `driver`）；这里补充嵌入式 SQLite 的
 * 简写，调用方不必手工包装连接。包名与 core 一致，因此两种写法之间的切换只需改一行。
 *
 * SQLite-specific ways to open a database.
 *
 * The generic factories live in core ([ReadWriteDatabase] with a `driver`); these add
 * the embedded-SQLite shorthand so callers do not have to wrap their connection by
 * hand. Packages match core's, so switching between the two forms is a one-line change.
 */

/** 把嵌入式 SQLite [connection] 包装成只读句柄。 Wraps an embedded SQLite [connection] in a read-only handle. */
public fun ReadOnlyDatabase(connection: SQLiteConnection): ReadOnlyDatabase =
    ReadOnlyDatabase(SQLiteDriver(connection))

/**
 * 基于嵌入式 SQLite [connection] 构建 [ReadWriteDatabase]。
 *
 * 便捷重载：把 [connection] 包进 [SQLiteDriver]，调用方无需自己包一层。
 *
 * Builds a [ReadWriteDatabase] over an embedded SQLite [connection].
 *
 * Convenience overload that wraps [connection] into a [SQLiteDriver].
 */
public fun ReadWriteDatabase(
    connection: SQLiteConnection,
    version: Int,
    migrations: MigrationPlan.() -> Unit = {},
    onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit,
    onCreate: suspend ReadWriteDatabase.() -> Unit,
    onClose: ReadWriteDatabase.() -> Unit,
): ReadWriteDatabase = ReadWriteDatabase(
    driver = SQLiteDriver(connection),
    version = version,
    migrations = migrations,
    onDatabaseCreate = onDatabaseCreate,
    onCreate = onCreate,
    onClose = onClose,
)

/**
 * 基于嵌入式连接打开并初始化数据库，不阻塞调用线程。
 *
 * Opens and initializes a database over an embedded connection without blocking.
 */
public suspend fun openReadWriteDatabase(
    connection: SQLiteConnection,
    version: Int,
    migrations: MigrationPlan.() -> Unit = {},
    onDatabaseCreate: suspend ReadWriteDatabase.() -> Unit,
    onCreate: suspend ReadWriteDatabase.() -> Unit,
    onClose: ReadWriteDatabase.() -> Unit,
): ReadWriteDatabase = openReadWriteDatabase(
    driver = SQLiteDriver(connection),
    version = version,
    migrations = migrations,
    onDatabaseCreate = onDatabaseCreate,
    onCreate = onCreate,
    onClose = onClose,
)

/**
 * DSL 工厂中的 `connection = …`，为源码兼容而保留。
 *
 * 构建器只保存 [StormDriver]；该属性在赋值时包装连接。
 *
 * `connection = …` inside the DSL factory, kept for source compatibility.
 *
 * The builder only stores a [StormDriver]; this property wraps the connection on
 * assignment.
 */
public var ReadWriteDatabaseBuilder.connection: SQLiteConnection?
    get() = null
    set(value) {
        driver = value?.let(::SQLiteDriver)
    }
