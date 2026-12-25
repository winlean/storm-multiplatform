@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.crud

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

object RowItemTable : Table("t_rb") {
    val id = long("id").primaryKey().autoincrement()
    val name = varchar("name")
    val quantity = int("quantity")
}

class RowBuilderTest {

    @Test
    fun testBuildEmptyRow() {
        val rb = RowBuilder<RowItemTable>()
        assertEquals(emptyMap(), rb.build())
    }

    @Test
    fun testSetColumnStoresValue() {
        val rb = RowBuilder<RowItemTable>()
        rb[RowItemTable.name] = "hello"
        rb[RowItemTable.quantity] = 7
        assertEquals(mapOf("name" to "hello", "quantity" to 7), rb.build())
    }

    @Test
    fun testSetColumnAllowsNull() {
        val rb = RowBuilder<RowItemTable>()
        val col = RowItemTable.varchar("nick").nullable()
        rb[col] = null
        assertEquals(mapOf("nick" to null), rb.build())
    }

    @Test
    fun testBuildReturnsCopy() {
        val rb = RowBuilder<RowItemTable>()
        rb[RowItemTable.name] = "alpha"
        val first = rb.build()
        rb[RowItemTable.name] = "beta"
        assertEquals("alpha", first["name"], "build() should return a snapshot")
        assertEquals("beta", rb.build()["name"])
    }

    @Test
    fun testBuilderAlsoSyntax() {
        val rb = RowBuilder<RowItemTable>().also {
            it[RowItemTable.name] = "x"
            it[RowItemTable.quantity] = 1
        }
        val built = rb.build()
        assertEquals("x", built["name"])
        assertEquals(1, built["quantity"])
    }

    @Test
    fun testRowsAreAccessibleByFieldName() {
        val rb = RowBuilder<RowItemTable>()
        rb[RowItemTable.id] = 42L
        val built = rb.build()
        assertNotNull(built["id"])
        assertEquals(42L, built["id"])
    }
}
