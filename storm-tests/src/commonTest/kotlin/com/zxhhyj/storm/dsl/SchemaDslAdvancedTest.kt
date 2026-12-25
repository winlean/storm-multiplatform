package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.schema.CheckDsl
import com.zxhhyj.storm.schema.ColumnBuilder
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.dropIndex
import com.zxhhyj.storm.schema.ddl.dropTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.DataType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaDslAdvancedTest {

    private data class DummyEntity(
        val tag: String,
        val age: Int = 0,
        val refId: Long = 0,
        val id: Long = 0
    )

    private object DummyTable : Table("t_dummy") {
        val id = long("id").primaryKey().autoincrement()
        val tag = varchar("tag")
    }

    private fun makeBaseTable(): DummyTable = DummyTable

    private object CascadeRefTable : Table("t_ref") {
        val id = long("id").primaryKey()
        val tag = varchar("tag")
    }

    private object CascadeChildTable : Table("t_child") {
        val id = long("id").primaryKey()
        val refId = long("ref_id")
            .references(
                CascadeRefTable,
                "id",
                onDelete = ForeignKeyAction.CASCADE,
                onUpdate = ForeignKeyAction.SET_NULL,
            )
        val tag = varchar("tag")
    }

    private object RestrictRefTable : Table("t_ref") {
        val id = long("id").primaryKey()
    }

    private object RestrictChildTable : Table("t_child") {
        val id = long("id").primaryKey()
        val refId = long("ref_id")
            .references(RestrictRefTable, onDelete = ForeignKeyAction.RESTRICT)
        val tag = varchar("tag")
    }

    private object PersonCheckTable : Table("t_person") {
        val id = long("id").primaryKey()
        val age = int("age").check { CheckDsl("age").gt(0) and CheckDsl("age").lt(150) }
    }

    private object ItemCheckTable : Table("t_item") {
        val id = long("id").primaryKey()
        val name = varchar("name").check { CheckDsl("name").isNotNull() }
    }

    private data class NestedDept(val id: Long = 0, val name: String = "")

    private data class NestedEmp(val name: String, val dept: NestedDept, val id: Long = 0)

    private object NestedEmpTable : Table("t_emp") {
        val id = long("id").primaryKey()
        val name = varchar("name")
        val deptId = long("dept_id")
    }

    private object MarkTable : Table("t_mark") {
        val id = long("id").primaryKey()
        val tag = varchar("tag")
    }

    @Test
    fun testDropTable() {
        assertEquals("DROP TABLE \"t_dummy\";", makeBaseTable().dropTable())
    }

    @Test
    fun testDropTableIfExists() {
        assertEquals("DROP TABLE IF EXISTS \"t_dummy\";", makeBaseTable() dropTable IfExists)
    }

    @Test
    fun testDropIndex() {
        assertEquals("DROP INDEX \"idx_t_dummy_tag\";", "idx_t_dummy_tag".dropIndex())
    }

    @Test
    fun testDropIndexIfExists() {
        assertEquals(
            "DROP INDEX IF EXISTS \"idx_t_dummy_tag\";",
            "idx_t_dummy_tag" dropIndex IfExists
        )
    }

    @Test
    fun testForeignKeyActionEnum() {
        assertEquals("NO ACTION", ForeignKeyAction.NO_ACTION.sql)
        assertEquals("RESTRICT", ForeignKeyAction.RESTRICT.sql)
        assertEquals("SET NULL", ForeignKeyAction.SET_NULL.sql)
        assertEquals("SET DEFAULT", ForeignKeyAction.SET_DEFAULT.sql)
        assertEquals("CASCADE", ForeignKeyAction.CASCADE.sql)
    }

    @Test
    fun testCreateTableWithForeignKeyOnDeleteCascade() {
        val sql = CascadeChildTable.createTable()
        assertTrue(sql.contains("REFERENCES \"t_ref\"(\"id\")"), sql)
        assertTrue(sql.contains("ON DELETE CASCADE"), sql)
        assertTrue(sql.contains("ON UPDATE SET NULL"), sql)
    }

    @Test
    fun testCreateTableWithForeignKeyOnDeleteRestrict() {
        val sql = RestrictChildTable.createTable()
        assertTrue(sql.contains("ON DELETE RESTRICT"), sql)
    }

    @Test
    fun testCheckGt() {
        assertEquals("age > 0", CheckDsl("age").gt(0).build())
    }

    @Test
    fun testCheckGte() {
        assertEquals("age >= 18", CheckDsl("age").gte(18).build())
    }

    @Test
    fun testCheckLt() {
        assertEquals("age < 150", CheckDsl("age").lt(150).build())
    }

    @Test
    fun testCheckLte() {
        assertEquals("score <= 100", CheckDsl("score").lte(100).build())
    }

    @Test
    fun testCheckEq() {
        assertEquals("status = 'active'", CheckDsl("status").eq("active").build())
    }

    @Test
    fun testCheckNeq() {
        assertEquals("status <> 'deleted'", CheckDsl("status").neq("deleted").build())
    }

    @Test
    fun testCheckLike() {

        assertEquals("email LIKE '%@%.%'", CheckDsl("email").like("%@%.%").build())
        assertEquals("name LIKE 'O''Brien%'", CheckDsl("name").like("O'Brien%").build())
    }

    @Test
    fun testCheckBetween() {
        assertEquals("level BETWEEN 1 AND 5", CheckDsl("level").between(1, 5).build())
    }

    @Test
    fun testCheckIsNull() {
        assertEquals("name IS NULL", CheckDsl("name").isNull().build())
    }

    @Test
    fun testCheckIsNotNull() {
        assertEquals("name IS NOT NULL", CheckDsl("name").isNotNull().build())
    }

    @Test
    fun testCheckAnd() {
        assertEquals(
            "(age > 0 AND age < 150)",
            (CheckDsl("age").gt(0) and CheckDsl("age").lt(150)).build()
        )
    }

    @Test
    fun testCheckOr() {
        assertEquals(
            "(status = 'active' OR status = 'pending')",
            (CheckDsl("status").eq("active") or CheckDsl("status").eq("pending")).build()
        )
    }

    @Test
    fun testCheckNot() {
        assertEquals("(NOT val > 0)", CheckDsl("val").gt(0).not().build())
    }

    @Test
    fun testCheckCombined() {
        assertEquals(
            "(NOT (age >= 18 AND age <= 65))",
            (CheckDsl("age").gte(18) and CheckDsl("age").lte(65)).not().build()
        )
    }

    @Test
    fun testCheckFormatsBoolean() {
        assertEquals("flag = 1", CheckDsl("flag").eq(true).build())
        assertEquals("flag = 0", CheckDsl("flag").eq(false).build())
    }

    @Test
    fun testCheckFormatsNull() {
        assertEquals("val IS NULL", CheckDsl("val").eq(null).build())
    }

    @Test
    fun testCheckFormatsStringEscapesQuote() {
        assertEquals("name = 'O''Brien'", CheckDsl("name").eq("O'Brien").build())
    }

    @Test
    fun testCreateTableWithCheckGt() {
        assertTrue(PersonCheckTable.createTable().contains("CHECK((age > 0 AND age < 150))"))
    }

    @Test
    fun testCreateTableWithCheckIsNotNull() {
        assertTrue(ItemCheckTable.createTable().contains("CHECK(name IS NOT NULL)"))
    }

    @Test
    fun testColumnBuilderInitialValues() {
        val tbl = makeBaseTable()
        val plain = tbl.varchar("plain")

        assertNull(plain.defaultProvider)
        assertNull(plain.save)
        assertNull(plain.restore)
        assertNull(plain.referencedTable)
        assertNull(plain.referencedColumn)
        assertNull(plain.onDelete)
        assertNull(plain.onUpdate)
        assertNull(plain.checkExpression)
        assertNull(plain.alias)
        assertFalse(plain.isPrimaryKey)
        assertFalse(plain.isAutoincrement)
        assertFalse(plain.isNull)
        assertFalse(plain.isUnique)
    }

    @Test
    fun testColumnBuilderInvoke() {
        val col = ColumnBuilder.invoke<DummyTable, String, String>("custom_field", DataType.TEXT)
        assertEquals("custom_field", col.fieldName)
        assertEquals(DataType.TEXT, col.dataType)
    }
}