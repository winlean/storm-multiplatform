@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNull
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notBetween
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notIn
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.dsl.coalesce
import com.zxhhyj.storm.dsl.over
import com.zxhhyj.storm.dsl.rowNumber
import com.zxhhyj.storm.dsl.sumOver
import com.zxhhyj.storm.schema.Decimal
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.decimal
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DecimalSqlTest : MultiDriverTest() {
    private object Values : Table("t_decimal_sql") {
        val id = long("id").primaryKey().autoincrement()
        val amount = decimal("amount").notNull()
        val optional = decimal("optional").nullable()
        val label = varchar("label").nullable()
    }

    private object NativeNumericDialect : Dialect {
        override val name = "test_numeric"
        override fun decimalParameterCastType(): String = "NUMERIC"
        override fun nullSafeComparison(left: SqlNode, right: SqlNode, negated: Boolean): SqlNode =
            SqlNode.Cmp(if (negated) "IS DISTINCT FROM" else "IS NOT DISTINCT FROM", left, right)
        override fun columnType(type: DataType): String =
            if (type == DataType.DECIMAL) "NUMERIC(18,6)" else super.columnType(type)
    }

    @Test
    fun nativeDecimalPredicatesCastWithoutNarrowingOperands() {
        val lower = Decimal.parse("1.0000004")
        val upper = Decimal.parse("1.000001")
        val castLower = "CAST('1.0000004' AS NUMERIC)"
        val castUpper = "CAST('1.000001' AS NUMERIC)"
        val amount = "\"t_decimal_sql\".\"amount\""
        val optional = "\"t_decimal_sql\".\"optional\""
        val cases = listOf(
            (Values.amount eq lower) to "$amount = $castLower",
            (Values.amount neq lower) to "$amount <> $castLower",
            (Values.amount gt lower) to "$amount > $castLower",
            (Values.optional gte lower) to "$optional >= $castLower",
            (Values.amount lt upper) to "$amount < $castUpper",
            (Values.optional lte upper) to "$optional <= $castUpper",
            (Values.amount gt Values.optional) to "$amount > $optional",
            (Values.optional lt Values.amount) to "$optional < $amount",
            Values.amount.`in`(listOf(lower, upper)) to "$amount IN ($castLower, $castUpper)",
            Values.amount.notIn(listOf(lower, upper)) to "$amount NOT IN ($castLower, $castUpper)",
            (Values.amount between (lower to upper)) to "$amount BETWEEN $castLower AND $castUpper",
            (Values.optional notBetween (lower..upper)) to "$optional NOT BETWEEN $castLower AND $castUpper",
            (Values.optional between (Values.amount to Values.amount)) to "$optional BETWEEN $amount AND $amount",
            (Values.optional eqDistinct lower) to "$optional IS NOT DISTINCT FROM $castLower",
            (Values.optional neqDistinct lower) to "$optional IS DISTINCT FROM $castLower",
            (Values.optional eq null) to "$optional IS NULL",
            (Values.optional neq null) to "$optional IS NOT NULL",
        )
        cases.forEach { (condition, expected) ->
            assertEquals(expected, condition.build(NativeNumericDialect))
        }

        val node = SqlNode.Cmp("=", SqlNode.Ident("amount", DataType.DECIMAL), SqlNode.Param(lower))
        assertEquals(
            SqlFragment("\"amount\" = CAST(? AS NUMERIC)", listOf(lower)),
            Renderer.render(NativeNumericDialect, Normalizer.normalizeExpr(node)),
        )
        assertEquals(
            SqlFragment("CAST(? AS TEXT)", listOf(lower)),
            Renderer.render(SqlNode.Param(lower, DataType.DECIMAL)),
        )
        assertEquals(
            SqlFragment("CAST(? AS NUMERIC)", listOf(lower)),
            Renderer.render(NativeNumericDialect, SqlNode.Cast(SqlNode.Param(lower), DataType.DECIMAL)),
        )
        val typedAmount = SqlNode.Ident("amount", DataType.DECIMAL)
        val window = SqlNode.FuncOver(
            SqlNode.Func("SUM", listOf(typedAmount)),
            SqlNode.WindowDef(
                partitionBy = listOf(typedAmount),
                orderBy = listOf(SqlNode.OrderByItem(typedAmount)),
                frame = SqlNode.FrameClause.Between(
                    SqlNode.FrameClause.Unit.ROWS,
                    SqlNode.Bound.UnboundedPreceding,
                    SqlNode.Bound.CurrentRow,
                ),
            ),
        )
        assertEquals(
            "SUM(\"amount\") OVER (PARTITION BY \"amount\" ORDER BY \"amount\" ASC ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)",
            Renderer.render(NativeNumericDialect, window).sql,
        )
    }

    @Test
    fun sqliteRejectsTypedDecimalComparisonsButAllowsExactRoundTripsAndNullChecks() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(Values) })
        try {
            val one = Decimal.parse("1.00")
            val two = Decimal.parse("2.00")
            val threshold = Decimal.parse("1.000000000000000001")
            db.insert(Values) {
                this[Values.amount] = one
                this[Values.optional] = null
            }
            db.insert(Values) {
                this[Values.amount] = two
                this[Values.optional] = one
            }
            val conditions = listOf(
                Values.amount eq threshold,
                Values.amount neq one,
                Values.amount gt one,
                Values.optional gte one,
                Values.amount lt two,
                Values.optional lte two,
                Values.amount eq Values.amount,
                Values.amount gt Values.optional,
                Values.amount.`in`(listOf(one, two)),
                Values.amount.notIn(listOf(one, two)),
                Values.amount between (one to two),
                Values.optional notBetween (one..two),
                Values.optional between (Values.amount to Values.amount),
                Values.optional eqDistinct one,
                Values.optional neqDistinct one,
                coalesce(Values.optional, one) eq one,
            )
            conditions.forEach { condition ->
                assertFailsWith<UnsupportedOperationException> {
                    db.form(Values).selectAll().where { condition }.toList()
                }
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).selectAll().where { amount.`in`(db.form(Values).select(Values.amount)) }.toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.update(Values).set { this[Values.amount] = two }.where { amount eq one }.execute()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.delete(Values).where { amount eq one }.execute()
            }
            assertEquals(listOf("1.00", "2.00"), db.form(Values).selectAll().orderBy(Values.id).toList().map { it[Values.amount].toString() })
            assertEquals(1L, db.form(Values).selectAll().where { optional eq null }.count())
            assertEquals(1L, db.form(Values).selectAll().where { optional neqDistinct null }.count())
            assertEquals(1L, db.form(Values).selectAll().where { optional.isNull() }.count())
            assertEquals(0L, db.form(Values).selectAll().where { amount.`in`(emptyList()) }.count())
            assertEquals(2L, db.form(Values).selectAll().where { amount.notIn(emptyList()) }.count())
            assertEquals(1L, db.form(Values).selectAll().countColumn(Values.optional))
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteOrdinaryNullSafeComparisonRemainsNullSafe() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(Values) })
        try {
            val label = "\"t_decimal_sql\".\"label\""
            assertEquals("$label IS 'a'", (Values.label eqDistinct "a").build())
            assertEquals("$label IS NOT 'a'", (Values.label neqDistinct "a").build())
            assertEquals("$label IS NULL", (Values.label eqDistinct null).build())
            assertEquals("$label IS NOT NULL", (Values.label neqDistinct null).build())
            listOf(null, "a", "b").forEach { value ->
                db.insert(Values) {
                    this[Values.amount] = Decimal.ZERO
                    this[Values.label] = value
                }
            }
            assertEquals(1L, db.form(Values).selectAll().where { Values.label eqDistinct "a" }.count())
            assertEquals(2L, db.form(Values).selectAll().where { Values.label neqDistinct "a" }.count())
            assertEquals(1L, db.form(Values).selectAll().where { Values.label eqDistinct null }.count())
            assertEquals(2L, db.form(Values).selectAll().where { Values.label neqDistinct null }.count())
            assertEquals(2L, db.form(Values).selectAll().where { (Values.label eqDistinct "a").not() }.count())
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteRejectsTypedDecimalOrderingGroupingAndAggregation() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(Values) })
        try {
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).selectAll().orderBy(Values.amount).toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).selectAll()
                    .selectExpr(rowNumber().over(orderBy = Values.amount to SortOrder.ASC).alias("rn"))
                    .toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).selectAll()
                    .selectExpr(rowNumber().over(partitionBy = Values.amount).alias("rn"))
                    .toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).selectAll().selectExpr(sumOver(Values.amount).over().alias("total")).toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).select(Values.amount).groupBy(Values.amount).toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).select(Values.amount, distinct = true).toList()
            }
            assertFailsWith<UnsupportedOperationException> {
                db.form(Values).select(Values.amount).union(db.form(Values).select(Values.amount)).toList()
            }
            assertEquals(emptyList(), db.form(Values).select(Values.amount).unionAll(db.form(Values).select(Values.amount)).toList())
            assertFailsWith<UnsupportedOperationException> { db.form(Values).selectAll().sum(Values.amount) }
            assertFailsWith<UnsupportedOperationException> { db.form(Values).selectAll().avg(Values.amount) }
            assertFailsWith<UnsupportedOperationException> { db.form(Values).selectAll().min(Values.amount) }
            assertFailsWith<UnsupportedOperationException> { db.form(Values).selectAll().max(Values.amount) }
            assertFailsWith<UnsupportedOperationException> { db.form(Values).selectAll().sumDecimal(Values.optional) }
        } finally {
            db.close()
        }
    }
}
