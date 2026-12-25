@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.schema.Column
import com.zxhhyj.storm.schema.ColumnBuilder
import com.zxhhyj.storm.sql.DataType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResultSetNullTest {

    private fun stringCol(
        fieldName: String,
        nullable: Boolean,
    ): Column<String, String> {
        val builder =
            ColumnBuilder<Nothing, String, String>(fieldName, String::class, DataType.TEXT)
        if (nullable) {
            builder.nullable()
        }
        return builder
    }

    private fun nullableStringCol(fieldName: String): Column<String?, String> =
        ColumnBuilder<Nothing, String?, String>(fieldName, String::class, DataType.TEXT)
            .nullable()

    @Test
    fun nonNullColumnWithNullValueThrows() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null))
        val name = stringCol("name", nullable = false)
        val ex = assertFailsWith<IllegalStateException> {
            rs[name]
        }
        assertEquals(
            "Column 'name' is declared non-nullable but the result set contains SQL NULL",
            ex.message?.substringBefore("."),
        )
    }

    @Test
    fun nullableColumnWithNullValueReturnsNull() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null))
        val name = nullableStringCol("name")
        val v: String? = rs[name]
        assertNull(v)
    }

    @Test
    fun nonNullColumnWithValueReturnsValue() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to "alice"))
        val name = stringCol("name", nullable = false)
        val v: String = rs[name]
        assertEquals("alice", v)
    }

    @Test
    fun getOrNullReturnsNullForNullValueEvenOnNonNullColumn() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null))
        val name = stringCol("name", nullable = false)
        val v: String? = rs.getOrNull(name)
        assertNull(v, "getOrNull should never throw, even on non-null columns")
    }

    @Test
    fun getOrNullReturnsValueForPresentValue() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to "bob"))
        val name = stringCol("name", nullable = false)
        val v: String? = rs.getOrNull(name)
        assertEquals("bob", v)
    }

    @Test
    fun getOrNullReturnsNullWhenKeyAbsent() {
        val rs = QueryBuilder.ResultSet(emptyMap<String, Any?>())
        val name = nullableStringCol("name")
        val v: String? = rs.getOrNull(name)
        assertNull(v)
    }

    @Test
    fun getResolvesByAliasBeforeFieldName() {
        val rs = QueryBuilder.ResultSet(mapOf("alias_x" to "from-alias", "field" to "from-field"))
        val name = (stringCol(
            "field",
            nullable = false
        ) as ColumnBuilder<*, String, String>).`as`("alias_x")
        val v: String = rs[name]
        assertEquals("from-alias", v)
    }

    @Test
    fun containsByColumnRefWhenKeyPresent() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to "alice"))
        val name = stringCol("name", nullable = false)
        assertTrue(rs.contains(name))
    }

    @Test
    fun containsByColumnRefWhenKeyAbsent() {
        val rs = QueryBuilder.ResultSet(emptyMap<String, Any?>())
        val name = stringCol("name", nullable = false)
        assertFalse(rs.contains(name))
    }

    @Test
    fun containsByColumnRefIsTrueEvenWhenValueIsNull() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null))
        val name = nullableStringCol("name")
        assertTrue(rs.contains(name))
    }

    @Test
    fun containsByColumnRefPrefersAliasOverFieldName() {
        val rs = QueryBuilder.ResultSet(mapOf("alias_x" to "x", "field" to "f"))
        val aliased = (stringCol(
            "field",
            nullable = false
        ) as ColumnBuilder<*, String, String>).`as`("alias_x")
        assertTrue(rs.contains(aliased))
    }

    @Test
    fun containsByColumnRefFallsBackToFieldNameWhenAliasMissing() {
        val rs = QueryBuilder.ResultSet(mapOf("field" to "f"))
        val aliased = (stringCol(
            "field",
            nullable = false
        ) as ColumnBuilder<*, String, String>).`as`("alias_x")
        assertTrue(rs.contains(aliased))
    }

    @Test
    fun containsByString() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to "alice"))
        assertTrue(rs.contains("name"))
        assertFalse(rs.contains("missing"))
    }

    @Test
    fun isNullByColumnRefWhenValueIsSqlNull() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null))
        val name = nullableStringCol("name")
        assertTrue(rs.isNull(name))
    }

    @Test
    fun isNullByColumnRefWhenKeyAbsent() {
        val rs = QueryBuilder.ResultSet(emptyMap<String, Any?>())
        val name = stringCol("name", nullable = false)
        assertTrue(rs.isNull(name))
    }

    @Test
    fun isNullByColumnRefWhenValueIsPresent() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to "alice"))
        val name = stringCol("name", nullable = false)
        assertFalse(rs.isNull(name))
    }

    @Test
    fun isNullByString() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null, "age" to 1))
        assertTrue(rs.isNull("name"))
        assertFalse(rs.isNull("age"))
        assertFalse(rs.isNull("missing"))
    }

    @Test
    fun containsAndIsNullByStringAgreeOnPresence() {
        val rs = QueryBuilder.ResultSet(mapOf("name" to null, "age" to 1))
        assertTrue(rs.contains("name") && rs.isNull("name"))
        assertTrue(rs.contains("age") && !rs.isNull("age"))
        assertFalse(rs.contains("missing"))
        assertFalse(rs.isNull("missing"))
    }

    @Test
    fun containsAndIsNullComposeToThreeWayDecision() {
        val name = stringCol("name", nullable = false)

        val withValue = QueryBuilder.ResultSet(mapOf("name" to "alice"))
        assertEquals(Presence.PROJECTED_HAS_VALUE, classify(withValue, name))

        val withNull = QueryBuilder.ResultSet(mapOf("name" to null))
        assertEquals(Presence.PROJECTED_NULL, classify(withNull, name))

        val empty = QueryBuilder.ResultSet(emptyMap<String, Any?>())
        assertEquals(Presence.NOT_PROJECTED, classify(empty, name))
    }

    private enum class Presence { NOT_PROJECTED, PROJECTED_NULL, PROJECTED_HAS_VALUE }

    private fun classify(rs: QueryBuilder.ResultSet, name: Column<*, *>): Presence = when {
        !rs.contains(name) -> Presence.NOT_PROJECTED
        rs.isNull(name) -> Presence.PROJECTED_NULL
        else -> Presence.PROJECTED_HAS_VALUE
    }
}