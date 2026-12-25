package com.zxhhyj.storm.crud

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.notifyTableChangeIfSupported
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.DeleteBuilder
import com.zxhhyj.storm.dsl.FormBuilder
import com.zxhhyj.storm.dsl.InsertBuilder
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.dsl.UpdateBuilder
import com.zxhhyj.storm.dsl.UpsertBuilder
import com.zxhhyj.storm.internal.buildInsertChunks
import com.zxhhyj.storm.internal.deleteAll
import com.zxhhyj.storm.internal.insert
import com.zxhhyj.storm.internal.update
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.sql.SqlFragment
import kotlinx.coroutines.withContext

/**
 * 只读 DSL 扩展：定义在 [Database] 上，因此对 `ReadOnlyDatabase`（报表、查询服务）
 * 与 `ReadWriteDatabase`（业务逻辑）都可用。纯查询路径从不需要写能力。
 *
 * Read-only DSL extensions —live on [Database] so they work for both
 * `ReadOnlyDatabase` (reports, query services) and `ReadWriteDatabase`
 * (business logic). Pure-select paths never need write capability.
 */

/**
 * 以 [table] 开始一个新的表单查询（`SELECT ... FROM [table]`）。
 *
 * Starts a new form (SELECT —FROM [table]) against [table].
 */
public fun <E : Table> Database.form(table: E): FormBuilder<E> =
    FormBuilder(this, table)

/**
 * 返回 [table] 中满足 [where] 的第一行；没有匹配时返回 `null`。
 *
 * Returns the first row of [table] matching [where], or `null` if none exists.
 */
public suspend fun <E : Table> Database.querySingle(
    table: E,
    where: () -> ConditionalExpression
): QueryBuilder.ResultSet? {
    return FormBuilder(this, table).selectAll().where { where() }.firstOrNull()
}

/**
 * 写入扩展：定义在 [ReadWriteDatabase] 上，因为它们需要 `execSQL`。
 *
 * Write extensions —live on [ReadWriteDatabase] because they need `execSQL`.
 */

/**
 * 插入一行；返回 null 表示后端没有给出整数主键，而不是插入失败。
 *
 * Inserts a row; null means no integer key was returned, not that the insert failed.
 */
public suspend fun <E : Table> ReadWriteDatabase.insert(
    table: E,
    builder: RowBuilder<E>.() -> Unit
): Long? = insertResult(table, builder).generatedId

/**
 * 插入一行，并返回这次写入的影响行数与可选的整数主键。
 *
 * Inserts one row and returns the affected-row count and optional integer key from that write.
 */
public suspend fun <E : Table> ReadWriteDatabase.insertResult(
    table: E,
    builder: RowBuilder<E>.() -> Unit,
): InsertResult {
    val row = RowBuilder<E>().also(builder).build()
    val frag = table.insert(dialect, row)
    return withContext(ioContext) { executeInsertResult(frag.sql, frag.args, table) }
}

/**
 * 返回 [table] 的流式 [InsertBuilder]。
 *
 * Returns a fluent [InsertBuilder] for [table].
 */
public fun <E : Table> ReadWriteDatabase.insertInto(
    table: E,
): InsertBuilder<E> = InsertBuilder(this, table)

/**
 * 用一条语句把预先构造成 map 的 [rows] 插入 [table]。行数超过单条语句的绑定参数上限时会拆成
 * 多条语句，此时在一个事务内执行，避免部分失败留下半批数据。返回总影响行数。
 *
 * Inserts a list of pre-shaped [rows] into [table] in a single statement.
 */
public suspend fun <E : Table> ReadWriteDatabase.batchInsert(
    table: E,
    rows: List<Map<String, *>>,
): Long {
    val db = this
    val chunks = table.buildInsertChunks(db.dialect, rows)
    return withContext(ioContext) {
        // 超过一条语句就意味着不止一次往返：把它们放进同一个事务里执行，这样中途失败也不会留下半批数据。
        // More than one statement means more than one round trip: run them in a
        // transaction so a partial failure cannot leave half the batch behind.
        if (chunks.isEmpty()) return@withContext 0L
        if (chunks.size == 1) {
            val chunk = chunks.single()
            val count = db.execSQL(chunk.sql, chunk.args, listOf(table))
            db.notifyTableChangeIfSupported(table.tableName)
            count
        } else {
            db.transaction {
                val count = chunks.sumOf { chunk -> db.execSQL(chunk.sql, chunk.args, listOf(table)) }
                db.notifyTableChangeIfSupported(table.tableName)
                count
            }
        }
    }
}

/**
 * 以 [table] 开始一次 upsert。
 *
 * Starts a new upsert against [table].
 */
public fun <E : Table> ReadWriteDatabase.upsert(table: E): UpsertBuilder<E> =
    UpsertBuilder(this, table)

/**
 * 以 [table] 开始一次 `UPDATE`。
 *
 * Starts an `UPDATE` against [table].
 */
public fun <E : Table> ReadWriteDatabase.update(table: E): UpdateBuilder<E> =
    UpdateBuilder(this, table)

/**
 * 以 [table] 开始一个 `DELETE` builder。
 *
 * Starts a `DELETE` builder for [table].
 */
public fun <E : Table> ReadWriteDatabase.delete(table: E): DeleteBuilder<E> =
    DeleteBuilder(this, table)

/**
 * 删除 [table] 的全部行，并返回影响行数。
 *
 * Deletes every row from [table] and returns the affected row count.
 */
public suspend fun ReadWriteDatabase.deleteAll(table: Table): Long {
    val db = this
    val frag: SqlFragment = table.deleteAll(dialect)
    return withContext(ioContext) {
        val count = db.execSQL(frag.sql, frag.args, listOf(table))
        db.notifyTableChangeIfSupported(table.tableName)
        count
    }
}

/**
 * 用 [builder] 产出的值更新 [table] 的每一行。
 *
 * Updates every row of [table] with the values produced by [builder].
 */
public suspend fun <E : Table> ReadWriteDatabase.updateAll(
    table: E,
    builder: RowBuilder<E>.() -> Unit
): Long {
    val db = this
    val row = RowBuilder<E>().also(builder).build()
    val frag = table.update(db.dialect, row)
    return withContext(ioContext) {
        val count = db.execSQL(frag.sql, frag.args, listOf(table))
        db.notifyTableChangeIfSupported(table.tableName)
        count
    }
}

