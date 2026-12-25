package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neqDistinct
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalStormApi::class)
class MySqlDecimalPredicateTest {
    private object Line : Table("t_my_decimal_predicate") {
        val id = long("id").primaryKey().autoincrement()
        val amount = decimal("amount").notNull()
        val optional = decimal("optional").nullable()
        val label = varchar("label").nullable()
    }

    @Test
    fun rendersFullRangeDecimalParameterWithoutColumnTypmod() {
        val amount = Decimal.of(Long.MAX_VALUE, 0)
        assertEquals(
            SqlFragment("CAST(? AS DECIMAL(38,18))", listOf(amount)),
            Renderer.render(MySqlDialect, SqlNode.Param(amount)),
        )
        assertEquals(
            "`t_my_decimal_predicate`.`amount` < CAST('9223372036854775807' AS DECIMAL(38,18))",
            (Line.amount lt amount).build(MySqlDialect),
        )
        val column = "`t_my_decimal_predicate`.`label`"
        assertEquals("$column <=> 'a'", (Line.label eqDistinct "a").build(MySqlDialect))
        assertEquals("NOT ($column <=> 'a')", (Line.label neqDistinct "a").build(MySqlDialect))
        assertEquals("$column IS NULL", (Line.label eqDistinct null).build(MySqlDialect))
        assertEquals("$column IS NOT NULL", (Line.label neqDistinct null).build(MySqlDialect))
    }

    @Test
    fun nativeNumericComparisonDoesNotNarrowThresholds() = runBlocking {
        MySqlEnv.assumeAvailable()
        val db = MySqlEnv.open()
        try {
            db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};")
            db.createTable(Line)
            val one = Decimal.parse("1")
            val next = Decimal.parse("1.000001")
            val ten = Decimal.parse("10")
            val threshold = Decimal.parse("1.000000000000000001")
            listOf(one, ten, next).forEach { amount -> db.insert(Line) { this[Line.amount] = amount } }

            suspend fun matching(condition: ConditionalExpression): List<Decimal> =
                db.form(Line).selectAll().where { condition }.orderBy(Line.amount).toList().map { it[Line.amount] }

            assertEquals(emptyList(), matching(Line.amount eq threshold))
            assertEquals(listOf(one, next, ten), matching(Line.amount neq threshold))
            assertEquals(listOf(one), matching(Line.amount lt threshold))
            assertEquals(listOf(next, ten), matching(Line.amount gt threshold))
            assertEquals(listOf(ten), matching(Line.amount.`in`(listOf(threshold, ten))))
            assertEquals(listOf(next), matching(Line.amount between (threshold to next)))
            assertEquals(listOf(one, next, ten), matching(Line.amount lt Decimal.of(Long.MAX_VALUE, 0)))
            assertEquals(listOf(one, next, ten), matching(Line.optional neqDistinct one))
            assertEquals(emptyList(), matching(Line.optional eqDistinct one))
            assertEquals(listOf(one, next, ten), matching(Line.optional eqDistinct null))
        } finally {
            db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};")
            db.close()
        }
    }

    @Test
    fun nativeDecimalAggregatesAndOrdinaryNullSafeComparisons() = runBlocking {
        MySqlEnv.assumeAvailable()
        val db = MySqlEnv.open()
        try {
            db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};")
            db.createTable(Line)
            val large = Decimal.parse("999999999999.999999")
            val tiny = Decimal.parse("0.000002")
            assertEquals(null, db.form(Line).selectAll().sumDecimal(Line.amount))
            db.insert(Line) { this[Line.amount] = large }
            db.insert(Line) {
                this[Line.amount] = tiny
                this[Line.label] = "a"
            }
            db.insert(Line) {
                this[Line.amount] = Decimal.ZERO
                this[Line.label] = "b"
            }
            assertEquals(Decimal.parse("1000000000000.000001"), db.form(Line).selectAll().sumDecimal(Line.amount))
            assertEquals(null, db.form(Line).selectAll().sumDecimal(Line.optional))
            assertEquals(Decimal.ZERO, db.form(Line).selectAll().min(Line.amount))
            assertEquals(large, db.form(Line).selectAll().max(Line.amount))
            assertFailsWith<UnsupportedOperationException> { db.form(Line).selectAll().sum(Line.amount) }
            assertFailsWith<UnsupportedOperationException> { db.form(Line).selectAll().avg(Line.amount) }
            assertEquals(1L, db.form(Line).selectAll().where { label eqDistinct "a" }.count())
            assertEquals(2L, db.form(Line).selectAll().where { label neqDistinct "a" }.count())
            assertEquals(1L, db.form(Line).selectAll().where { label eqDistinct null }.count())
            assertEquals(2L, db.form(Line).selectAll().where { label neqDistinct null }.count())
            assertEquals(2L, db.form(Line).selectAll().where { (label eqDistinct "a").not() }.count())
            repeat(10) { db.insert(Line) { this[Line.amount] = large } }
            assertFailsWith<IllegalArgumentException> { db.form(Line).selectAll().sumDecimal(Line.amount) }
            Unit
        } finally {
            db.execSQL("DROP TABLE IF EXISTS ${Line.tableName};")
            db.close()
        }
    }
}
