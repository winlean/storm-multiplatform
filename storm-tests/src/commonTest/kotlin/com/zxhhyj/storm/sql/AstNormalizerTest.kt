package com.zxhhyj.storm.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AstNormalizerTest {

    @Test
    fun `eq with null is rewritten to IsNull`() {
        val node = SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(null))
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(SqlNode.IsNull(SqlNode.Ident("x"), negated = false), normalized)
    }

    @Test
    fun `neq with null is rewritten to IsNotNull`() {
        val node = SqlNode.Cmp("<>", SqlNode.Ident("x"), SqlNode.Param(null))
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(SqlNode.IsNull(SqlNode.Ident("x"), negated = true), normalized)
    }

    @Test
    fun `eq with non-null value is left alone`() {
        val node = SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(42))
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(node, normalized)
    }

    @Test
    fun `IS NOT DISTINCT FROM null is left alone`() {

        val node = SqlNode.Cmp("IS NOT DISTINCT FROM", SqlNode.Ident("x"), SqlNode.Param(null))
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(node, normalized)
    }

    @Test
    fun `empty IN list is rewritten to literal 0`() {
        val node = SqlNode.InList(SqlNode.Ident("x"), values = emptyList(), negated = false)
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(SqlNode.LiteralT.Integer(0L), normalized)
    }

    @Test
    fun `empty NOT IN list is rewritten to literal 1`() {
        val node = SqlNode.InList(SqlNode.Ident("x"), values = emptyList(), negated = true)
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(SqlNode.LiteralT.Integer(1L), normalized)
    }

    @Test
    fun `non-empty IN list is left alone`() {
        val node = SqlNode.InList(
            SqlNode.Ident("x"),
            values = listOf(SqlNode.Param(1), SqlNode.Param(2)),
            negated = false,
        )
        val normalized = Normalizer.normalizeExpr(node)
        assertEquals(node, normalized)
    }

    @Test
    fun `normalizeExpr recurses into And children`() {

        val node = SqlNode.And(
            SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(1)),
            SqlNode.Cmp("=", SqlNode.Ident("y"), SqlNode.Param(null)),
        )
        val normalized = Normalizer.normalizeExpr(node)
        val and = assertIs<SqlNode.And>(normalized)
        assertEquals(SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(1)), and.left)
        assertEquals(SqlNode.IsNull(SqlNode.Ident("y"), negated = false), and.right)
    }

    @Test
    fun `normalizeExpr recurses into Not operand`() {
        val node = SqlNode.Not(
            SqlNode.Cmp("<>", SqlNode.Ident("x"), SqlNode.Param(null)),
        )
        val normalized = Normalizer.normalizeExpr(node)
        val not = assertIs<SqlNode.Not>(normalized)
        assertEquals(SqlNode.IsNull(SqlNode.Ident("x"), negated = true), not.operand)
    }

    @Test
    fun `leading RIGHT JOIN is rewritten as swapped LEFT JOIN`() {

        val from = FromClause(
            table = SqlNode.Ident("A"),
            joins = listOf(
                JoinClause(
                    kind = JoinKind.RIGHT,
                    table = SqlNode.Ident("B"),
                    on = SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(1)),
                ),
            ),
        )
        val normalized = Normalizer.normalizeFrom(from)
        assertEquals("B", (normalized.table as SqlNode.Ident).name)
        assertEquals(1, normalized.joins.size)
        val j = normalized.joins.first()
        assertEquals(JoinKind.LEFT, j.kind)
        assertEquals("A", (j.table as SqlNode.Ident).name)
    }

    @Test
    fun `inner LEFT JOIN after a leading RIGHT JOIN is preserved`() {
        val from = FromClause(
            table = SqlNode.Ident("A"),
            joins = listOf(
                JoinClause(
                    JoinKind.RIGHT,
                    SqlNode.Ident("B"),
                    on = SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(1))
                ),
                JoinClause(
                    JoinKind.LEFT,
                    SqlNode.Ident("C"),
                    on = SqlNode.Cmp("=", SqlNode.Ident("y"), SqlNode.Param(2))
                ),
            ),
        )
        val normalized = Normalizer.normalizeFrom(from)
        assertEquals("B", (normalized.table as SqlNode.Ident).name)
        assertEquals(2, normalized.joins.size)
        assertEquals(JoinKind.LEFT, normalized.joins[0].kind)
        assertEquals(JoinKind.LEFT, normalized.joins[1].kind)
        assertEquals("A", (normalized.joins[0].table as SqlNode.Ident).name)
        assertEquals("C", (normalized.joins[1].table as SqlNode.Ident).name)
    }

    @Test
    fun `leading LEFT JOIN is left alone`() {
        val from = FromClause(
            table = SqlNode.Ident("A"),
            joins = listOf(
                JoinClause(
                    JoinKind.LEFT,
                    SqlNode.Ident("B"),
                    on = SqlNode.Cmp("=", SqlNode.Ident("x"), SqlNode.Param(1))
                ),
            ),
        )
        val normalized = Normalizer.normalizeFrom(from)
        assertEquals("A", (normalized.table as SqlNode.Ident).name)
        assertEquals(JoinKind.LEFT, normalized.joins.first().kind)
    }
}