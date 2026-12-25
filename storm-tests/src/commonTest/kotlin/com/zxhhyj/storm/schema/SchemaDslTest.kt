package com.zxhhyj.storm.schema

import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.addColumn
import com.zxhhyj.storm.schema.ddl.createIndex
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.createTableAndIndex
import com.zxhhyj.storm.sql.DataType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaDslTest {

    private data class UserEntity(val name: String, val age: Int, val id: Long = 0)

    private class TestUserTable : Table("t_user") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val age = int("age")
    }

    private fun makeUserTable(): TestUserTable = TestUserTable()

    private data class ProfileEntity(val nick: String, val id: Long = 0)

    private class TestProfileTable : Table("t_profile") {
        val id = long("id").primaryKey().autoincrement()
        val nick = varchar("nick").unique().nullable()
    }

    private fun makeProfileTable(): TestProfileTable = TestProfileTable()

    private data class NoteEntity(
        val body: String,
        val score: Int,
        val flag: Boolean,
        val id: Long = 0
    )

    private class TestNoteTable : Table("t_note") {
        val id = long("id").primaryKey().autoincrement()
        val body = varchar("body")
        val score = int("score").default(0)
        val flag = boolean("flag")
    }

    private fun makeNoteTable(): TestNoteTable = TestNoteTable()

    @Test
    fun testTableName() {
        val tbl = makeUserTable()
        assertEquals("t_user", tbl.tableName)
    }

    @Test
    fun testColumnsCount() {
        val tbl = makeUserTable()
        assertEquals(3, tbl.columns.size)
        assertTrue(tbl.columns.containsKey("id"))
        assertTrue(tbl.columns.containsKey("name"))
        assertTrue(tbl.columns.containsKey("age"))
    }

    @Test
    fun testColumnMetadata() {
        val tbl = makeUserTable()
        val idColumn = tbl.columns["id"]!!
        assertEquals("id", idColumn.fieldName)
        assertEquals(DataType.INTEGER, idColumn.dataType)
        assertTrue(idColumn.isPrimaryKey)
        assertTrue(idColumn.isAutoincrement)
        assertFalse(idColumn.isNull)
    }

    @Test
    fun testColumnAlias() {
        val tbl = makeUserTable()
        val aliased = tbl.varchar("display").`as`("user_name")
        assertEquals("user_name", aliased.alias)
        assertEquals("display", aliased.fieldName)
    }

    @Test
    fun testColumnNullable() {
        val tbl = makeUserTable()
        val nullable = tbl.varchar("middle_name").nullable()
        assertTrue(nullable.isNull)
    }

    @Test
    fun testColumnUnique() {
        val tbl = makeUserTable()
        val unique = tbl.varchar("email").unique()
        assertTrue(unique.isUnique)
        assertFalse(unique.isPrimaryKey)
    }

    @Test
    fun testColumnDefault() {
        val tbl = makeUserTable()
        val def = tbl.int("count").default(42)
        val provider: Any? = def.defaultProvider
        assertNotNull(provider)
        @Suppress("UNCHECKED_CAST")
        val fn = provider as () -> String
        assertEquals("42", fn())
    }

    @Test
    fun testColumnReferences() {
        val tbl = makeUserTable()
        val ref = tbl.long("profile_id").references(makeProfileTable(), "id")
        assertEquals("t_profile", ref.referencedTable)
        assertEquals("id", ref.referencedColumn)
    }

    @Test
    fun testCreateTableSql() {
        val sql = makeUserTable().createTable()
        assertTrue(
            sql.startsWith("CREATE TABLE \"t_user\""),
            "Should start with CREATE TABLE \"t_user\", was: $sql"
        )
        assertTrue(
            sql.contains("\"id\" INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT"),
            "id clause: $sql"
        )
        assertTrue(sql.contains("\"name\" TEXT NOT NULL"), "name clause: $sql")
        assertTrue(sql.contains("\"age\" INTEGER NOT NULL"), "age clause: $sql")
    }

    @Test
    fun testcreateTable() {
        val sql = makeUserTable() createTable IfNotExists
        assertTrue(sql.contains("IF NOT EXISTS \"t_user\""))
    }

    @Test
    fun testCreateTableWithUniqueIndex() {
        val sqls = makeProfileTable() createTableAndIndex IfNotExists
        assertEquals(2, sqls.size)
        assertTrue(sqls[0].contains("CREATE TABLE IF NOT EXISTS \"t_profile\""))
        assertTrue(
            sqls[1].contains("CREATE UNIQUE INDEX IF NOT EXISTS \"idx_t_profile_nick\""),
            "Should create index for unique non-PK column",
        )
    }

    private object IndexedUserTable : Table("t_indexed_user") {
        val id = long("id").primaryKey().autoincrement()
        val email = varchar("email").notNull()
        val name = varchar("name").notNull()
        val age = int("age").notNull()

        @Suppress("unused")
        private val idxEmail = index("idx_t_indexed_user_email").column(email).unique()

        @Suppress("unused")
        private val idxNameAge = index("idx_t_indexed_user_name_age")
            .column(name, IndexOrder.DESC)
            .column(age)
    }

    @Test
    fun testDeclaredCompositeIndex() {
        val sqls = IndexedUserTable createIndex IfNotExists
        assertEquals(2, sqls.size)
        assertEquals(
            "CREATE UNIQUE INDEX IF NOT EXISTS \"idx_t_indexed_user_email\" " +
                    "ON \"t_indexed_user\" (\"email\");",
            sqls[0],
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS \"idx_t_indexed_user_name_age\" " +
                    "ON \"t_indexed_user\" (\"name\" DESC, \"age\");",
            sqls[1],
        )
    }

    @Test
    fun testCreateTableAndIndexIncludesDeclaredIndexes() {
        val sqls = IndexedUserTable createTableAndIndex IfNotExists
        assertEquals(3, sqls.size)
        assertTrue(sqls[0].contains("CREATE TABLE IF NOT EXISTS \"t_indexed_user\""))
        assertTrue(sqls[1].contains("idx_t_indexed_user_email"))
        assertTrue(sqls[2].contains("idx_t_indexed_user_name_age"))
    }

    @Test
    fun testColumnIndexAliasMatchesArkTsEntryPoint() {
        val tbl = makeUserTable()
        val email = tbl.varchar("search_email")
        tbl.columnIndex("idx_search_email").column(email)
        val sql = tbl createIndex IfNotExists
        assertEquals(
            listOf(
                "CREATE INDEX IF NOT EXISTS \"idx_search_email\" ON \"t_user\" (\"search_email\");"
            ),
            sql,
        )
    }

    @Test
    fun testIndexRejectsDuplicateColumns() {
        val tbl = makeUserTable()
        val email = tbl.varchar("dup_email")
        assertFailsWith<IllegalArgumentException> {
            tbl.index("idx_dup").column(email).column(email)
            tbl createIndex IfNotExists
        }
    }

    @Test
    fun testIndexRequiresAtLeastOneColumn() {
        val tbl = makeUserTable()
        assertFailsWith<IllegalArgumentException> {
            tbl.index("idx_empty")
            tbl createIndex IfNotExists
        }
    }

    @Test
    fun testAlterTableAddColumn() {
        val tbl = makeUserTable()
        val newCol = tbl.varchar("email").nullable()
        val sql = tbl addColumn newCol
        assertEquals("ALTER TABLE \"t_user\" ADD COLUMN \"email\" TEXT;", sql)
    }

    @Test
    fun testDefaultValueInCreateTable() {
        val sql = makeNoteTable().createTable()
        assertTrue(
            sql.contains("DEFAULT 0"),
            "should include default without quotes for INTEGER, was: $sql"
        )
    }

    @Test
    fun testBooleanColumnHasBooleanDataType() {
        val flag = makeNoteTable().columns["flag"]!!
        // 现在领域值和存储值都是 Boolean；SQLite 经由驱动存 0/1，
        // PostgreSQL 则用真正的 BOOLEAN 列。
        // The domain and the storage value are both Boolean now; SQLite stores 0/1
        // through its driver, PostgreSQL through a real BOOLEAN column.
        assertEquals(DataType.BOOLEAN, flag.dataType)
        assertNull(flag.save)
        assertNull(flag.restore)
    }

    @Test
    fun testTableColumnOrder() {
        val names = makeUserTable().columns.keys.toList()
        assertEquals(listOf("id", "name", "age"), names)
    }

    @Test
    fun testDataTypeEnum() {
        assertEquals(10, DataType.entries.size)
        assertTrue(DataType.entries.contains(DataType.NULL))
        assertTrue(DataType.entries.contains(DataType.INTEGER))
        assertTrue(DataType.entries.contains(DataType.REAL))
        assertTrue(DataType.entries.contains(DataType.TEXT))
        assertTrue(DataType.entries.contains(DataType.BLOB))
        assertTrue(DataType.entries.contains(DataType.BOOLEAN))
        assertTrue(DataType.entries.contains(DataType.JSON))
        assertTrue(DataType.entries.contains(DataType.TIMESTAMP))
        assertTrue(DataType.entries.contains(DataType.UUID))
        assertTrue(DataType.entries.contains(DataType.DECIMAL))
    }

    @Test
    fun testColumnBuilderDefaultsAreFalse() {
        val tbl = makeUserTable()
        val plain = tbl.varchar("plain")
        assertFalse(plain.isPrimaryKey)
        assertFalse(plain.isAutoincrement)
        assertFalse(plain.isNull)
        assertFalse(plain.isUnique)
        assertNull(plain.defaultProvider)
        assertNull(plain.save)
        assertNull(plain.restore)
        assertNull(plain.referencedTable)
        assertNull(plain.alias)
    }

    private data class BlobEntity(val data: ByteArray, val id: Long = 0) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as BlobEntity

            if (id != other.id) return false
            if (!data.contentEquals(other.data)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + data.contentHashCode()
            return result
        }
    }

    private class TestBlobTable : Table("t_blob") {
        val id = long("id").primaryKey()
        val data = blob("data")
    }

    private fun makeBlobTable(): TestBlobTable = TestBlobTable()

    private object TextDefaultTable : Table("t_text_default") {
        val id = long("id").primaryKey()
        val label = varchar("label").default("hello")
    }

    @Test
    fun testCreateTableDefaultForText() {
        val sql = TextDefaultTable.createTable()
        assertTrue(sql.contains("DEFAULT 'hello'"), "TEXT default should be quoted, was: $sql")
    }

    private enum class TestStatus { DRAFT, PUBLISHED }

    private object EnumTable : Table("t_enum") {
        val status = enum("status", TestStatus::class).notNull()
    }

    @Test
    fun testEnumColumnUsesTextAndTransform() {
        val column = EnumTable.status
        assertEquals(DataType.TEXT, column.dataType)
        assertNotNull(column.save)
        assertNotNull(column.restore)
        assertEquals("PUBLISHED", column.save!!(TestStatus.PUBLISHED))
        assertEquals(TestStatus.DRAFT, column.restore!!("DRAFT"))
    }

    @Test
    fun testEnumColumnCreateTableSql() {
        val sql = EnumTable.createTable()
        assertTrue(sql.contains("\"status\" TEXT NOT NULL"), "enum DDL: $sql")
    }

}

private data class DummyEntity(val tag: String, val id: Long = 0)