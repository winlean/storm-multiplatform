package com.zxhhyj.storm.database

import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.ddl.IfExists
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.addColumn
import com.zxhhyj.storm.schema.ddl.createIndex
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.createTableAndIndex
import com.zxhhyj.storm.schema.ddl.dropIndex
import com.zxhhyj.storm.schema.ddl.dropTable
import com.zxhhyj.storm.sql.AlterAction
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.Statement

/**
 * 为 [table] 执行 `CREATE TABLE` 语句。
 *
 * Issues a `CREATE TABLE` statement for [table].
 */
public suspend fun ReadWriteDatabase.createTable(
    table: Table,
    ifNotExists: Boolean = false,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
) {
    execSQL(table.createTable(ifNotExists, withoutRowId = withoutRowId, strict = strict, dialect = dialect))
}

/**
 * 为 [table] 执行 `DROP TABLE` 语句。
 *
 * Issues a `DROP TABLE` statement for [table].
 */
public suspend fun ReadWriteDatabase.dropTable(table: Table, ifExists: Boolean = false) {
    execSQL(table.dropTable(ifExists, dialect))
}

/**
 * 为 [table] 执行 `DROP TABLE IF EXISTS`。
 *
 * Issues `DROP TABLE IF EXISTS` for [table].
 */
public suspend fun ReadWriteDatabase.dropTableIfExists(table: Table) {
    execSQL(table.dropTable(ifExists = true, dialect = dialect))
}

/**
 * 创建 [table] 以及支撑其唯一列的索引。
 *
 * Creates [table] together with indexes backing its unique columns.
 */
public suspend fun ReadWriteDatabase.createTableAndIndex(table: Table) {
    createTableAndIndex(table, ifNotExists = true)
}

/**
 * 创建表及其索引；在不支持索引 `IF NOT EXISTS` 的方言上请传 false。
 *
 * Creates a table and its indexes; pass false on a dialect without index IF NOT EXISTS.
 */
public suspend fun ReadWriteDatabase.createTableAndIndex(table: Table, ifNotExists: Boolean) {
    table.createTableAndIndex(ifNotExists, dialect = dialect).forEach { execSQL(it) }
}

/**
 * 与上一个重载相同，但显式指定 `WITHOUT ROWID` / `STRICT` 标志。
 *
 * Same as above with explicit `WITHOUT ROWID` / `STRICT` flags.
 */
public suspend fun ReadWriteDatabase.createTableAndIndex(
    table: Table,
    withoutRowId: Boolean,
    strict: Boolean,
) {
    table.createTableAndIndex(
        IfNotExists,
        withoutRowId = withoutRowId,
        strict = strict,
        dialect = dialect,
    ).forEach { execSQL(it) }
}

/**
 * 创建 [table] 上声明的索引（以及 `UNIQUE` 列的索引）。
 *
 * Creates indexes declared on [table] (and `UNIQUE` column indexes).
 */
public suspend fun ReadWriteDatabase.createIndex(table: Table, ifNotExists: Boolean = true) {
    table.createIndex(ifNotExists, dialect).forEach { execSQL(it) }
}

/**
 * 删除名为 [indexName] 的索引。
 *
 * Drops the index named [indexName].
 */
public suspend fun ReadWriteDatabase.dropIndex(indexName: String, ifExists: Boolean = false) {
    execSQL(indexName.dropIndex(ifExists, dialect))
}

/**
 * 删除 [table] 上的 [indexName]；MySQL/MariaDB 要求提供所属表。
 *
 * Drops [indexName] on [table]; MySQL/MariaDB require the owning table.
 */
public suspend fun ReadWriteDatabase.dropIndex(table: Table, indexName: String, ifExists: Boolean = false) {
    execSQL(indexName.dropIndex(table, ifExists, dialect))
}

/**
 * 为 [table] 上的 [column] 执行 `ALTER TABLE ... ADD COLUMN`。
 *
 * Issues an `ALTER TABLE ... ADD COLUMN` for [column] on [table].
 */
public suspend fun ReadWriteDatabase.addColumn(table: Table, column: Column<*, *>) {
    execSQL(table.addColumn(column, dialect))
}

/**
 * 执行 `ALTER TABLE [table] RENAME TO [newName]`。需要 SQLite 3.25.0 及以上版本。
 *
 * Issues `ALTER TABLE [table] RENAME TO [newName]`. Requires SQLite 3.25.0+.
 */
public suspend fun ReadWriteDatabase.renameTable(table: Table, newName: String) {
    execSQL(renderAlter(dialect, table.tableName, AlterAction.RenameTo(newName)).sql)
}

/**
 * 执行 `ALTER TABLE [oldName] RENAME TO [newName]`。需要 SQLite 3.25.0 及以上版本。
 *
 * Issues `ALTER TABLE [oldName] RENAME TO [newName]`. Requires SQLite 3.25.0+.
 */
public suspend fun ReadWriteDatabase.renameTable(oldName: String, newName: String) {
    execSQL(renderAlter(dialect, oldName, AlterAction.RenameTo(newName)).sql)
}

/**
 * 执行 `ALTER TABLE [table] RENAME COLUMN [oldName] TO [newName]`。
 * 需要 SQLite 3.25.0 及以上版本。
 *
 * Issues `ALTER TABLE [table] RENAME COLUMN [oldName] TO [newName]`.
 * Requires SQLite 3.25.0+.
 */
public suspend fun ReadWriteDatabase.renameColumn(table: Table, oldName: String, newName: String) {
    execSQL(renderAlter(dialect, table.tableName, AlterAction.RenameColumn(oldName, newName)).sql)
}

/**
 * 执行 `ALTER TABLE [table] DROP COLUMN [columnName]`。需要 SQLite 3.35.0 及以上版本。
 *
 * Issues `ALTER TABLE [table] DROP COLUMN [columnName]`. Requires SQLite 3.35.0+.
 */
public suspend fun ReadWriteDatabase.dropColumn(table: Table, columnName: String) {
    execSQL(renderAlter(dialect, table.tableName, AlterAction.DropColumn(columnName)).sql)
}

/**
 * 执行 `VACUUM`，重建数据库文件并回收空间。
 *
 * Runs `VACUUM` to rebuild the database file and reclaim space.
 */
public suspend fun ReadWriteDatabase.vacuum() {
    execSQL(Renderer.render(dialect, Statement.VacuumStmt()).sql)
}

/**
 * 对 [table] 执行 `ANALYZE`；[table] 为 `null` 时分析整个数据库。
 *
 * Runs `ANALYZE` for [table], or the whole database when [table] is `null`.
 */
public suspend fun ReadWriteDatabase.analyze(table: Table? = null) {
    execSQL(Renderer.render(dialect, Statement.AnalyzeStmt(table?.tableName)).sql)
}

/**
 * 对名为 [indexName] 的索引执行 `REINDEX`；为 `null` 时重建整个数据库的索引。
 *
 * Runs `REINDEX` for the index named [indexName], or the whole database when `null`.
 */
public suspend fun ReadWriteDatabase.reindex(indexName: String? = null) {
    execSQL(Renderer.render(dialect, Statement.ReindexStmt(indexName)).sql)
}

private fun renderAlter(
    dialect: com.zxhhyj.storm.sql.Dialect,
    tableName: String,
    action: AlterAction,
): com.zxhhyj.storm.sql.SqlFragment =
    Renderer.render(dialect, Statement.AlterTableStmt(tableName, action))
