package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.createTableAndIndex
import com.zxhhyj.storm.database.dropTable
import com.zxhhyj.storm.database.planSchemaUpdate
import com.zxhhyj.storm.database.validateSchema
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.index
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.timestamp
import com.zxhhyj.storm.schema.uuid
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class MySqlSchemaValidationTest {
    @Test
    fun storageParametersNullabilityKeysAndGeneratedColumnsAreValidated() = runBlocking {
        MySqlEnv.assumeAvailable()
        val parent = object : Table("t_my_schema_parent") { val id = long("id").primaryKey() }
        val table = object : Table("t_my_schema_detail") {
            val a = long("a").primaryKey()
            val b = long("b").primaryKey()
            val title = varchar("title").unique()
            val uid = uuid("uid")
            val total = decimal("total")
            val at = timestamp("at")
            val meta = jsonb("meta").nullable()
            val parentId = long("parent_id").references(parent, onDelete = ForeignKeyAction.CASCADE)
            val computed = long("computed").nullable().generatedAs("a + b", stored = true)
            val lookup = index("idx_my_schema_detail").column(a).column(b, IndexOrder.DESC)
        }
        val db = MySqlEnv.open()
        try {
            db.dropTable(table, ifExists = true)
            db.dropTable(parent, ifExists = true)
            db.createTable(parent)
            db.createTableAndIndex(table, ifNotExists = false)
            db.validateSchema(table)
            assertTrue(db.planSchemaUpdate(table).isEmpty)
            db.dropTable(table)
            db.execSQL("CREATE TABLE ${table.tableName} (a BIGINT, b BIGINT, title VARCHAR(30), uid CHAR(32) NOT NULL, " +
                    "total DECIMAL(18,2) NOT NULL, at DATETIME(3) NOT NULL, meta JSON, parent_id BIGINT NOT NULL, " +
                    "computed BIGINT, PRIMARY KEY (b,a), FOREIGN KEY (parent_id) REFERENCES ${parent.tableName}(id));")
            db.execSQL("CREATE INDEX idx_my_schema_detail ON ${table.tableName}(b,a);")
            db.execSQL("CREATE UNIQUE INDEX idx_my_schema_prefix ON ${table.tableName}(title(5));")
            db.execSQL("CREATE UNIQUE INDEX idx_my_schema_unmodelled ON ${table.tableName}(uid);")
            val failure = assertFailsWith<IllegalStateException> { db.validateSchema(table) }.message.orEmpty()
            for (expected in listOf("primary key", "type mismatch title", "nullability title", "type mismatch uid", "type mismatch total",
                "type mismatch at", "unique constraint missing on title", "generated column computed", "index idx_my_schema_detail", "foreign key",
                "unexpected unique index idx_my_schema_unmodelled")) {
                assertTrue(expected in failure, failure)
            }
            val plan = db.planSchemaUpdate(table)
            assertTrue(plan.statements.isEmpty(), plan.toString())
            assertTrue(plan.warnings.size >= 11, plan.toString())
        } finally {
            db.dropTable(table, ifExists = true)
            db.dropTable(parent, ifExists = true)
            db.close()
        }
    }
}
