package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.deleteAll
import com.zxhhyj.storm.database.addColumn
import com.zxhhyj.storm.database.createTableAndIndex
import com.zxhhyj.storm.database.dropIndex
import com.zxhhyj.storm.database.dropTable
import com.zxhhyj.storm.database.planSchemaUpdate
import com.zxhhyj.storm.database.validateSchema
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.ddl.addColumn
import com.zxhhyj.storm.schema.ddl.createIndex
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.dropIndex
import com.zxhhyj.storm.schema.index
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.ColumnDef
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.Statement
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class MySqlDialectTest {

    private class IndexedTable : Table("t_my_dialect_ddl") {
        val id = long("id").primaryKey()
        val name = varchar("select")
        val lookup = index("idx_lookup").column(name)
    }

    @Test
    fun indexDdlUsesCommonMySqlAndMariaDbSyntax() {
        val table = IndexedTable()
        assertEquals(
            listOf("CREATE INDEX `idx_lookup` ON `t_my_dialect_ddl` (`select`);"),
            table.createIndex(dialect = MySqlDialect),
        )
        assertFailsWith<IllegalArgumentException> { table.createIndex(ifNotExists = true, dialect = MySqlDialect) }
        assertFailsWith<IllegalArgumentException> { "idx_lookup".dropIndex(dialect = MySqlDialect) }
        assertFailsWith<IllegalArgumentException> { "idx_lookup".dropIndex(table, ifExists = true, dialect = MySqlDialect) }
        assertEquals(
            "DROP INDEX `idx_lookup` ON `t_my_dialect_ddl`;",
            "idx_lookup".dropIndex(table, dialect = MySqlDialect),
        )
        assertFailsWith<IllegalArgumentException> {
            Renderer.render(MySqlDialect, Statement.CreateIndexStmt("idx", "t", ifNotExists = true))
        }
        assertFailsWith<IllegalArgumentException> {
            Renderer.render(MySqlDialect, Statement.DropIndexStmt("idx"))
        }
    }

    @Test
    fun addColumnAndAstRenderingUseActiveDialectTypes() {
        val table = IndexedTable()
        val column = table.varchar("from").nullable()
        assertEquals(
            "ALTER TABLE `t_my_dialect_ddl` ADD COLUMN `from` VARCHAR(255);",
            table.addColumn(column, dialect = MySqlDialect),
        )
        val stmt = Statement.AlterTableStmt(
            table.tableName,
            com.zxhhyj.storm.sql.AlterAction.AddColumn(ColumnDef("from", DataType.TEXT)),
        )
        assertEquals(
            "ALTER TABLE `t_my_dialect_ddl` ADD COLUMN `from` VARCHAR(255);",
            Renderer.render(MySqlDialect, stmt).sql,
        )
    }

    @Test
    fun foreignKeysAreDeclaredAtTableLevelRatherThanIgnoredInlineReferences() {
        val target = object : Table("parent") { val id = long("id").primaryKey() }
        val child = object : Table("child") { val parent = long("parent_id").references(target) }
        val sql = child.createTable(dialect = MySqlDialect)
        assertTrue("FOREIGN KEY (`parent_id`) REFERENCES `parent`(`id`)" in sql, sql)
    }

    @Test
    fun groupConcatSeparatorUsesSafeUtf8HexLiteral() {
        val aggregate = MySqlDialect.groupConcatSql("`id`", "'\\雪")
        assertEquals("GROUP_CONCAT(`id` SEPARATOR X'275ce99baa')", aggregate.sql)
        assertTrue(aggregate.args.isEmpty())
        assertEquals("GROUP_CONCAT(`id` SEPARATOR X'')", MySqlDialect.groupConcatSql("`id`", "").sql)
    }

    @Test
    fun metadataUsesNativeStorageTypesRatherThanLogicalTypes() {
        assertTrue(MySqlDialect.matchesColumnType(DataType.BOOLEAN, "tinyint"))
        assertTrue(MySqlDialect.matchesColumnType(DataType.UUID, "char(36)"))
        assertTrue(MySqlDialect.matchesColumnType(DataType.TIMESTAMP, "datetime(6)"))
        assertTrue(MySqlDialect.matchesColumnType(DataType.DECIMAL, "decimal(18,6)"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.UUID, "char(32)"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.DECIMAL, "decimal(18,2)"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.TEXT, "varchar(30)"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.INTEGER, "int"))
        assertTrue(MySqlDialect.matchesColumnType(DataType.JSON, "json"))
        assertTrue(MySqlDialect.matchesColumnType(DataType.JSON, "mariadb longtext"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.JSON, "longtext"))
        assertFalse(MySqlDialect.matchesColumnType(DataType.UUID, "int"))
    }

    @Test
    fun ddlExtensionsAndDeleteAllUseTheServerDialect() = runBlocking {
        MySqlEnv.assumeAvailable()
        val db = MySqlEnv.open()
        val table = IndexedTable()
        try {
            db.dropTable(table, ifExists = true)
            assertFailsWith<IllegalArgumentException> { db.createTableAndIndex(table) }
            val missingTable = db.planSchemaUpdate(table)
            assertEquals(2, missingTable.statements.size)
            assertTrue(missingTable.statements.first().startsWith("CREATE TABLE"))
            assertTrue(missingTable.statements.last().startsWith("CREATE INDEX"))
            db.createTableAndIndex(table, ifNotExists = false)
            val indexQuery = "SELECT index_name FROM information_schema.statistics " +
                    "WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?"
            val args = listOf(table.tableName, "idx_lookup")
            assertEquals(1, db.fetch(indexQuery, args).count())
            db.dropIndex(table, "idx_lookup")
            assertEquals(0, db.fetch(indexQuery, args).count())

            db.addColumn(table, table.varchar("from").nullable())
            assertFailsWith<IllegalStateException> { db.validateSchema(table) }
            val missingIndex = db.planSchemaUpdate(table)
            assertTrue(missingIndex.warnings.isEmpty(), missingIndex.toString())
            assertEquals(listOf("CREATE INDEX `idx_lookup` ON `t_my_dialect_ddl` (`select`);"), missingIndex.statements)
            db.execSQL(missingIndex.statements.single())
            db.validateSchema(table)
            assertTrue(db.planSchemaUpdate(table).isEmpty)
            db.execSQL("INSERT INTO `t_my_dialect_ddl` (`id`, `select`) VALUES (1, 'value');")
            assertEquals(1L, db.deleteAll(table))
        } finally {
            db.dropTable(table, ifExists = true)
            db.close()
        }
    }
}
