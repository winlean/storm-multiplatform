package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.RowBuilder
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.notifyTableChangeIfSupported
import com.zxhhyj.storm.internal.toStorageValue
import com.zxhhyj.storm.internal.typedParam
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn
import com.zxhhyj.storm.sql.InsertStmt
import com.zxhhyj.storm.sql.Normalizer
import com.zxhhyj.storm.sql.OnConflictClause
import com.zxhhyj.storm.sql.Renderer
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.Statement
import kotlinx.coroutines.withContext
import com.zxhhyj.storm.dsl.toResultSet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/**
 * `INSERT ... ON CONFLICT ...`（upsert）语句的链式构造器。
 *
 * Fluent builder for an `INSERT ... ON CONFLICT ...` (upsert) statement.
 */
@StormDsl
public class UpsertBuilder<E : Table> internal constructor(
    /** 执行该语句的数据库。 Database the statement runs against. */
    public val targetDatabase: ReadWriteDatabase,
    /** 该语句写入的目标表。 Table the statement upserts into. */
    public val targetTable: E,
) {

    private suspend fun markTableWritten() {
        targetDatabase.notifyTableChangeIfSupported(targetTable.tableName)
    }

    private val setEntries: MutableList<Pair<SqlNode.Ident, SqlNode>> = mutableListOf()
    private var onConflictClause: OnConflictClause? = null
    private var returningCols: List<SqlNode.Ident>? = null
    private var setCalled: Boolean = false

    /**
     * 收集 UPSERT 的列赋值。[block] 运行在一个 [RowBuilder] 上，它把每个
     * `列引用到值` 存为 `String →Any?` 条目。执行时，匹配列的 [save]
     * lambda 会把值转换为 SQLite 的存储类型。
     *
     * **单次调用约定。** 每个构造器最多只能调用一次。过去两次调用
     * `set { ... }` 会静默拼接成 `SET a=1, a=2, b=1, b=2`；现在第二次调用会抛出异常。
     *
     * **允许块内覆盖。** 在同一个块内两次写入同一列时，[RowBuilder] 的底层
     * 映射会保留最后一个值。
     *
     * Collects column assignments for the UPSERT. [block] is run on a
     * [RowBuilder] that stores each `col ref to value` as a
     * `String →Any?` entry. At execution time the matching column's
     * [save] lambda converts the value to the SQLite storage type.
     *
     * **Single-call contract.** May be called at most once per builder.
     * Two separate `set { ... }` calls used to silently concatenate into
     * `SET a=1, a=2, b=1, b=2`; now the second call throws.
     *
     * **Intra-block overwrite is allowed.** Writing the same column twice
     * inside one block keeps the last value via [RowBuilder]'s backing map.
     *
     * @throws IllegalStateException 同一构造器多次调用 `set { ... }` 时抛出。 / if `set { ... }` is called more than once.
     */
    public fun set(block: RowBuilder<E>.() -> Unit): UpsertBuilder<E> {
        check(!setCalled) {
            "set { ... } may only be called once per UpsertBuilder. " +
                    "Combine all column assignments into a single block, one per line."
        }
        setCalled = true
        val built = RowBuilder<E>().apply(block).build()
        for ((name, value) in built) {
            val column = targetTable.columns[name]
                ?: error("Column '$name' does not exist on table '${targetTable.tableName}'")
            val stored = toStorageValue(column, value)
            setEntries += SqlNode.Ident(name) to typedParam(targetDatabase.dialect, column, stored)
        }
        return this
    }

    /** 选择 [columns] 作为 UPSERT 的冲突目标。 Selects [columns] as the conflict target for the upsert. */
    public fun onConflict(vararg columns: TableColumn<E, *, *>): UpsertBuilder<E> {
        require(columns.isNotEmpty()) { "onConflict() requires at least one target column" }
        val target = columns.map { SqlNode.Ident(it.fieldName) }
        val sets = setEntries.toList()
        onConflictClause = OnConflictClause.DoUpdate(target = target, sets = sets)
        return this
    }

    /** 将冲突动作切换为 `DO NOTHING`。 Switches the conflict action to `DO NOTHING`. */
    public fun doNothing(): UpsertBuilder<E> {
        val target = (onConflictClause as? OnConflictClause.DoUpdate)?.target
            ?: error("doNothing() requires onConflict() to be called first")
        onConflictClause = OnConflictClause.DoNothing(target = target)
        return this
    }

    /** 请求在 UPSERT 后 `RETURNING` 指定的 [columns]。 Requests `RETURNING` of the given [columns] after the upsert. */
    public fun returning(vararg columns: TableColumn<E, *, *>): UpsertBuilder<E> {
        returningCols = columns.map { SqlNode.Ident(it.fieldName) }
        return this
    }

    /** 执行 UPSERT 并返回受影响的行数。 Executes the upsert and returns the affected row count. */
    public suspend fun execute(): Long = withContext(targetDatabase.ioContext) {
        check(returningCols.isNullOrEmpty()) { "Use executeReturning() when RETURNING is requested." }
        val frag = render()
        val count = targetDatabase.execSQL(frag.sql, frag.args, listOf(targetTable))
        markTableWritten()
        count
    }

    /** 执行带 `RETURNING` 的 UPSERT，并逐行产出受影响的行。 Executes the upsert with `RETURNING` and yields each affected row. */
    public suspend fun executeReturning(): List<QueryBuilder.ResultSet> =
        withContext(targetDatabase.ioContext) {
            val cols = returningCols
            if (cols.isNullOrEmpty()) return@withContext emptyList()
            val frag = render()
            val rows = targetDatabase.fetch(frag.sql, frag.args)
                .map { it.toResultSet() }
                .toList()
            markTableWritten()
            rows
        }

    /**
     * 执行带 `RETURNING` 的 UPSERT 并返回第一行，没有则返回 `null`。
     *
     * Executes the upsert with `RETURNING` and returns the first row, or `null`.
     */
    public suspend fun executeReturningFirst(): QueryBuilder.ResultSet? =
        executeReturning().firstOrNull()

    private fun render(): com.zxhhyj.storm.sql.SqlFragment {
        if (setEntries.isEmpty()) {
            throw IllegalStateException(
                "UpsertBuilder requires at least one column assignment in set { … } before execute()."
            )
        }
        if (onConflictClause == null) {
            throw IllegalStateException(
                "UpsertBuilder requires onConflict(…) to be called before execute(). " +
                        "If you want a plain INSERT, use `db.insert(table) { …}` instead."
            )
        }
        val conflict = onConflictClause!!
        val conflictNames: Set<String> = conflict.target.map { node ->
            when (node) {
                is SqlNode.Ident -> node.name
                else -> error("ON CONFLICT target must be an identifier, got $node")
            }
        }.toSet()
        val effectiveSets = setEntries.filter { (col, _) -> col.name !in conflictNames }
        if (conflict is OnConflictClause.DoUpdate && effectiveSets.isEmpty()) {

            throw IllegalStateException(
                "UpsertBuilder set { … } must assign at least one non-conflict column. " +
                        "Currently only the onConflict() target column(s) are set, " +
                        "which would produce an empty DO UPDATE SET clause."
            )
        }
        onConflictClause = when (conflict) {
            is OnConflictClause.DoUpdate -> conflict.copy(sets = effectiveSets)
            is OnConflictClause.DoNothing -> conflict
        }
        val stmt = InsertStmt(
            table = SqlNode.Ident(targetTable.tableName),
            columns = setEntries.map { it.first },
            source = Statement.InsertSource.Values(listOf(setEntries.map { (_, v) -> v as SqlNode.Param })),
            onConflict = onConflictClause,
            returning = returningCols,
        )
        return Renderer.renderInsert(targetDatabase.dialect, Normalizer.normalize(stmt))
    }
}
