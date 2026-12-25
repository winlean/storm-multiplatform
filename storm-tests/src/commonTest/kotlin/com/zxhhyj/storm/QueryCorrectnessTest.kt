@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.rawQuery
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.dsl.over
import com.zxhhyj.storm.dsl.rowNumber
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.CompoundSelect
import com.zxhhyj.storm.sql.Cte
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.FromClause
import com.zxhhyj.storm.sql.JoinClause
import com.zxhhyj.storm.sql.JoinKind
import com.zxhhyj.storm.sql.SelectItem
import com.zxhhyj.storm.sql.SelectStmt
import com.zxhhyj.storm.sql.SetOp
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueryCorrectnessTest : MultiDriverTest() {

    private object Left : Table("t_query_left") {
        val id = long("id").primaryKey()
        val name = varchar("name")
    }

    private object Right : Table("t_query_right") {
        val id = long("id").primaryKey()
        val leftId = long("left_id")
        val name = varchar("name").nullable()
    }

    private fun TestDriver.openQueryDb() = openDb(onDatabaseCreate = {
        createTable(Left)
        createTable(Right)
    })

    private suspend fun seed(db: ReadWriteDatabase) {
        db.transaction {
            insert(Left) {
                this[Left.id] = 11L
                this[Left.name] = "left"
            }
            insert(Left) {
                this[Left.id] = 12L
                this[Left.name] = "unmatched"
            }
            insert(Right) {
                this[Right.id] = 21L
                this[Right.leftId] = 11L
                this[Right.name] = "right"
            }
        }
    }

    @Test
    fun duplicateNaturalJoinLabelsUseProjectedColumnIdentity() = runOnEachDriver { driver ->
        val db = driver.openQueryDb()
        try {
            seed(db)
            val query = db.form(Left)
                .select(Left.id, Right.id, Left.name, Right.name)
                .leftJoin(Right) { Left.id eq Right.leftId }
                .orderBy(Left.id)
            val rows = query.toList()
            assertEquals(2, rows.size)
            val matched = rows.first()
            assertEquals(11L, matched[Left.id])
            assertEquals(21L, matched[Right.id])
            assertEquals("left", matched[Left.name])
            assertEquals("right", matched[Right.name])
            assertEquals(11L, matched["${Left.tableName}.id"])
            assertEquals(21L, matched["${Right.tableName}.id"])
            assertEquals(4, matched.values.size)
            assertFailsWith<IllegalStateException> { matched["id"] }
            assertTrue(matched.contains(Left.id))
            assertTrue(matched.contains(Right.id))
            assertFalse(matched.isNull(Right.id))

            val unmatched = rows.last()
            assertEquals(12L, unmatched[Left.id])
            assertTrue(unmatched.contains(Right.id))
            assertTrue(unmatched.isNull(Right.id))
            assertNull(unmatched.getOrNull(Right.id))
            assertNull(unmatched[Right.name])
            assertEquals(21L, query.first()[Right.id])
            assertEquals(21L, query.rows().first()[Right.id])
        } finally {
            db.close()
        }
    }

    @Test
    fun unprojectedColumnDoesNotReadAnotherTablesSameName() = runOnEachDriver { driver ->
        val db = driver.openQueryDb()
        try {
            seed(db)
            val row = db.form(Left).select(Left.id)
                .innerJoin(Right) { Left.id eq Right.leftId }
                .first()
            assertEquals(11L, row[Left.id])
            assertEquals(11L, row["id"])
            assertEquals(11L, row[Left.id.`as`("unused_alias")])
            assertFalse(row.contains(Right.id))
            assertNull(row.getOrNull(Right.id))
            assertFailsWith<IllegalStateException> { row[Right.id] }
        } finally {
            db.close()
        }
    }

    @Test
    fun explicitAliasesRemainReadableAndDuplicateAliasesFail() = runOnEachDriver { driver ->
        val db = driver.openQueryDb()
        try {
            seed(db)
            val leftId = Left.id.`as`("left_id")
            val rightId = Right.id.`as`("right_id")
            val row = db.form(Left).select(leftId, rightId)
                .innerJoin(Right) { Left.id eq Right.leftId }
                .first()
            assertEquals(11L, row[leftId])
            assertEquals(21L, row[rightId])
            assertEquals(11L, row["left_id"])
            assertEquals(21L, row["right_id"])
            assertFalse(row.contains(Left.id))
            assertFailsWith<IllegalStateException> {
                db.form(Left).select(Left.id.`as`("duplicate"), Right.id.`as`("duplicate"))
                    .innerJoin(Right) { Left.id eq Right.leftId }
                    .where { Left.id eq -1L }
                    .toList()
            }
            assertFailsWith<IllegalStateException> {
                db.form(Left).select(Left.id)
                    .selectExpr(rowNumber().over(orderBy = Left.id to SortOrder.ASC).alias("id"))
                    .toList()
            }
            assertFailsWith<IllegalStateException> {
                db.rawQuery("SELECT 1 AS duplicate, 2 AS duplicate;")
            }
            assertEquals(7L, db.rawQuery("SELECT 7 AS unique_label;").single()["unique_label"])
        } finally {
            db.close()
        }
    }

    private fun selectFrom(name: String) = SelectStmt(
        columns = listOf(SelectItem(SqlNode.LiteralT.Integer(1))),
        from = FromClause(SqlNode.Ident(name)),
    )

    private fun scalarFrom(name: String) = SqlNode.Subquery(selectFrom(name))

    @Test
    fun cteDependencyTrackingUsesDialectScopeAndNameRules() = runOnEachDriver { driver ->
        val backing = driver.openDb()
        try {
            fun references(backend: Dialect, recursive: Boolean = false, source: String = "later"): Set<String> {
                val db = object : Database by backing { override val dialect = backend }
                val nested = selectFrom("FIRST").copy(withClauses = listOf(
                    Cte("first", recursive = recursive, stmt = selectFrom(source)),
                    Cte("later", stmt = selectFrom("cte_source")),
                ))
                return db.form(Left).selectAll().orderByExpr(SqlNode.Subquery(nested)).referencedTableNames
            }
            val base = setOf(Left.tableName, "cte_source")
            val renamed = object : Dialect by SqliteDialect { override val name = "local-replica" }
            assertEquals(base, references(renamed))
            for (dialect in listOf(PostgreSqlDialect, MySqlDialect)) {
                assertEquals(base + setOf("FIRST", "later"), references(dialect), dialect.name)
            }
            assertEquals(base + "FIRST", references(PostgreSqlDialect, recursive = true))
            assertEquals(base + setOf("FIRST", "later"), references(MySqlDialect, recursive = true))
            assertEquals(base + "FIRST", references(MySqlDialect, recursive = true, source = "first"))
            assertEquals(base + setOf("FIRST", "first"), references(MySqlDialect, source = "first"))
        } finally {
            backing.close()
        }
    }

    @Test
    fun referenceAnalysisTraversesNestedStatementExpressionsAndCteScopes() = runOnEachDriver { driver ->
        val db = driver.openDb()
        try {
            val nested = SelectStmt(
                columns = listOf(SelectItem(SqlNode.Func("COALESCE", listOf(scalarFrom("projection_source"))))),
                from = FromClause(
                    SqlNode.DerivedTable(selectFrom("derived_source"), "d"),
                    joins = listOf(
                        JoinClause(JoinKind.CROSS, SqlNode.Ident("cte_second")),
                        JoinClause(JoinKind.INNER, SqlNode.Ident("join_source"), on = SqlNode.Exists(selectFrom("on_source"))),
                    ),
                ),
                where = SqlNode.InSubquery(SqlNode.QualifiedIdent(listOf("d", "id")), selectFrom("where_source")),
                groupBy = listOf(scalarFrom("group_source")),
                having = SqlNode.Case(
                    whens = listOf(SqlNode.Exists(selectFrom("having_source")) to scalarFrom("case_source")),
                    otherwise = scalarFrom("else_source"),
                ),
                orderBy = listOf(SqlNode.OrderByItem(SqlNode.FuncOver(
                    SqlNode.Func("SUM", listOf(scalarFrom("function_source"))),
                    SqlNode.WindowDef(
                        partitionBy = listOf(scalarFrom("partition_source")),
                        orderBy = listOf(SqlNode.OrderByItem(scalarFrom("window_order_source"))),
                        frame = SqlNode.FrameClause.Between(
                            SqlNode.FrameClause.Unit.ROWS,
                            SqlNode.Bound.Preceding(scalarFrom("frame_source")),
                        ),
                    ),
                ))),
                limit = scalarFrom("limit_source"),
                offset = scalarFrom("offset_source"),
                withClauses = listOf(
                    Cte("cte_first", stmt = selectFrom("cte_entity")),
                    Cte("cte_second", stmt = selectFrom("cte_first")),
                ),
                compound = CompoundSelect(SetOp.UNION, select = selectFrom("compound_source")),
            )
            val query = db.form(Left).selectAll()
            assertEquals(setOf(Left.tableName), query.referencedTableNames)
            query.orderByExpr(SqlNode.Subquery(nested))
            query.union(db.form(Right).select(Right.id, Right.name))
            assertEquals(
                setOf(
                    Left.tableName, Right.tableName, "projection_source", "derived_source", "join_source", "on_source",
                    "where_source", "group_source", "having_source", "case_source", "else_source", "function_source",
                    "partition_source", "window_order_source", "frame_source", "limit_source", "offset_source",
                    "cte_entity", "compound_source",
                ),
                query.referencedTableNames,
            )
        } finally {
            db.close()
        }
    }
}
