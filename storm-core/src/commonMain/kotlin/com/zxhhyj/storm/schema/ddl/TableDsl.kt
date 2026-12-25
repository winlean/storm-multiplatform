package com.zxhhyj.storm.schema.ddl

import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqliteDialect

/**
 * 配合 [Table.createTable] 输出 `CREATE TABLE IF NOT EXISTS` 的标记。
 *
 * Marker used with [Table.createTable] to emit `CREATE TABLE IF NOT EXISTS`.
 */
public object IfNotExists

/**
 * 配合 [Table.dropTable] 输出 `DROP TABLE IF EXISTS` 的标记。
 *
 * Marker used with [Table.dropTable] to emit `DROP TABLE IF EXISTS`.
 */
public object IfExists

private fun formatDefaultValue(column: Column<*, *>, raw: String): String {
    if (column.defaultIsRawSql) return raw
    return when (column.dataType) {
        DataType.TEXT, DataType.BLOB, DataType.JSON, DataType.TIMESTAMP, DataType.UUID,
        DataType.DECIMAL ->
            "'${raw.replace("'", "''")}'"
        DataType.BOOLEAN -> raw.lowercase()
        else -> raw
    }
}

private fun buildCreateTable(
    table: Table,
    ifNotExists: Boolean,
    inlineUnique: Boolean = true,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String {
    require(!withoutRowId || dialect.supports(SqlFeature.WithoutRowId)) {
        "Dialect '${dialect.name}' does not support WITHOUT ROWID tables."
    }
    require(!strict || dialect.supports(SqlFeature.Strict)) {
        "Dialect '${dialect.name}' does not support STRICT tables."
    }
    val qn = dialect.quoteIdentifier(table.tableName)

    val pkColumns = table.columns.values.filter { it.isPrimaryKey }
    val compositePk = pkColumns.size > 1
    val tableForeignKeys = mutableListOf<String>()
    val columnArgs = table.columns.values.map { column ->
        val qColumn = dialect.quoteIdentifier(column.fieldName)
        val modifier = StringBuilder("$qColumn ${dialect.columnType(column.dataType)}")
        require(!column.isAutoincrement || !compositePk && !withoutRowId) {
            "Auto-increment requires a single-column primary key on a rowid table."
        }
        column.generatedAsExpression?.let { expr ->
            require(column.isStoredGenerated || dialect.supports(SqlFeature.VirtualGeneratedColumns)) {
                "Dialect '${dialect.name}' does not support virtual generated columns."
            }
            require(column.defaultProvider == null && !column.isAutoincrement && !column.isPrimaryKey) {
                "Generated column '${column.fieldName}' cannot have a default, auto-increment or primary key."
            }
            modifier.append(" GENERATED ALWAYS AS ($expr)")
            modifier.append(if (column.isStoredGenerated) " STORED" else " VIRTUAL")
        }
        if (!column.isNull) modifier.append(" NOT NULL")
        if (inlineUnique && column.isUnique) modifier.append(" UNIQUE")
        if (column.isPrimaryKey && !compositePk) modifier.append(" PRIMARY KEY")
        if (column.isAutoincrement) modifier.append(dialect.autoincrementClause())
        column.defaultProvider?.let {
            val defaultValue = it.invoke()
            modifier.append(" DEFAULT ${formatDefaultValue(column, defaultValue)}")
        }
        column.collate?.let {
            require(dialect.supports(SqlFeature.SqliteCollations)) {
                "Dialect '${dialect.name}' does not support the SQLite collation '${it.sql}'."
            }
            modifier.append(" COLLATE ${it.sql}")
        }
        column.checkExpression?.let { modifier.append(" CHECK($it)") }
        column.referencedTable?.let { refTable ->
            require(dialect.supports(SqlFeature.ForeignKeySetDefault) ||
                    column.onDelete != ForeignKeyAction.SET_DEFAULT && column.onUpdate != ForeignKeyAction.SET_DEFAULT) {
                "Dialect '${dialect.name}' does not support SET DEFAULT foreign key actions."
            }
            val refCol = column.referencedColumn ?: "id"
            val reference = buildString {
                append("REFERENCES ${dialect.quoteIdentifier(refTable)}(${dialect.quoteIdentifier(refCol)})")
                column.onDelete?.let { append(" ON DELETE ${it.sql}") }
                column.onUpdate?.let { append(" ON UPDATE ${it.sql}") }
            }
            if (dialect.supports(SqlFeature.InlineForeignKeys)) modifier.append(" $reference")
            else tableForeignKeys += "FOREIGN KEY ($qColumn) $reference"
        }
        modifier
    }
    val sb = StringBuilder()
    sb.append(if (ifNotExists) "CREATE TABLE IF NOT EXISTS $qn (" else "CREATE TABLE $qn (")
    sb.append(columnArgs.joinToString(", "))
    if (compositePk) {
        sb.append(", PRIMARY KEY (")
        sb.append(pkColumns.joinToString(", ") { dialect.quoteIdentifier(it.fieldName) })
        sb.append(")")
    }
    for (foreignKey in tableForeignKeys) sb.append(", ").append(foreignKey)
    sb.append(')')
    if (withoutRowId) sb.append(" WITHOUT ROWID")
    if (strict) sb.append(if (withoutRowId) ", STRICT" else " STRICT")
    sb.append(';')
    return sb.toString()
}

private fun renderCreateIndex(
    indexName: String,
    tableName: String,
    columns: List<Pair<String, IndexOrder?>>,
    unique: Boolean,
    ifNotExists: Boolean,
    dialect: Dialect = SqliteDialect,
): String {
    require(!ifNotExists || dialect.supports(SqlFeature.CreateIndexIfNotExists)) {
        "Dialect '${dialect.name}' does not support CREATE INDEX IF NOT EXISTS."
    }
    val qIndex = dialect.quoteIdentifier(indexName)
    val qTable = dialect.quoteIdentifier(tableName)
    val columnSql = columns.joinToString(", ") { (fieldName, order) ->
        val qCol = dialect.quoteIdentifier(fieldName)
        if (order != null) "$qCol ${order.sql}" else qCol
    }
    val ifNotExistsSql = if (ifNotExists) "IF NOT EXISTS " else ""
    return if (unique) {
        "CREATE UNIQUE INDEX $ifNotExistsSql$qIndex ON $qTable ($columnSql);"
    } else {
        "CREATE INDEX $ifNotExistsSql$qIndex ON $qTable ($columnSql);"
    }
}

private fun buildCreateIndexStatements(
    table: Table,
    ifNotExists: Boolean,
    dialect: Dialect = SqliteDialect,
): List<String> {
    table.finalizePendingIndexes()
    val sqls = mutableListOf<String>()
    for (column in table.columns.values) {
        if (column.isUnique && !column.isPrimaryKey) {
            val indexName = "idx_${table.tableName}_${column.fieldName}"
            sqls += renderCreateIndex(
                indexName = indexName,
                tableName = table.tableName,
                columns = listOf(column.fieldName to null),
                unique = true,
                ifNotExists = ifNotExists,
                dialect = dialect,
            )
        }
    }
    for (index in table.indexes) {
        sqls += renderCreateIndex(
            indexName = index.indexName,
            tableName = table.tableName,
            columns = index.columns,
            unique = index.isUnique,
            ifNotExists = ifNotExists,
            dialect = dialect,
        )
    }
    return sqls
}

private fun buildCreateTableAndIndex(
    table: Table,
    ifNotExists: Boolean,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): List<String> {
    val sqls = mutableListOf(
        buildCreateTable(
            table,
            ifNotExists,
            inlineUnique = false,
            withoutRowId = withoutRowId,
            strict = strict,
            dialect = dialect,
        )
    )
    sqls += buildCreateIndexStatements(table, ifNotExists, dialect)
    return sqls
}

/** 为该表渲染 `CREATE TABLE` 语句。 Renders a `CREATE TABLE` statement for this table. */
public fun Table.createTable(
    ifNotExists: Boolean = false,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String = buildCreateTable(
    this,
    ifNotExists,
    withoutRowId = withoutRowId,
    strict = strict,
    dialect = dialect,
)

/**
 * 总是输出 `CREATE TABLE IF NOT EXISTS` 的标记重载。
 *
 * Marker-based overload that always emits `CREATE TABLE IF NOT EXISTS`.
 */
public fun Table.createTable(ifNotExists: IfNotExists, dialect: Dialect): String =
    buildCreateTable(this, ifNotExists = true, dialect = dialect)

/**
 * 总是输出 `CREATE TABLE IF NOT EXISTS` 的标记重载。
 *
 * Marker-based overload that always emits `CREATE TABLE IF NOT EXISTS`.
 */
public infix fun Table.createTable(ifNotExists: IfNotExists): String =
    buildCreateTable(this, ifNotExists = true)

/**
 * 总是输出 `CREATE TABLE IF NOT EXISTS` 的标记重载，可显式指定 `WITHOUT ROWID` / `STRICT` 标志。
 *
 * Marker-based overload with explicit `WITHOUT ROWID` / `STRICT` flags.
 */
public fun Table.createTable(
    ifNotExists: IfNotExists,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String = buildCreateTable(
    this,
    ifNotExists = true,
    withoutRowId = withoutRowId,
    strict = strict,
    dialect = dialect,
)

/** 为该表渲染 `DROP TABLE` 语句。 Renders a `DROP TABLE` statement for this table. */
public fun Table.dropTable(
    ifExists: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String {
    val qn = dialect.quoteIdentifier(tableName)
    return if (ifExists) "DROP TABLE IF EXISTS $qn;" else "DROP TABLE $qn;"
}

/** 总是输出 `DROP TABLE IF EXISTS` 的标记重载。 Marker-based overload that always emits `DROP TABLE IF EXISTS`. */
public infix fun Table.dropTable(ifExists: IfExists): String =
    "DROP TABLE IF EXISTS ${SqliteDialect.quoteIdentifier(tableName)};"

/** 为以此字符串命名的索引渲染 `DROP INDEX` 语句。 Renders a `DROP INDEX` statement for the index named by this string. */
public fun String.dropIndex(
    ifExists: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String = dialect.dropIndexSql(this, ifExists) + ";"

/** 为需要所属表名的后端渲染 `DROP INDEX`。 Renders DROP INDEX for a backend that requires the owning table name. */
public fun String.dropIndex(
    table: Table,
    ifExists: Boolean = false,
    dialect: Dialect = SqliteDialect,
): String = dialect.dropIndexSql(this, ifExists, table.tableName) + ";"

/** 总是输出 `DROP INDEX IF EXISTS` 的标记重载。 Marker-based overload that always emits `DROP INDEX IF EXISTS`. */
public infix fun String.dropIndex(ifExists: IfExists): String =
    "DROP INDEX IF EXISTS ${SqliteDialect.quoteIdentifier(this)};"

/**
 * 为 [column] 渲染 `ALTER TABLE ... ADD COLUMN` 语句。
 *
 * Renders an `ALTER TABLE ... ADD COLUMN` statement for [column].
 */
public fun Table.addColumn(column: Column<*, *>, dialect: Dialect = SqliteDialect): String =
    buildAddColumn(this, column, dialect)

/**
 * 为 [column] 渲染 `ALTER TABLE ... ADD COLUMN` 语句。
 *
 * Renders an `ALTER TABLE ... ADD COLUMN` statement for [column].
 */
public infix fun Table.addColumn(column: Column<*, *>): String =
    buildAddColumn(this, column, SqliteDialect)

internal fun Table.renderAddColumn(column: Column<*, *>, dialect: Dialect): String =
    buildAddColumn(this, column, dialect, rollbackDeclarationOnFailure = false)

private fun buildAddColumn(
    table: Table,
    column: Column<*, *>,
    dialect: Dialect,
    rollbackDeclarationOnFailure: Boolean = true,
): String {
    fun reject(reason: String): Nothing {
        if (rollbackDeclarationOnFailure) table.detachColumn(column)
        error("Cannot ADD COLUMN '${column.fieldName}' $reason; use an explicit migration.")
    }
    // 可移植的增量操作既不能假设表是空的，也不能重写已有约束。
    // The portable additive operation cannot assume an empty table or rewrite existing constraints.
    if (!column.isNull && column.defaultProvider == null) reject("as NOT NULL without a default")
    if (column.isAutoincrement) reject("with AUTOINCREMENT")
    if (column.isPrimaryKey) reject("with PRIMARY KEY")
    if (column.isUnique) reject("with UNIQUE")
    if (column.referencedTable != null) reject("with a FOREIGN KEY constraint")
    if (column.generatedAsExpression != null) reject("as a GENERATED COLUMN")
    if (column.collate != null) reject("with COLLATE")

    val sb = StringBuilder(
        "ALTER TABLE ${dialect.quoteIdentifier(table.tableName)} ADD COLUMN " +
                "${dialect.quoteIdentifier(column.fieldName)} ${dialect.columnType(column.dataType)}"
    )
    if (!column.isNull) sb.append(" NOT NULL")
    column.defaultProvider?.let { sb.append(" DEFAULT ${formatDefaultValue(column, it.invoke())}") }
    column.checkExpression?.let { sb.append(" CHECK ($it)") }
    sb.append(';')
    return sb.toString()
}

/**
 * 为声明的索引和 `UNIQUE` 列渲染 `CREATE INDEX` 语句。
 *
 * Renders `CREATE INDEX` statements for declared indexes and `UNIQUE` columns.
 */
public fun Table.createIndex(
    ifNotExists: Boolean = false,
    dialect: Dialect = SqliteDialect,
): List<String> = buildCreateIndexStatements(this, ifNotExists, dialect)

/**
 * 总是输出 `CREATE INDEX IF NOT EXISTS` 的标记重载。
 *
 * Marker-based overload that always emits `CREATE INDEX IF NOT EXISTS`.
 */
public infix fun Table.createIndex(ifNotExists: IfNotExists): List<String> =
    buildCreateIndexStatements(this, ifNotExists = true)

/**
 * 渲染 `CREATE TABLE IF NOT EXISTS`，并为每个 `UNIQUE` 列附加唯一索引。
 *
 * Renders `CREATE TABLE IF NOT EXISTS` plus a unique index for each `UNIQUE` column.
 */
public infix fun Table.createTableAndIndex(ifNotExists: IfNotExists): List<String> =
    buildCreateTableAndIndex(this, ifNotExists = true)

/** 渲染带显式存在性语义的表与索引 DDL。 Renders table and index DDL with explicit existence semantics. */
public fun Table.createTableAndIndex(
    ifNotExists: Boolean,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): List<String> = buildCreateTableAndIndex(this, ifNotExists, withoutRowId, strict, dialect)

/** 同上，但显式指定 `WITHOUT ROWID` / `STRICT` 标志。 Same as above with explicit `WITHOUT ROWID` / `STRICT` flags. */
public fun Table.createTableAndIndex(
    ifNotExists: IfNotExists,
    withoutRowId: Boolean = false,
    strict: Boolean = false,
    dialect: Dialect = SqliteDialect,
): List<String> = buildCreateTableAndIndex(
    this,
    ifNotExists = true,
    withoutRowId = withoutRowId,
    strict = strict,
    dialect = dialect,
)
