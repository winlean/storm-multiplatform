package com.zxhhyj.storm.observe

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.plugin.observe.Observe
import com.zxhhyj.storm.schema.Table
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 订阅时先对当前数据库执行一次 [block]，其后每当 [table] 变化就重新执行。
 *
 * 未安装 [Observe] 插件、或方言不支持本地观察时，立即抛出 `IllegalStateException`。
 *
 * Re-runs [block] against this database once on subscription and again whenever [table] changes.
 *
 * Throws `IllegalStateException` immediately when the [Observe] plugin is not installed, or when
 * the dialect does not support local observation.
 */
public fun <R> Database.observe(table: Table, block: suspend (Database) -> R): Flow<R> =
    Observe.trackerFor(this).observe(setOf(table.tableName)).map { block(this) }

/**
 * 发射本查询的完整结果集，所引用的表变化时重新读取。
 *
 * 未安装 [Observe] 插件、或方言不支持本地观察时，立即抛出 `IllegalStateException`。
 *
 * Emits the full result set of this query, re-reading it whenever a referenced table changes.
 *
 * Throws `IllegalStateException` immediately when the [Observe] plugin is not installed, or when
 * the dialect does not support local observation.
 */
public fun QueryBuilder<*>.observe(): Flow<List<QueryBuilder.ResultSet>> = observe { it.toList() }

/**
 * 立刻对查询取快照，因此之后对 builder 的修改不会改变本次订阅的依赖；所引用的表变化时，
 * 在快照上重新执行 [exec]。
 *
 * 未安装 [Observe] 插件、或方言不支持本地观察时，立即抛出 `IllegalStateException`。
 *
 * Captures the query now, so later builder mutations cannot change this subscription's
 * dependencies, and re-runs [exec] on that snapshot whenever a referenced table changes.
 *
 * Throws `IllegalStateException` immediately when the [Observe] plugin is not installed, or when
 * the dialect does not support local observation.
 */
public fun <R> QueryBuilder<*>.observe(exec: suspend (QueryBuilder<*>) -> R): Flow<R> {
    val tracker = Observe.trackerFor(targetDatabase)
    val snapshot = snapshot()
    return tracker.observe(snapshot.referencedTableNames).map { exec(snapshot) }
}
