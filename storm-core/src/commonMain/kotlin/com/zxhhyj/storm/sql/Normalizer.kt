package com.zxhhyj.storm.sql

/** 把语句重写成渲染器所期望的规范形式。 Rewrites statements into the canonical form the renderers expect. */
public object Normalizer {

    /**
     * 把 [stmt] 及其嵌套节点重写成渲染器所期望的规范形式。
     *
     * Rewrites [stmt] and its nested nodes into the canonical form renderers expect.
     */
    public fun normalize(stmt: Statement): Statement = normalizeInternal(stmt)

    /** 规范化 `SELECT` 语句。 Normalizes a `SELECT` statement. */
    public fun normalize(stmt: SelectStmt): SelectStmt = normalizeInternal(stmt) as SelectStmt
    /** 规范化 `INSERT` 语句。 Normalizes an `INSERT` statement. */
    public fun normalize(stmt: InsertStmt): InsertStmt = normalizeInternal(stmt) as InsertStmt
    /** 规范化 `UPDATE` 语句。 Normalizes an `UPDATE` statement. */
    public fun normalize(stmt: UpdateStmt): UpdateStmt = normalizeInternal(stmt) as UpdateStmt
    /** 规范化 `DELETE` 语句。 Normalizes a `DELETE` statement. */
    public fun normalize(stmt: DeleteStmt): DeleteStmt = normalizeInternal(stmt) as DeleteStmt

    private fun normalizeInternal(stmt: Statement): Statement = when (stmt) {
        is Statement.SelectStmt -> normalizeSelect(stmt)
        is Statement.InsertStmt -> normalizeInsert(stmt)
        is Statement.UpdateStmt -> normalizeUpdate(stmt)
        is Statement.DeleteStmt -> normalizeDelete(stmt)
        is Statement.Cte -> stmt.copy(stmt = normalizeSelect(stmt.stmt))
        is Statement.CreateTableStmt -> stmt.copy(
            columns = stmt.columns.map { normalizeColumnDef(it) },
            primaryKeys = stmt.primaryKeys.map { normalizeExpr(it) },
            uniqueKeys = stmt.uniqueKeys.map { cols -> cols.map { normalizeExpr(it) } },
            checkConstraints = stmt.checkConstraints.map { normalizeExpr(it) },
        )

        is Statement.CreateIndexStmt -> stmt.copy(
            columns = stmt.columns.map { normalizeIndexedColumn(it) },
            whereExpr = stmt.whereExpr?.let { normalizeExpr(it) },
        )

        is Statement.CreateViewStmt -> stmt.copy(select = normalizeSelect(stmt.select))
        is Statement.CreateTriggerStmt -> stmt.copy(
            whenExpr = stmt.whenExpr?.let { normalizeExpr(it) },
            body = stmt.body.map { normalizeInternal(it) },
        )

        is Statement.ExplainStmt -> stmt.copy(inner = normalizeInternal(stmt.inner))
        else -> stmt
    }

    private fun normalizeSelect(stmt: Statement.SelectStmt): Statement.SelectStmt {
        if (stmt.columns.isEmpty()) {
            require(stmt.from != null) {
                "SELECT without a column list must have a FROM clause"
            }
        }
        return stmt.copy(
            columns = stmt.columns.map { it.copy(expr = normalizeExpr(it.expr)) },
            from = stmt.from?.let { normalizeFrom(it) },
            where = stmt.where?.let { normalizeExpr(it) },
            groupBy = stmt.groupBy.map { normalizeExpr(it) },
            having = stmt.having?.let { normalizeExpr(it) },
            orderBy = stmt.orderBy.map { normalizeExpr(it) as SqlNode.OrderByItem },
            limit = stmt.limit?.let { normalizeExpr(it) },
            offset = stmt.offset?.let { normalizeExpr(it) },
            withClauses = stmt.withClauses.map { normalizeInternal(it) as Cte },
            compound = stmt.compound?.let { normalizeCompound(it) },
        )
    }

    private fun normalizeInsert(stmt: Statement.InsertStmt): Statement.InsertStmt = stmt.copy(
        table = normalizeExpr(stmt.table),
        columns = stmt.columns.map { normalizeExpr(it) },
        source = when (val src = stmt.source) {
            Statement.InsertSource.Empty,
            Statement.InsertSource.DefaultValues,
                -> src

            is Statement.InsertSource.Select -> src.copy(select = normalizeSelect(src.select))
            is Statement.InsertSource.Values -> if (stmt.columns.isEmpty() && src.rows.singleOrNull()?.isEmpty() == true) {
                Statement.InsertSource.DefaultValues
            } else {
                src.copy(rows = src.rows.map { row -> row.map { normalizeExpr(it) } })
            }
        },
        onConflict = stmt.onConflict?.let { normalizeOnConflict(it) },
        returning = stmt.returning?.map { normalizeExpr(it) },
    )

    private fun normalizeOnConflict(o: OnConflictClause): OnConflictClause = when (o) {
        is OnConflictClause.DoNothing -> o.copy(target = o.target.map { normalizeExpr(it) })
        is OnConflictClause.DoUpdate -> o.copy(
            target = o.target.map { normalizeExpr(it) },
            sets = o.sets.map { (c, v) -> normalizeExpr(c) to normalizeExpr(v) },
            where = o.where?.let { normalizeExpr(it) },
        )
    }

    private fun normalizeUpdate(stmt: Statement.UpdateStmt): Statement.UpdateStmt = stmt.copy(
        table = normalizeExpr(stmt.table),
        sets = stmt.sets.map { (c, v) -> normalizeExpr(c) to normalizeExpr(v) },
        from = stmt.from.map { normalizeJoin(it) },
        where = stmt.where?.let { normalizeExpr(it) },
        orderBy = stmt.orderBy.map { normalizeExpr(it) as SqlNode.OrderByItem },
        limit = stmt.limit?.let { normalizeExpr(it) },
        returning = stmt.returning?.map { normalizeExpr(it) },
        with = stmt.with.map { normalizeInternal(it) as Cte },
    )

    private fun normalizeDelete(stmt: Statement.DeleteStmt): Statement.DeleteStmt = stmt.copy(
        table = normalizeExpr(stmt.table),
        using = stmt.using.map { normalizeJoin(it) },
        where = stmt.where?.let { normalizeExpr(it) },
        orderBy = stmt.orderBy.map { normalizeExpr(it) as SqlNode.OrderByItem },
        limit = stmt.limit?.let { normalizeExpr(it) },
        returning = stmt.returning?.map { normalizeExpr(it) },
        with = stmt.with.map { normalizeInternal(it) as Cte },
    )

    private fun normalizeColumnDef(c: ColumnDef): ColumnDef = c.copy(
        defaultExpr = c.defaultExpr?.let { normalizeExpr(it) },
        check = c.check?.let { normalizeExpr(it) },
        generated = c.generated?.let { g ->
            GeneratedColumnDef(normalizeExpr(g.expr), g.stored)
        },
    )

    private fun normalizeIndexedColumn(c: IndexedColumn): IndexedColumn = c.copy(
        expr = normalizeExpr(c.expr),
    )

    private fun normalizeCompound(c: CompoundSelect): CompoundSelect = c.copy(
        select = normalizeSelect(c.select),
    )

    /**
     * 把 [node] 及其子节点重写成渲染器所期望的形式：与 `null` 参数比较会变成
     * `IS NULL` / `IS NOT NULL`，空的 `IN` 列表会折叠为常量，嵌套的子查询与连接也会一并规范化。
     *
     * Rewrites [node] and its children into the form renderers expect: a comparison against a
     * `null` parameter becomes `IS NULL` / `IS NOT NULL`, an empty `IN` list collapses to a
     * constant, and nested selects and joins are normalized too.
     */
    public fun normalizeExpr(node: SqlNode): SqlNode = when (node) {
        is SqlNode.Cmp -> {
            val op = node.op
            val rightIsNull = node.right is SqlNode.Param && node.right.value == null
            val leftIsNull = node.left is SqlNode.Param && node.left.value == null
            when {
                (op == "=" || op == "<>") && rightIsNull ->
                    SqlNode.IsNull(node.left, negated = op == "<>")

                op == "=" && leftIsNull -> SqlNode.IsNull(node.right, negated = false)
                op == "<>" && leftIsNull -> SqlNode.IsNull(node.right, negated = true)
                op == "IS" && rightIsNull -> SqlNode.IsNull(node.left, negated = false)
                op == "IS NOT" && rightIsNull -> SqlNode.IsNull(node.left, negated = true)
                else -> SqlNode.Cmp(op, normalizeExpr(node.left), normalizeExpr(node.right))
            }
        }

        is SqlNode.And -> SqlNode.And(normalizeExpr(node.left), normalizeExpr(node.right))
        is SqlNode.Or -> SqlNode.Or(normalizeExpr(node.left), normalizeExpr(node.right))
        is SqlNode.Not -> SqlNode.Not(normalizeExpr(node.operand))
        is SqlNode.IsNull -> SqlNode.IsNull(normalizeExpr(node.expr), node.negated)
        is SqlNode.IsTruthy -> SqlNode.IsTruthy(
            normalizeExpr(node.expr),
            node.truthy,
            node.unknown,
            node.negated,
        )

        is SqlNode.InList -> {
            if (node.values.isEmpty()) SqlNode.LiteralT.Integer(if (node.negated) 1L else 0L)
            else SqlNode.InList(
                normalizeExpr(node.expr),
                node.values.map { normalizeExpr(it) },
                node.negated
            )
        }

        is SqlNode.InSubquery -> SqlNode.InSubquery(
            normalizeExpr(node.expr),
            normalizeSelect(node.query),
            node.negated
        )

        is SqlNode.Exists -> SqlNode.Exists(normalizeSelect(node.query), node.negated)
        is SqlNode.Like -> SqlNode.Like(
            normalizeExpr(node.expr),
            normalizeExpr(node.pattern),
            node.negated,
            node.escape?.let { normalizeExpr(it) },
        )

        is SqlNode.Glob -> SqlNode.Glob(
            normalizeExpr(node.expr),
            normalizeExpr(node.pattern),
            node.negated
        )

        is SqlNode.Regexp -> SqlNode.Regexp(
            normalizeExpr(node.expr),
            normalizeExpr(node.pattern),
            node.negated
        )

        is SqlNode.Match -> SqlNode.Match(
            normalizeExpr(node.expr),
            normalizeExpr(node.pattern),
            node.negated
        )

        is SqlNode.Between -> SqlNode.Between(
            normalizeExpr(node.expr),
            normalizeExpr(node.low),
            normalizeExpr(node.high),
            node.negated,
        )

        is SqlNode.Case -> SqlNode.Case(
            node.whens.map { (c, t) -> normalizeExpr(c) to normalizeExpr(t) },
            node.otherwise?.let { normalizeExpr(it) },
        )

        is SqlNode.SimpleCase -> SqlNode.SimpleCase(
            normalizeExpr(node.expr),
            node.whens.map { (v, t) -> normalizeExpr(v) to normalizeExpr(t) },
            node.otherwise?.let { normalizeExpr(it) },
        )

        is SqlNode.Func -> SqlNode.Func(
            node.name,
            node.args.map { normalizeExpr(it) },
            node.distinct
        )

        is SqlNode.FuncOver -> SqlNode.FuncOver(
            SqlNode.Func(
                node.func.name,
                node.func.args.map { normalizeExpr(it) },
                node.func.distinct
            ),
            normalizeWindow(node.window),
        )

        is SqlNode.Cast -> SqlNode.Cast(normalizeExpr(node.expr), node.type)
        is SqlNode.Collate -> SqlNode.Collate(normalizeExpr(node.expr), node.collation)
        is SqlNode.Subquery -> SqlNode.Subquery(normalizeSelect(node.query))
        is SqlNode.DerivedTable -> SqlNode.DerivedTable(normalizeSelect(node.query), node.alias)
        is SqlNode.Aliased -> SqlNode.Aliased(normalizeExpr(node.expr), node.alias)
        is SqlNode.WindowDef -> normalizeWindow(node)
        is SqlNode.OrderByItem -> SqlNode.OrderByItem(
            normalizeExpr(node.expr),
            node.direction,
            node.nulls
        )

        is SqlNode.FrameClause.Between -> node
        is SqlNode.Bound -> node
        is SqlNode.Ident,
        is SqlNode.QualifiedIdent,
        is SqlNode.Star,
        is SqlNode.Param,
        is SqlNode.LiteralT -> node
    }

    /**
     * 规范化 [from]：开头的 `RIGHT JOIN` 会改写成两侧互换的等价 `LEFT JOIN`。
     *
     * Normalizes [from], rewriting a leading `RIGHT JOIN` as the equivalent `LEFT JOIN` with
     * the two sides swapped.
     */
    public fun normalizeFrom(from: FromClause): FromClause {
        val normalized = if (from.joins.isNotEmpty() && from.joins.first().kind == JoinKind.RIGHT) {
            val first = from.joins.first()
            FromClause(
                table = first.table,
                tableAlias = first.tableAlias,
                joins = buildList {
                    add(
                        JoinClause(
                            kind = JoinKind.LEFT,
                            table = from.table,
                            tableAlias = from.tableAlias,
                            on = first.on,
                            using = first.using,
                        )
                    )
                    addAll(from.joins.drop(1))
                },
                lateral = from.lateral,
            )
        } else {
            from
        }
        return FromClause(
            table = normalizeExpr(normalized.table),
            tableAlias = normalized.tableAlias,
            joins = normalized.joins.map { normalizeJoin(it) },
            lateral = normalized.lateral,
        )
    }

    private fun normalizeJoin(j: JoinClause): JoinClause = JoinClause(
        kind = j.kind,
        table = normalizeExpr(j.table),
        tableAlias = j.tableAlias,
        on = j.on?.let { normalizeExpr(it) },
        using = j.using.map { normalizeExpr(it) },
        natural = j.natural,
        lateral = j.lateral,
    )

    private fun normalizeWindow(w: SqlNode.WindowDef): SqlNode.WindowDef = SqlNode.WindowDef(
        partitionBy = w.partitionBy.map { normalizeExpr(it) },
        orderBy = w.orderBy.map { normalizeExpr(it) as SqlNode.OrderByItem },
        frame = w.frame,
    )
}
