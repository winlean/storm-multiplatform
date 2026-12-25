package com.zxhhyj.storm.crud

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.crud.interfaces.TransactionScope
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.DeleteBuilder
import com.zxhhyj.storm.dsl.InsertBuilder
import com.zxhhyj.storm.dsl.UpdateBuilder
import com.zxhhyj.storm.dsl.UpsertBuilder
import com.zxhhyj.storm.schema.Table
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * [TransactionScope] 在 [ReadWriteDatabase] 之上的默认实现，由 `transaction { }` 块提供。
 *
 * Default [TransactionScope] over a [ReadWriteDatabase], supplied to `transaction { }` blocks.
 */
@StormDsl
@OptIn(ExperimentalAtomicApi::class)
public class TransactionScopeImpl internal constructor(
    private val database: ReadWriteDatabase,
    public override val depth: Int,
    public override val savepointName: String,
) : TransactionScope {

    private val dirty = AtomicReference<Set<String>>(emptySet())

    public override val dirtyTables: Set<String> get() = dirty.load().toSet()

    internal fun markDirty(tables: Set<String>) {
        while (true) {
            val previous = dirty.load()
            if (dirty.compareAndSet(previous, previous + tables)) return
        }
    }

    public override suspend fun <E : Table> insert(
        table: E,
        builder: RowBuilder<E>.() -> Unit,
    ): Long? = database.insert(table, builder)

    public override fun <E : Table> insertInto(table: E): InsertBuilder<E> = database.insertInto(table)

    public override suspend fun <T : Table, D> batchInsert(
        table: T,
        data: Iterable<D>,
        builder: RowBuilder<T>.(D) -> Unit,
    ) {
        val rows = data.map { value -> RowBuilder<T>().apply { builder(value) }.build() }
        database.batchInsert(table, rows)
    }

    public override suspend fun <E : Table> batchInsert(
        table: E,
        rows: List<Map<String, *>>,
    ): Long = database.batchInsert(table, rows)

    public override fun <E : Table> upsert(table: E): UpsertBuilder<E> = database.upsert(table)

    public override fun <E : Table> update(table: E): UpdateBuilder<E> = database.update(table)

    public override suspend fun <E : Table> updateAll(
        table: E,
        builder: RowBuilder<E>.() -> Unit,
    ): Long = database.updateAll(table, builder)

    public override fun <E : Table> delete(table: E): DeleteBuilder<E> = database.delete(table)

    public override suspend fun deleteAll(table: Table): Long = database.deleteAll(table)

    public override suspend fun dirty(table: Table) {
        database.invalidateTables(table)
    }
}
