package com.zxhhyj.storm.dialect.postgresql

import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * DSL 保持后端中立，由方言提供拼写：一棵表达式树、两个受支持的后端、不同的 SQL。
 *
 * The DSL stays backend-neutral while the dialect supplies the spelling:
 * one expression tree, two supported backends, different SQL.
 */
class PostgreSqlFunctionProviderTest {

    private object Item : Table("t_item") {
        val id = int("id")
        val name = varchar("name")
    }

    @Test
    fun iifBecomesCaseOnPostgreSql() {
        // `iif(...)` 这个 DSL 辅助函数所构建的节点。
        // The node the `iif(...)` DSL helper builds.
        val iifNode = SqlNode.Func(
            "IIF",
            listOf(
                SqlNode.Ident("id"),
                SqlNode.LiteralT.Text("a"),
                SqlNode.LiteralT.Text("b"),
            ),
        )

        val postgres = Renderer.renderExpr(
            PostgreSqlDialect,
            iifNode,
            Renderer.Precedence.OR,
        ).sql
        val sqlite = Renderer.renderExpr(
            SqliteDialect,
            iifNode,
            Renderer.Precedence.OR,
        ).sql

        assertTrue(postgres.contains("CASE WHEN"), postgres)
        assertFalse(postgres.contains("IIF"), postgres)
        assertTrue(sqlite.contains("IIF"), sqlite)
    }

    @Test
    fun groupConcatBecomesStringAggOnPostgreSql() {
        val node = SqlNode.Func(
            "GROUP_CONCAT",
            listOf(SqlNode.Ident("name"), SqlNode.LiteralT.Text("|")),
        )

        val postgres = Renderer.renderExpr(PostgreSqlDialect, node, Renderer.Precedence.OR).sql
        val sqlite = Renderer.renderExpr(SqliteDialect, node, Renderer.Precedence.OR).sql

        assertTrue(postgres.contains("string_agg"), postgres)
        assertFalse(postgres.contains("GROUP_CONCAT"), postgres)
        assertTrue(sqlite.contains("GROUP_CONCAT"), sqlite)
    }

    @Test
    fun groupConcatAggregateCastsValuesAndBindsSeparator() {
        assertTrue(PostgreSqlDialect.supports(SqlFeature.GroupConcat))
        val aggregate = PostgreSqlDialect.groupConcatSql("\"id\"", "|'")
        assertEquals("STRING_AGG(CAST(\"id\" AS TEXT), ?)", aggregate.sql)
        assertEquals(listOf("|'"), aggregate.args)
    }

    @Test
    fun portableFunctionsAreLeftAlone() {
        val node = SqlNode.Func("COALESCE", listOf(SqlNode.Ident("name"), SqlNode.LiteralT.Null))

        val postgres = Renderer.renderExpr(PostgreSqlDialect, node, Renderer.Precedence.OR).sql

        assertTrue(postgres.contains("COALESCE"), postgres)
    }
}
