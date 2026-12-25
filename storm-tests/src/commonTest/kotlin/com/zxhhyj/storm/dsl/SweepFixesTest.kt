package com.zxhhyj.storm.dsl


import com.zxhhyj.storm.schema.ColumnBuilder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.DataType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SweepFixesTest {

    private object Tbl : Table("t_sweep") {
        val name = varchar("name")
    }

    private object PkTbl : Table("t_sweep_pk") {
        val id = long("id").primaryKey()
        val name = varchar("name")
    }

    @Test
    fun r8_asReturnsACopyWithoutMutatingOriginal() {
        val original = Tbl.name
        assertNull(original.alias, "singleton ColumnBuilder starts with no alias")
        val aliased = original.`as`("nick")
        assertNotSame(original, aliased, "as() must return a fresh copy")
        assertEquals("nick", aliased.alias)
        assertNull(original.alias, "original column's alias must not change")
    }

    @Test
    fun r8_asChainKeepsTheLatestAlias() {
        val aliased = Tbl.name.`as`("a").`as`("b").`as`("c")
        assertEquals("c", aliased.alias)

        assertNull(Tbl.name.alias)
    }

    private object SweepColTable : Table("t_sweep_col")

    private fun <R : Any> col(
        fieldName: String,
        kotlinType: kotlin.reflect.KClass<R>,
    ): ColumnBuilder<SweepColTable, R, R> {
        return ColumnBuilder(fieldName, kotlinType, DataType.INTEGER)
    }

    @Test
    fun r11_intColumnRejectsLongOverflow() {
        val name = col<Int>("n", Int::class)
        val rs = QueryBuilder.ResultSet(mapOf("n" to Long.MAX_VALUE))
        val ex = assertFailsWith<IllegalStateException> {
            rs[name]
        }
        assertTrue("does not fit" in ex.message!!)
    }

    @Test
    fun r11_shortColumnRejectsOutOfRangeLong() {
        val name = col<Short>("n", Short::class)
        val rs = QueryBuilder.ResultSet(mapOf("n" to 100_000L))
        assertFailsWith<IllegalStateException> {
            rs[name]
        }
    }

    @Test
    fun r11_byteColumnRejectsOutOfRangeLong() {
        val name = col<Byte>("n", Byte::class)
        val rs = QueryBuilder.ResultSet(mapOf("n" to 1000L))
        assertFailsWith<IllegalStateException> {
            rs[name]
        }
    }

    @Test
    fun r11_inRangeLongReturnsExpectedInt() {
        val name = col<Int>("n", Int::class)
        val rs = QueryBuilder.ResultSet(mapOf("n" to 42L))
        val v: Int = rs[name]
        assertEquals(42, v)
    }
    @Test
    fun r10_isNullStringIsFalseForMissingKey() {
        val rs = QueryBuilder.ResultSet(mapOf("present" to null))
        assertTrue(rs.isNull("present"))
        assertFalse(rs.isNull("missing"))
        assertFalse(rs.contains("missing"))
        assertTrue(rs.contains("present"))
    }
}