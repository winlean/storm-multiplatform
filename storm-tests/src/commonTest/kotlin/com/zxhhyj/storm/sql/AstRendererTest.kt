package com.zxhhyj.storm.sql

import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AstRendererTest {

    @Test
    fun `top-level AND does not add parens`() {
        val node = SqlNode.And(
            SqlNode.Cmp("=", SqlNode.Ident("a"), SqlNode.Param(1)),
            SqlNode.Cmp("=", SqlNode.Ident("b"), SqlNode.Param(2)),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)
        assertEquals("\"a\" = ? AND \"b\" = ?", frag.sql)
        assertEquals(listOf<Any?>(1, 2), frag.args)
    }

    @Test
    fun `OR inside AND is wrapped in parens`() {
        val node = SqlNode.And(
            SqlNode.Cmp("=", SqlNode.Ident("a"), SqlNode.Param(1)),
            SqlNode.Or(
                SqlNode.Cmp("=", SqlNode.Ident("b"), SqlNode.Param(2)),
                SqlNode.Cmp("=", SqlNode.Ident("c"), SqlNode.Param(3)),
            ),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)
        assertEquals("\"a\" = ? AND (\"b\" = ? OR \"c\" = ?)", frag.sql)
        assertEquals(listOf<Any?>(1, 2, 3), frag.args)
    }

    @Test
    fun `AND inside OR is NOT wrapped SQL precedence matches`() {

        val node = SqlNode.Or(
            SqlNode.And(
                SqlNode.Cmp("=", SqlNode.Ident("a"), SqlNode.Param(1)),
                SqlNode.Cmp("=", SqlNode.Ident("b"), SqlNode.Param(2)),
            ),
            SqlNode.And(
                SqlNode.Cmp("=", SqlNode.Ident("c"), SqlNode.Param(3)),
                SqlNode.Cmp("=", SqlNode.Ident("d"), SqlNode.Param(4)),
            ),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)
        assertEquals("\"a\" = ? AND \"b\" = ? OR \"c\" = ? AND \"d\" = ?", frag.sql)
    }

    @Test
    fun `NOT wraps its operand in parens`() {
        val node = SqlNode.Not(
            SqlNode.Cmp(">", SqlNode.Ident("age"), SqlNode.Param(10)),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)

        assertEquals("NOT (\"age\" > ?)", frag.sql)
        assertEquals(listOf<Any?>(10), frag.args)
    }

    @Test
    fun `NOT NOT emits nested parens`() {
        val node = SqlNode.Not(
            SqlNode.Not(
                SqlNode.Cmp(">", SqlNode.Ident("age"), SqlNode.Param(10)),
            ),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)
        assertEquals("NOT (NOT (\"age\" > ?))", frag.sql)
    }

    @Test
    fun `NOT AND emits parens around the AND`() {
        val node = SqlNode.Not(
            SqlNode.And(
                SqlNode.Cmp("=", SqlNode.Ident("a"), SqlNode.Param(1)),
                SqlNode.Cmp("=", SqlNode.Ident("b"), SqlNode.Param(2)),
            ),
        )
        val frag = Renderer.renderExpr(node, Renderer.Precedence.OR)
        assertEquals("NOT (\"a\" = ? AND \"b\" = ?)", frag.sql)
    }

    @Test
    fun `select with where group having order limit offset`() {
        val stmt = SelectStmt(
            distinct = false,
            columns = listOf(SelectItem(SqlNode.Ident("name")), SelectItem(SqlNode.Ident("age"))),
            from = FromClause(SqlNode.Ident("users")),
            where = SqlNode.Cmp(">", SqlNode.Ident("age"), SqlNode.Param(18)),
            groupBy = listOf(SqlNode.Ident("name")),
            having = SqlNode.Cmp(">", SqlNode.Ident("age"), SqlNode.Param(0)),
            orderBy = listOf(OrderByItem(SqlNode.Ident("name"), SortDirection.ASC)),
            limit = SqlNode.LiteralT.Integer(10L),
            offset = SqlNode.LiteralT.Integer(20L),
        )
        val frag = Renderer.renderSelect(stmt)
        assertEquals(
            "SELECT \"name\", \"age\" FROM \"users\" WHERE \"age\" > ? GROUP BY \"name\" " +
                    "HAVING \"age\" > ? ORDER BY \"name\" ASC LIMIT 10 OFFSET 20;",
            frag.sql,
        )
        assertEquals(listOf<Any?>(18, 0), frag.args)
    }

    @Test
    fun `offset only uses the dialect limit without consuming a parameter`() {
        val custom = object : Dialect by PostgreSqlDialect {
            override val name = "warehouse"
            override val offsetOnlyLimitLiteral = "ALL"
        }
        val stmt = SelectStmt(columns = listOf(SelectItem(SqlNode.Param("row"))), offset = SqlNode.Param(3))
        for ((dialect, implicitLimit) in listOf(
            SqliteDialect to " LIMIT -1",
            PostgreSqlDialect to "",
            MySqlDialect to " LIMIT 18446744073709551615",
            custom to " LIMIT ALL",
        )) {
            assertEquals(
                SqlFragment("SELECT ?$implicitLimit OFFSET ?;", listOf("row", 3)),
                Renderer.renderSelect(dialect, stmt), dialect.name,
            )
            assertEquals(
                SqlFragment("SELECT ? LIMIT ? OFFSET ?;", listOf("row", 9, 3)),
                Renderer.renderSelect(dialect, stmt.copy(limit = SqlNode.Param(9))), dialect.name,
            )
        }
    }

    @Test
    fun `ordinary and compound order by resolve quoted labels with dialect case rules`() {
        val strictLabels = object : Dialect by SqliteDialect {
            override val name = "strict-labels"
            override val quotedLabelsAreCaseSensitive = true
        }
        val base = SelectStmt(
            columns = listOf(
                SelectItem(SqlNode.Ident("price", DataType.DECIMAL), "Amount"),
                SelectItem(SqlNode.Ident("units"), "amount"),
            ),
            from = FromClause(SqlNode.Ident("items")),
        )
        val sql = "SELECT \"price\" AS \"Amount\", \"units\" AS \"amount\" FROM \"items\""
        val ordered = base.copy(orderBy = listOf(OrderByItem(SqlNode.Ident("amount"))))
        assertEquals("$sql ORDER BY \"amount\" ASC;", Renderer.renderSelect(strictLabels, ordered).sql)
        assertFailsWith<UnsupportedOperationException> { Renderer.renderSelect(SqliteDialect, ordered) }

        val compound = ordered.copy(compound = CompoundSelect(SetOp.UNION, all = true, select = base))
        assertEquals("$sql UNION ALL $sql ORDER BY 2 ASC;", Renderer.renderSelect(strictLabels, compound).sql)
        assertFailsWith<IllegalStateException> { Renderer.renderSelect(SqliteDialect, compound) }
    }

    @Test
    fun `select distinct`() {
        val stmt = SelectStmt(
            distinct = true,
            columns = listOf(SelectItem(SqlNode.Ident("name"))),
            from = FromClause(SqlNode.Ident("users")),
        )
        val frag = Renderer.renderSelect(stmt)
        assertEquals("SELECT DISTINCT \"name\" FROM \"users\";", frag.sql)
    }

    @Test
    fun `select with column alias`() {
        val stmt = SelectStmt(
            distinct = false,
            columns = listOf(SelectItem(SqlNode.Aliased(SqlNode.Ident("name"), "nickname"))),
            from = FromClause(SqlNode.Ident("users")),
        )
        val frag = Renderer.renderSelect(stmt)
        assertEquals("SELECT \"name\" AS \"nickname\" FROM \"users\";", frag.sql)
    }

    @Test
    fun `select with aggregate function`() {
        val stmt = SelectStmt(
            distinct = false,
            columns = listOf(SelectItem(SqlNode.Func("COUNT", listOf(SqlNode.Star)))),
            from = FromClause(SqlNode.Ident("users")),
        )
        val frag = Renderer.renderSelect(stmt)
        assertEquals("SELECT COUNT(*) FROM \"users\";", frag.sql)
    }

    @Test
    fun `select with IN list`() {
        val stmt = SelectStmt(
            distinct = false,
            columns = listOf(SelectItem(SqlNode.Ident("name"))),
            from = FromClause(SqlNode.Ident("users")),
            where = SqlNode.InList(
                SqlNode.Ident("id"),
                values = listOf(SqlNode.Param(1), SqlNode.Param(2), SqlNode.Param(3)),
                negated = false,
            ),
        )
        val frag = Renderer.renderSelect(stmt)
        assertEquals("SELECT \"name\" FROM \"users\" WHERE \"id\" IN (?, ?, ?);", frag.sql)
        assertEquals(listOf<Any?>(1, 2, 3), frag.args)
    }

    @Test
    fun `update statement renders SET WHERE RETURNING`() {
        val stmt = UpdateStmt(
            table = SqlNode.Ident("users"),
            sets = listOf(
                SqlNode.Ident("name") to SqlNode.Param("alice"),
                SqlNode.Ident("age") to SqlNode.Param(30),
            ),
            where = SqlNode.Cmp("=", SqlNode.Ident("id"), SqlNode.Param(7)),
            returning = listOf(SqlNode.Ident("name")),
        )
        val frag = Renderer.renderUpdate(stmt)
        assertEquals(
            "UPDATE \"users\" SET \"name\" = ?, \"age\" = ? WHERE \"id\" = ? RETURNING \"name\";",
            frag.sql,
        )
        assertEquals(listOf<Any?>("alice", 30, 7), frag.args)
    }

    @Test
    fun `delete statement`() {
        val stmt = DeleteStmt(
            table = SqlNode.Ident("users"),
            where = SqlNode.Cmp("=", SqlNode.Ident("id"), SqlNode.Param(7)),
        )
        val frag = Renderer.renderDelete(stmt)
        assertEquals("DELETE FROM \"users\" WHERE \"id\" = ?;", frag.sql)
        assertEquals(listOf<Any?>(7), frag.args)
    }

    @Test
    fun `one empty insert row uses the dialect default values syntax`() {
        val stmt = InsertStmt(
            table = SqlNode.Ident("items"),
            source = Statement.InsertSource.Values(listOf(emptyList())),
        )
        for ((dialect, sql) in listOf(
            SqliteDialect to "INSERT INTO \"items\" DEFAULT VALUES;",
            PostgreSqlDialect to "INSERT INTO \"items\" DEFAULT VALUES;",
            MySqlDialect to "INSERT INTO `items` () VALUES ();",
        )) {
            assertEquals(SqlFragment(sql, emptyList()), Renderer.renderInsert(dialect, Normalizer.normalize(stmt)))
        }
    }

    @Test
    fun `insert with on conflict do update`() {
        val stmt = InsertStmt(
            table = SqlNode.Ident("users"),
            columns = listOf(SqlNode.Ident("id"), SqlNode.Ident("name"), SqlNode.Ident("age")),
            source = Statement.InsertSource.Values(
                listOf(
                    listOf(
                        SqlNode.Param(1),
                        SqlNode.Param("alice"),
                        SqlNode.Param(30)
                    )
                )
            ),
            onConflict = OnConflictClause.DoUpdate(
                target = listOf(SqlNode.Ident("id")),
                sets = listOf(
                    SqlNode.Ident("name") to SqlNode.Param("alice"),
                    SqlNode.Ident("age") to SqlNode.Param(30),
                ),
            ),
        )
        val frag = Renderer.renderInsert(stmt)
        assertEquals(
            "INSERT INTO \"users\" (\"id\", \"name\", \"age\") VALUES (?, ?, ?) " +
                    "ON CONFLICT (\"id\") DO UPDATE SET \"name\" = ?, \"age\" = ?;",
            frag.sql,
        )
        assertEquals(listOf<Any?>(1, "alice", 30, "alice", 30), frag.args)
    }

    @Test
    fun `insert with on conflict do nothing`() {
        val stmt = InsertStmt(
            table = SqlNode.Ident("users"),
            columns = listOf(SqlNode.Ident("id"), SqlNode.Ident("name")),
            source = Statement.InsertSource.Values(
                listOf(
                    listOf(
                        SqlNode.Param(1),
                        SqlNode.Param("alice")
                    )
                )
            ),
            onConflict = OnConflictClause.DoNothing(target = listOf(SqlNode.Ident("id"))),
        )
        val frag = Renderer.renderInsert(stmt)
        assertEquals(
            "INSERT INTO \"users\" (\"id\", \"name\") VALUES (?, ?) ON CONFLICT (\"id\") DO NOTHING;",
            frag.sql,
        )
        assertEquals(listOf<Any?>(1, "alice"), frag.args)
    }

    @Test
    fun `function names are validated as plain identifiers`() {
        val frag = Renderer.renderExpr(
            SqlNode.Func("UPPER", listOf(SqlNode.Ident("name"))),
            Renderer.Precedence.OR,
        )
        assertEquals("UPPER(\"name\")", frag.sql)
    }

    @Test
    fun `malicious function name is rejected`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            Renderer.renderExpr(
                SqlNode.Func("COUNT(*) FROM users; --", listOf(SqlNode.Star)),
                Renderer.Precedence.OR,
            )
        }
        assertEquals(
            "SQL identifier contains illegal character '(' at position 5: COUNT(*) FROM users; --",
            ex.message,
        )
    }

    @Test
    fun `collation names are quoted as identifiers`() {
        val frag = Renderer.renderExpr(
            SqlNode.Collate(SqlNode.Ident("name"), "NOCASE"),
            Renderer.Precedence.OR,
        )
        assertEquals("\"name\" COLLATE \"NOCASE\"", frag.sql)
    }

    @Test
    fun `malicious collation name is neutralized by quoting`() {
        val frag = Renderer.renderExpr(
            SqlNode.Collate(SqlNode.Ident("name"), "binary; DROP TABLE users; --"),
            Renderer.Precedence.OR,
        )
        assertEquals(
            "\"name\" COLLATE \"binary; DROP TABLE users; --\"",
            frag.sql,
        )
    }
}