package com.zxhhyj.storm.database

import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.IndexDefinition
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.renderAddColumn
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.IndexedColumn
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.Statement
import kotlinx.coroutines.flow.toList

/**
 * 把 [tables] 与线上 schema 逐项比对：列、后端存储类型（含强制长度与精度）、可空性、主键顺序、
 * 生成列类型、声明的自动主键与唯一性、具名索引，以及在支持内省时的外键；所有发现的问题一起报告。
 * 这不是完整的 schema 等价性证明：不比较任意 DEFAULT/CHECK/生成表达式、排序规则、SQLite AUTOINCREMENT
 * 与普通 rowid 分配的差异、未受管理的非唯一或复杂索引、索引操作符类，也不比较会话级强制设置。
 * 内省要在稳定的 schema 上执行；涉及会话级 search path 或临时表时，必须在对应用户连接上执行。
 *
 * Compares [tables] with the live schema: columns, backend storage types (including
 * enforced length and precision), nullability, primary-key order, generated column
 * kind, declared automatic keys and uniqueness, named indexes, and foreign keys where introspection is
 * supported. All detected problems are reported together.
 *
 * This is not a proof of full schema equivalence. It does not compare arbitrary
 * DEFAULT/CHECK/generated expressions, collations, SQLite AUTOINCREMENT versus
 * regular rowid allocation, unmanaged non-unique or complex indexes, index operator
 * classes, or session enforcement settings. Metadata must be inspected against a stable schema and, for
 * session-specific search paths/temporary tables, on the corresponding connection.
 */
public suspend fun Database.validateSchema(tables: Iterable<Table>) {
    val problems = mutableListOf<String>()
    for (table in tables) {
        val actual = actualTable(table)
        when {
            actual == null -> problems += "${table.tableName} (table missing)"
            actual.kind != "TABLE" -> problems += "${table.tableName} (not a table: ${actual.kind})"
            else -> {
                val diff = compareSchema(table, actual, dialect)
                val details = buildList {
                    if (diff.missingColumns.isNotEmpty()) add("missing: ${diff.missingColumns.joinToString(", ") { it.fieldName }}")
                    if (diff.missingIndexes.isNotEmpty()) add("missing indexes: ${diff.missingIndexes.joinToString(", ") { it.indexName }}")
                    addAll(diff.drifts)
                }
                if (details.isNotEmpty()) problems += "${table.tableName} (${details.joinToString("; ")})"
            }
        }
    }
    if (problems.isNotEmpty()) error("Schema validation failed:\n" + problems.joinToString("\n"))
}

/**
 * [validateSchema] 的便捷重载，接受可变参数 [tables]。
 *
 * Convenience overload of [validateSchema] for a vararg list of [tables].
 */
public suspend fun Database.validateSchema(vararg tables: Table): Unit = validateSchema(tables.toList())

/**
 * 需要人工审核的追加语句，以及需要显式迁移才能解决的模式差异。
 *
 * Additive statements to review, and schema drift requiring an explicit migration.
 */
public data class SchemaUpdate(
    /** 生成的可追加语句，执行前需人工审核。 Generated additive statements to review before running. */
    public val statements: List<String>,
    /** 留给显式迁移而非生成 SQL 处理的问题。 Problems left for an explicit migration instead of generated SQL. */
    public val warnings: List<String>,
) {
    /** 是否既无待执行语句也无警告。 Whether there is nothing to apply and nothing to warn about. */
    public val isEmpty: Boolean get() = statements.isEmpty() && warnings.isEmpty()
}

/**
 * 规划缺失的表、可安全新增的列和非唯一索引；它从不执行 DDL，也不修改表声明。缺失的 UNIQUE
 * 约束或已存在的约束差异需要显式迁移，因为现有数据可能违反该约束。缺失的表请按依赖顺序传入，
 * 并在执行前审查生成的 SQL。
 *
 * Plans missing tables, safely additive columns and non-unique indexes; it never
 * executes DDL or edits the table declaration. Missing UNIQUE or existing constraint
 * drift requires an explicit migration, since existing data may violate the constraint.
 * Supply missing tables in dependency order and review the SQL before executing it.
 */
public suspend fun Database.planSchemaUpdate(tables: Iterable<Table>): SchemaUpdate {
    val statements = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    for (table in tables) {
        val actual = actualTable(table)
        if (actual == null) {
            runCatching {
                listOf(table.createTable(dialect = dialect)) + table.declaredIndexesSnapshot().map { renderIndex(table, it, dialect) }
            }.onSuccess { statements += it }.onFailure {
                warnings += "${table.tableName}: cannot be created automatically (${it.message})"
            }
            continue
        }
        if (actual.kind != "TABLE") {
            warnings += "${table.tableName}: not a table (${actual.kind}); use an explicit migration"
            continue
        }
        val diff = compareSchema(table, actual, dialect)
        warnings += diff.drifts.map { "${table.tableName}: $it; use an explicit migration" }
        val availableColumns = actual.columns.keys.toMutableSet()
        for (column in diff.missingColumns) {
            runCatching {
                check(!column.defaultIsRawSql && column.checkExpression == null) {
                    "raw defaults or CHECK constraints require an explicit migration"
                }
                table.renderAddColumn(column, dialect)
            }.onSuccess {
                statements += it
                availableColumns += column.fieldName
            }.onFailure {
                warnings += "${table.tableName}.${column.fieldName}: cannot be added automatically (${it.message})"
            }
        }
        for (index in diff.missingIndexes) {
            when {
                index.isUnique -> warnings += "${table.tableName}: missing unique index ${index.indexName}; use an explicit migration"
                index.columns.any { it.first !in availableColumns } ->
                    warnings += "${table.tableName}: missing index ${index.indexName} depends on unavailable columns"
                else -> runCatching { renderIndex(table, index, dialect) }
                    .onSuccess { statements += it }
                    .onFailure { warnings += "${table.tableName}: cannot create index ${index.indexName} (${it.message})" }
            }
        }
    }
    return SchemaUpdate(statements, warnings)
}

/**
 * [planSchemaUpdate] 的便捷重载，接受可变参数 [tables]。
 *
 * Convenience overload of [planSchemaUpdate] for a vararg list of [tables].
 */
public suspend fun Database.planSchemaUpdate(vararg tables: Table): SchemaUpdate = planSchemaUpdate(tables.toList())

private fun renderIndex(table: Table, index: IndexDefinition, dialect: Dialect): String = Renderer.render(
    dialect,
    Statement.CreateIndexStmt(
        name = index.indexName,
        table = table.tableName,
        unique = index.isUnique,
        columns = index.columns.map { (name, order) ->
            IndexedColumn(SqlNode.Ident(name), if (order == IndexOrder.DESC) SqlNode.SortDirection.DESC else SqlNode.SortDirection.ASC)
        },
    ),
).sql

private data class ActualColumn(
    val name: String,
    val type: String,
    val nullable: Boolean,
    val generation: String?,
    val autoIncrement: Boolean?,
)

private data class ActualIndexPart(val column: String?, val descending: Boolean?)

private data class ActualIndex(
    val name: String,
    val unique: Boolean,
    val parts: List<ActualIndexPart>,
    val simple: Boolean,
)

private data class ActualForeignKey(
    val columns: List<String>,
    val targetTable: String,
    val targetColumns: List<String?>,
    val onUpdate: String,
    val onDelete: String,
    val targetVisible: Boolean,
    val simple: Boolean,
) {
    fun description(): String = "(${columns.joinToString()}) -> $targetTable(${targetColumns.joinToString()}) " +
            "ON UPDATE $onUpdate ON DELETE $onDelete"
}

private data class ActualTable(
    val kind: String,
    val columns: Map<String, ActualColumn> = emptyMap(),
    val primaryKey: List<String>? = null,
    val indexes: List<ActualIndex>? = null,
    val foreignKeys: List<ActualForeignKey>? = null,
    val rowidAlias: String? = null,
)

private data class SchemaDiff(
    val missingColumns: List<Column<*, *>>,
    val missingIndexes: List<IndexDefinition>,
    val drifts: List<String>,
)

private fun compareSchema(table: Table, actual: ActualTable, dialect: Dialect): SchemaDiff {
    val declared = table.columns
    val missingColumns = declared.values.filter { it.fieldName !in actual.columns }
    val missingIndexes = mutableListOf<IndexDefinition>()
    val drifts = mutableListOf<String>()
    val extra = actual.columns.keys - declared.keys
    if (extra.isNotEmpty()) drifts += "extra: ${extra.joinToString(", ")}"
    val declaredPk = declared.values.filter { it.isPrimaryKey }.map { it.fieldName }
    if (actual.primaryKey != null && declaredPk != actual.primaryKey) {
        drifts += "primary key: expected $declaredPk, found ${actual.primaryKey}"
    }
    for (column in declared.values) {
        val found = actual.columns[column.fieldName] ?: continue
        if (!dialect.matchesColumnType(column.dataType, found.type)) {
            drifts += "type mismatch ${column.fieldName}: expected ${column.dataType.name} (${dialect.columnType(column.dataType)}), " +
                    "found ${found.type.ifBlank { "NONE" }}"
        }
        val expectedNullable = column.isNull && !(column.isPrimaryKey &&
                (!dialect.supports(SqlFeature.TableInfoPragma) || actual.rowidAlias == column.fieldName))
        if (expectedNullable != found.nullable) {
            drifts += "nullability ${column.fieldName}: expected ${nullability(expectedNullable)}, found ${nullability(found.nullable)}"
        }
        val expectedGeneration = when {
            column.generatedAsExpression == null -> "NONE"
            column.isStoredGenerated -> "STORED"
            else -> "VIRTUAL"
        }
        if (found.generation != null && expectedGeneration != found.generation) {
            drifts += "generated column ${column.fieldName}: expected $expectedGeneration, found ${found.generation}"
        }
        if (column.isAutoincrement && found.autoIncrement == false) {
            drifts += "auto-increment ${column.fieldName}: declared automatic key generation is missing"
        }
        if (column.isUnique && actual.indexes != null && actual.primaryKey != listOf(column.fieldName) &&
            actual.indexes.none { it.unique && it.simple && it.parts.map { part -> part.column } == listOf(column.fieldName) }) {
            drifts += "unique constraint missing on ${column.fieldName}"
        }
    }
    if (actual.indexes != null) {
        val declaredIndexes = table.declaredIndexesSnapshot()
        for (index in declaredIndexes) {
            val found = actual.indexes.firstOrNull { it.name == index.indexName }
            if (found == null) {
                missingIndexes += index
                continue
            }
            val expectedColumns = index.columns.map { it.first }
            val actualColumns = found.parts.map { it.column }
            val directionMatches = found.parts.size == index.columns.size && found.parts.zip(index.columns).all { (part, expected) ->
                part.descending == null || part.descending == (expected.second == IndexOrder.DESC)
            }
            if (!found.simple || found.unique != index.isUnique || actualColumns != expectedColumns || !directionMatches) {
                drifts += "index ${index.indexName}: expected unique=${index.isUnique} ${index.columns.map { (name, order) -> "$name ${order ?: IndexOrder.ASC}" }}, " +
                        "found unique=${found.unique} ${found.parts.map { "${it.column} ${if (it.descending == true) "DESC" else if (it.descending == false) "ASC" else "?"}" }}" +
                        if (!found.simple) " (partial, invalid, expression or unsupported index shape)" else ""
            }
        }
        val declaredUniqueKeys = buildList {
            if (declaredPk.isNotEmpty()) add(declaredPk.toSet())
            for (column in declared.values) if (column.isUnique) add(setOf(column.fieldName))
            for (index in declaredIndexes) if (index.isUnique) add(index.columns.map { it.first }.toSet())
        }
        val declaredIndexNames = declaredIndexes.map { it.indexName }.toSet()
        for (index in actual.indexes) {
            if (!index.unique || !index.simple || index.name in declaredIndexNames) continue
            val columns = index.parts.mapNotNull { it.column }.toSet()
            // 已经声明过的唯一键，其超集不会带来额外的唯一性限制。
            // A superset of an already-declared unique key imposes no additional uniqueness restriction.
            if (columns.isNotEmpty() && declaredUniqueKeys.none { columns.containsAll(it) }) {
                drifts += "unexpected unique index ${index.name} on (${columns.joinToString()})"
            }
        }
    }
    if (actual.foreignKeys != null) {
        val unmatched = actual.foreignKeys.toMutableList()
        for (column in declared.values) {
            val target = column.referencedTable ?: continue
            val expected = ActualForeignKey(
                listOf(column.fieldName), target, listOf(column.referencedColumn ?: "id"),
                dialect.normalizeForeignKeyAction(column.onUpdate?.sql ?: "NO ACTION"),
                dialect.normalizeForeignKeyAction(column.onDelete?.sql ?: "NO ACTION"),
                targetVisible = true, simple = true,
            )
            if (unmatched.remove(expected)) continue
            val sameColumn = unmatched.firstOrNull { it.columns == expected.columns }
            if (sameColumn != null) {
                unmatched.remove(sameColumn)
                drifts += "foreign key: expected ${expected.description()}, found ${sameColumn.description()}" +
                        if (!sameColumn.targetVisible || !sameColumn.simple) " (different target schema or unsupported constraint options)" else ""
            } else {
                drifts += "foreign key missing: ${expected.description()}"
            }
        }
        for (foreignKey in unmatched) drifts += "unexpected foreign key: ${foreignKey.description()}"
    }
    return SchemaDiff(missingColumns, missingIndexes, drifts)
}

private fun nullability(nullable: Boolean): String = if (nullable) "NULL" else "NOT NULL"

private fun SqlRow.flag(index: Int): Boolean? = when (val flag = value(index)) {
    null -> null
    is Boolean -> flag
    is Number -> flag.toInt() != 0
    else -> error("Expected a metadata flag at column $index, found $flag")
}

private suspend fun Database.actualTable(table: Table): ActualTable? =
    if (dialect.supports(SqlFeature.TableInfoPragma)) sqliteTable(table.tableName) else serverTable(table.tableName)

private suspend fun Database.serverTable(name: String): ActualTable? {
    val args = listOf(name)
    val relations = fetch(dialect.tableMetadataQuery(), args).toList()
    if (relations.isEmpty()) return null
    val kind = relations.single().value(0) as String
    if (kind != "TABLE") return ActualTable(kind)
    val columns = fetch(dialect.columnMetadataQuery(), args).toList().map { row ->
        ActualColumn(row.value(0) as String, row.value(1) as String, row.flag(2)!!, row.value(3) as String?, row.flag(4))
    }.associateBy { it.name }
    val primaryKey = dialect.primaryKeyMetadataQuery()?.let { sql -> fetch(sql, args).toList().map { it.value(0) as String } }
    val indexes = dialect.indexMetadataQuery()?.let { sql ->
        fetch(sql, args).toList().groupBy { it.value(0) as String }.map { (indexName, parts) ->
            ActualIndex(indexName, parts.first().flag(1)!!, parts.map { ActualIndexPart(it.value(2) as String?, it.flag(3)) },
                parts.all { it.flag(4) == true })
        }
    }
    val foreignKeys = dialect.foreignKeyMetadataQuery()?.let { sql ->
        fetch(sql, args).toList().groupBy { it.value(0) as String }.values.map { parts ->
            val first = parts.first()
            ActualForeignKey(parts.map { it.value(1) as String }, first.value(2) as String, parts.map { it.value(3) as String? },
                dialect.normalizeForeignKeyAction(first.value(4) as String), dialect.normalizeForeignKeyAction(first.value(5) as String),
                parts.all { it.flag(6) == true }, parts.all { it.flag(7) == true })
        }
    }
    return ActualTable(kind, columns, primaryKey, indexes, foreignKeys)
}

private suspend fun Database.sqliteTable(name: String): ActualTable? {
    val schemas = fetch("PRAGMA database_list;").toList().map { it.value(1) as String }.sortedBy { if (it == "temp") 0 else 1 }
    for (schema in schemas) {
        val quotedSchema = dialect.quoteIdentifier(schema)
        val kind = fetch("SELECT type FROM $quotedSchema.sqlite_master WHERE name = ? COLLATE NOCASE AND type IN ('table', 'view');", listOf(name))
            .toList().singleOrNull()?.value(0) as String? ?: continue
        if (kind != "table") return ActualTable(kind.uppercase())
        return sqliteTableInSchema(quotedSchema, name)
    }
    return null
}

private suspend fun Database.sqliteColumns(schema: String, tableName: String): List<SqlRow> {
    val quotedTable = dialect.quoteIdentifier(tableName)
    val extended = fetch("PRAGMA $schema.table_xinfo($quotedTable);").toList()
    return if (extended.isNotEmpty()) extended.filter { it.columnCount() < 7 || (it.value(6) as Number).toInt() != 1 }
    else fetch("PRAGMA $schema.table_info($quotedTable);").toList()
}

private fun sqlitePrimaryKey(columns: List<SqlRow>): List<String> = columns
    .filter { (it.value(5) as Number).toInt() > 0 }
    .sortedBy { (it.value(5) as Number).toInt() }
    .map { it.value(1) as String }

private suspend fun Database.sqliteTableInSchema(schema: String, name: String): ActualTable {
    val columnRows = sqliteColumns(schema, name)
    val primaryKey = sqlitePrimaryKey(columnRows)
    val quotedTable = dialect.quoteIdentifier(name)
    val indexRows = fetch("PRAGMA $schema.index_list($quotedTable);").toList()
    // INTEGER PRIMARY KEY DESC 和 WITHOUT ROWID 的主键都有支撑索引；尽管 table_info.notnull=0，
    // 也只有 INTEGER 的 rowid 别名才是隐式 NOT NULL。
    // INTEGER PRIMARY KEY DESC and WITHOUT ROWID primary keys have a backing index;
    // only the INTEGER rowid alias is implicitly NOT NULL despite table_info.notnull=0.
    val rowidAlias = columnRows.firstOrNull { row ->
        primaryKey == listOf(row.value(1) as String) && (row.value(2) as String).equals("INTEGER", ignoreCase = true) &&
                indexRows.all { it.columnCount() >= 4 && it.value(3) != "pk" }
    }?.value(1) as String?
    val columns = columnRows.map { row ->
        val columnName = row.value(1) as String
        val generation = when (if (row.columnCount() >= 7) (row.value(6) as Number).toInt() else 0) {
            2 -> "VIRTUAL"
            3 -> "STORED"
            else -> "NONE"
        }
        ActualColumn(columnName, row.value(2) as String, row.flag(3) == false && columnName != rowidAlias,
            generation, columnName == rowidAlias)
    }.associateBy { it.name }
    val indexes = indexRows.filterNot { it.columnCount() >= 4 && it.value(3) == "pk" }.map { index ->
        val indexName = index.value(1) as String
        val quotedIndex = dialect.quoteIdentifier(indexName)
        val extended = fetch("PRAGMA $schema.index_xinfo($quotedIndex);").toList()
        val parts = if (extended.isNotEmpty() && extended.first().columnCount() >= 6) {
            extended.filter { it.flag(5) == true }.sortedBy { (it.value(0) as Number).toInt() }
                .map { ActualIndexPart(it.value(2) as String?, it.flag(3)) }
        } else {
            fetch("PRAGMA $schema.index_info($quotedIndex);").toList().sortedBy { (it.value(0) as Number).toInt() }
                .map { ActualIndexPart(it.value(2) as String?, null) }
        }
        ActualIndex(indexName, index.flag(2)!!, parts,
            (index.columnCount() < 5 || index.flag(4) == false) && parts.all { it.column != null })
    }
    val foreignKeys = fetch("PRAGMA $schema.foreign_key_list($quotedTable);").toList().groupBy { it.value(0) }.values.map { rows ->
        val parts = rows.sortedBy { (it.value(1) as Number).toInt() }
        val first = parts.first()
        val target = first.value(2) as String
        val explicitTargets = parts.map { it.value(4) as String? }
        val targetColumns = if (explicitTargets.any { it == null }) {
            val targetPk = sqlitePrimaryKey(sqliteColumns(schema, target))
            if (targetPk.size == parts.size && explicitTargets.all { it == null }) targetPk else explicitTargets
        } else explicitTargets
        ActualForeignKey(parts.map { it.value(3) as String }, target, targetColumns,
            dialect.normalizeForeignKeyAction(first.value(5) as String), dialect.normalizeForeignKeyAction(first.value(6) as String),
            targetVisible = true, simple = true)
    }
    return ActualTable("TABLE", columns, primaryKey, indexes, foreignKeys, rowidAlias)
}
