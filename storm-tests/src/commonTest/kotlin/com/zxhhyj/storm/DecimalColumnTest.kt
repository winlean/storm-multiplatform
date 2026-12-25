@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 金额按精确值存储，绝不经过 `Double`。
 *
 * Amounts are stored exactly, never through a `Double`.
 */
class DecimalColumnTest : MultiDriverTest() {

    private object Line : Table("t_decimal_line") {
        val id = long("id").primaryKey().autoincrement()
        val amount = decimal("amount").notNull()
    }

    @Test
    fun decimalRoundTripsWithoutPrecisionLoss() = runOnEachDriver { driver ->
        val db = driver.openDb(
            version = 1,
            onDatabaseCreate = { createTable(Line, ifNotExists = true) },
        )
        try {
            val amounts = listOf(
                "123456.789012",
                "9223372036854775807",
                "-9223372036854775808",
                "9.223372036854775807",
                "-9.223372036854775808",
                "0.000000000000000001",
                "1.2300",
            )
            amounts.forEach { amount ->
                db.insert(Line) { this[Line.amount] = Decimal.parse(amount) }
            }

            val stored = db.form(Line).selectAll().orderBy(Line.id).toList().map { it[Line.amount] }
            assertEquals(amounts.map { Decimal.parse(it) }, stored)
            assertEquals(amounts, stored.map { it.toString() })
        } finally {
            db.close()
        }
    }

    @Test
    fun decimalArithmeticAndComparison() {
        assertEquals("3.75", (Decimal.parse("1.5") + Decimal.parse("2.25")).toString())
        assertEquals("0.75", (Decimal.parse("1.5") - Decimal.parse("0.75")).toString())
        assertEquals(0, Decimal.parse("1.50").compareTo(Decimal.parse("1.5")))
        assertEquals("1.51", Decimal.parse("1.505").round(2).toString())
    }

    @Test
    fun decimalScaleAndLiteralBounds() {
        assertEquals(Decimal.of(Long.MAX_VALUE, 0), Decimal.parse("9223372036854775807"))
        assertEquals(Decimal.of(Long.MIN_VALUE, 0), Decimal.parse("-9223372036854775808"))
        assertEquals("-9.223372036854775808", Decimal.of(Long.MIN_VALUE, Decimal.MAX_SCALE).toString())
        for (scale in 0..Decimal.MAX_SCALE) {
            for (unscaled in listOf(Long.MIN_VALUE, Long.MAX_VALUE, -1L, 0L, 1L)) {
                val decimal = Decimal.of(unscaled, scale)
                val parsed = Decimal.parse(decimal.toString())
                assertEquals(unscaled, parsed.unscaled)
                assertEquals(scale, parsed.scale)
            }
        }
        assertEquals("0.50", Decimal.parse(" +.50 ").toString())
        assertEquals("5", Decimal.parse("5.").toString())
        assertEquals("0.00", Decimal.parse("-0.00").toString())
        for (scale in listOf(Int.MIN_VALUE, -1, Decimal.MAX_SCALE + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { Decimal.of(0L, scale) }
            assertFailsWith<IllegalArgumentException> { Decimal.ZERO.round(scale) }
        }
        for (text in listOf(
            "", ".", "+", "-", "-+1", "+-1", "--1", "1.2.3", "1e2", "1 2", "١٢",
            "9223372036854775808", "-9223372036854775809", "9223372036854775807.0",
            "0.0000000000000000000",
        )) {
            assertFailsWith<IllegalArgumentException>(text) { Decimal.parse(text) }
        }
    }

    @Test
    fun decimalArithmeticChecksFinalResultAtLargerScale() {
        val max = Decimal.of(Long.MAX_VALUE, 0)
        val min = Decimal.of(Long.MIN_VALUE, 0)
        val one = Decimal.of(1L, 0)
        val minusOne = Decimal.of(-1L, 0)
        assertFailsWith<ArithmeticException> { max + one }
        assertFailsWith<ArithmeticException> { min + minusOne }
        assertFailsWith<ArithmeticException> { min - one }
        assertFailsWith<ArithmeticException> { max - minusOne }
        assertFailsWith<ArithmeticException> { Decimal.ZERO - min }
        assertFailsWith<ArithmeticException> { max + Decimal.of(0L, 1) }
        assertFailsWith<ArithmeticException> { min - Decimal.of(0L, 1) }
        assertEquals(min, min - Decimal.ZERO)
        assertEquals(Decimal.ZERO, min - min)

        val coarse = Decimal.parse("922337203685477581")
        val fine = Decimal.of(Long.MIN_VALUE, 1)
        assertEquals("0.2", (coarse + fine).toString())
        assertEquals("0.2", (fine + coarse).toString())
        assertEquals("-0.2", (Decimal.parse("-922337203685477581") - fine).toString())
        assertEquals("0.2", (fine - Decimal.parse("-922337203685477581")).toString())
        assertEquals(Long.MAX_VALUE, (coarse - Decimal.parse("0.3")).unscaled)
        assertEquals(Long.MIN_VALUE, (Decimal.parse("-922337203685477581") + Decimal.parse("0.2")).unscaled)
        assertFailsWith<ArithmeticException> { coarse - Decimal.parse("0.2") }
        assertFailsWith<ArithmeticException> { Decimal.parse("-922337203685477581") + Decimal.parse("0.1") }
    }

    @Test
    fun decimalComparisonAndHashCodeAreNumeric() {
        val ordered = listOf(
            Decimal.of(Long.MIN_VALUE, 0),
            Decimal.of(Long.MIN_VALUE, 1),
            Decimal.parse("-922337203685477580"),
            Decimal.of(Long.MIN_VALUE, Decimal.MAX_SCALE),
            Decimal.parse("-0.000000000000000001"),
            Decimal.ZERO,
            Decimal.parse("0.000000000000000001"),
            Decimal.of(Long.MAX_VALUE, Decimal.MAX_SCALE),
            Decimal.parse("922337203685477580"),
            Decimal.of(Long.MAX_VALUE, 1),
            Decimal.of(Long.MAX_VALUE, 0),
        )
        assertEquals(ordered, ordered.reversed().sorted())
        for (index in ordered.indices) {
            for (other in index + 1 until ordered.size) {
                assertTrue(ordered[index] < ordered[other])
                assertTrue(ordered[other] > ordered[index])
            }
        }
        for (representations in listOf(
            listOf("0", "-0.00", "0.000000000000000000"),
            listOf("1", "1.0", "1.000000000000000000"),
            listOf("-1.2", "-1.20", "-1.200"),
            listOf("922337203685477580", "922337203685477580.0"),
        )) {
            val values = representations.map { Decimal.parse(it) }
            assertEquals(1, values.toSet().size)
            values.forEach {
                assertEquals(0, values.first().compareTo(it))
                assertEquals(values.first().hashCode(), it.hashCode())
            }
        }
    }

    @Test
    fun decimalRoundingIsExactAndHalfAwayFromZero() {
        assertEquals("1.51", Decimal.parse("1.505").round(2).toString())
        assertEquals("-1.51", Decimal.parse("-1.505").round(2).toString())
        assertEquals("0", Decimal.parse("0.499999999999999999").round(0).toString())
        assertEquals("0", Decimal.parse("-0.499999999999999999").round(0).toString())
        assertEquals("1", Decimal.parse("0.500000000000000000").round(0).toString())
        assertEquals("-1", Decimal.parse("-0.500000000000000000").round(0).toString())
        assertEquals("-9.22337203685477581", Decimal.of(Long.MIN_VALUE, 18).round(17).toString())
        assertEquals("9.22337203685477581", Decimal.of(Long.MAX_VALUE, 18).round(17).toString())
        assertEquals("1.000000000000000000", Decimal.parse("1").round(Decimal.MAX_SCALE).toString())
        assertEquals("-922337203685477580.0", Decimal.parse("-922337203685477580").round(1).toString())
        assertFailsWith<ArithmeticException> { Decimal.of(Long.MAX_VALUE, 0).round(1) }
        assertFailsWith<ArithmeticException> { Decimal.of(Long.MIN_VALUE, 0).round(1) }
        assertFailsWith<ArithmeticException> { Decimal.parse("10").round(Decimal.MAX_SCALE) }
    }
}
