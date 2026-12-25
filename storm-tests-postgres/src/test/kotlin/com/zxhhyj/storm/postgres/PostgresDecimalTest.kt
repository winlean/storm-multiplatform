package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notBetween
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notIn
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

/**
 * 在具备原生数值类型的后端上处理精确金额。
 *
 * Exact amounts on a backend with a native numeric type.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresDecimalTest {

    private object Line : Table("t_pg_decimal_line") {
        val id = long("id").primaryKey().autoincrement()
        val amount = decimal("amount").notNull()
        val optional = decimal("optional").nullable()
        val label = varchar("label").nullable()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};")
            db.createTable(Line)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};") }
            db.close()
        }
    }

    @Test
    fun columnIsNumericAndRoundTripsExactly() = runBlocking {
        val amount = Decimal.parse("123456.789012")
        db.insert(Line) { this[Line.amount] = amount }

        val type = db.rawQuery(
            "SELECT data_type, numeric_precision, numeric_scale FROM information_schema.columns " +
                "WHERE table_name = '${Line.tableName}' AND column_name = 'amount';"
        ).first().values.values.toList()
        assertEquals("numeric", type[0])
        assertEquals("18", type[1].toString())
        assertEquals("6", type[2].toString())

        assertEquals(amount, db.form(Line).selectAll().first()!![Line.amount])
    }

    @Test
    fun numericColumnUsesItsOwnPrecisionScaleAndOrdering() = runBlocking {
        val amounts = listOf(
            "999999999999.999999",
            "2",
            "-999999999999.999999",
            "10",
            "0.000001",
        ).map { Decimal.parse(it) }
        amounts.forEach { amount -> db.insert(Line) { this[Line.amount] = amount } }

        val outOfColumnRange = Decimal.parse("1000000000000")
        assertFails { db.insert(Line) { this[Line.amount] = outOfColumnRange } }

        val stored = db.form(Line).selectAll().orderBy(Line.amount).toList().map { it[Line.amount] }
        assertEquals(amounts.sorted(), stored)
    }

    @Test
    fun nativeNumericColumnRoundsExtraFractionalDigitsHalfAwayFromZero() = runBlocking {
        db.insert(Line) { this[Line.amount] = Decimal.parse("0.0000005") }
        db.insert(Line) { this[Line.amount] = Decimal.parse("-0.0000005") }
        val stored = db.form(Line).selectAll().orderBy(Line.id).toList().map { it[Line.amount] }
        assertEquals(
            listOf(Decimal.parse("0.0000005").round(6), Decimal.parse("-0.0000005").round(6)),
            stored,
        )
        assertEquals(listOf("0.000001", "-0.000001"), stored.map { it.toString() })
    }

    @Test
    fun decimalPredicateParametersDoNotRoundToColumnScale() = runBlocking {
        val one = Decimal.parse("1.000000")
        val threshold = Decimal.parse("1.0000004")
        val next = Decimal.parse("1.000001")
        val ten = Decimal.parse("10")
        db.insert(Line) {
            this[Line.amount] = one
            this[Line.optional] = null
        }
        db.insert(Line) {
            this[Line.amount] = next
            this[Line.optional] = one
        }
        db.insert(Line) {
            this[Line.amount] = ten
            this[Line.optional] = ten
        }

        suspend fun matching(condition: ConditionalExpression): List<Decimal> =
            db.form(Line).selectAll().where { condition }.orderBy(Line.amount).toList().map { it[Line.amount] }

        assertEquals(emptyList(), matching(Line.amount eq threshold))
        assertEquals(listOf(one, next, ten), matching(Line.amount neq threshold))
        assertEquals(listOf(one), matching(Line.amount lt threshold))
        assertEquals(listOf(next, ten), matching(Line.amount gt threshold))
        assertEquals(listOf(next, ten), matching(Line.amount gte threshold))
        assertEquals(listOf(one), matching(Line.amount lte threshold))
        assertEquals(listOf(ten), matching(Line.amount.`in`(listOf(threshold, ten))))
        assertEquals(listOf(one, next), matching(Line.amount.notIn(listOf(threshold, ten))))
        assertEquals(listOf(next), matching(Line.amount between (threshold to next)))
        assertEquals(listOf(one, ten), matching(Line.amount notBetween (threshold..next)))
        assertEquals(listOf(next), matching(Line.amount gt Line.optional))
        assertEquals(listOf(next), matching(Line.optional lt threshold))
        assertEquals(listOf(next), matching(Line.optional eqDistinct one))
        assertEquals(listOf(one, ten), matching(Line.optional neqDistinct one))
        assertEquals(listOf(one), matching(Line.optional eq null))
        assertEquals(listOf(next, ten), matching(Line.optional neq null))
    }

    @Test
    fun nativeDecimalAggregatesAreExactAndBounded() = runBlocking {
        val large = Decimal.parse("999999999999.999999")
        val tiny = Decimal.parse("0.000002")
        assertEquals(null, db.form(Line).selectAll().sumDecimal(Line.amount))
        db.insert(Line) { this[Line.amount] = large }
        db.insert(Line) { this[Line.amount] = tiny }
        assertEquals(Decimal.parse("1000000000000.000001"), db.form(Line).selectAll().sumDecimal(Line.amount))
        assertEquals(null, db.form(Line).selectAll().sumDecimal(Line.optional))
        assertEquals(null, db.form(Line).selectAll().where { amount eq Decimal.ZERO }.sumDecimal(Line.amount))
        assertEquals(tiny, db.form(Line).selectAll().min(Line.amount))
        assertEquals(large, db.form(Line).selectAll().max(Line.amount))
        assertFailsWith<UnsupportedOperationException> { db.form(Line).selectAll().sum(Line.amount) }
        assertFailsWith<UnsupportedOperationException> { db.form(Line).selectAll().avg(Line.amount) }
        repeat(10) { db.insert(Line) { this[Line.amount] = large } }
        assertFailsWith<IllegalArgumentException> { db.form(Line).selectAll().sumDecimal(Line.amount) }
        Unit
    }

    @Test
    fun ordinaryNullSafePredicatesUseNativeOperators() = runBlocking {
        val column = "\"t_pg_decimal_line\".\"label\""
        assertEquals("$column IS NOT DISTINCT FROM 'a'", (Line.label eqDistinct "a").build(PostgreSqlDialect))
        assertEquals("$column IS DISTINCT FROM 'a'", (Line.label neqDistinct "a").build(PostgreSqlDialect))
        assertEquals("$column IS NULL", (Line.label eqDistinct null).build(PostgreSqlDialect))
        assertEquals("$column IS NOT NULL", (Line.label neqDistinct null).build(PostgreSqlDialect))
        listOf(null, "a", "b").forEach { value ->
            db.insert(Line) {
                this[Line.amount] = Decimal.ZERO
                this[Line.label] = value
            }
        }
        assertEquals(1L, db.form(Line).selectAll().where { label eqDistinct "a" }.count())
        assertEquals(2L, db.form(Line).selectAll().where { label neqDistinct "a" }.count())
        assertEquals(1L, db.form(Line).selectAll().where { label eqDistinct null }.count())
        assertEquals(2L, db.form(Line).selectAll().where { label neqDistinct null }.count())
        assertEquals(2L, db.form(Line).selectAll().where { (label eqDistinct "a").not() }.count())
    }
}
