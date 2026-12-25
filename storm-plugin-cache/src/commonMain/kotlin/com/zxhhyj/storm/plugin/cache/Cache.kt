@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)

package com.zxhhyj.storm.plugin.cache

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.client.requireInstalled
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.SqlCall
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.driver.SqlPlan
import com.zxhhyj.storm.driver.SqlRow
import com.zxhhyj.storm.driver.StatementKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized as coroutineSynchronized
import kotlin.time.TimeSource

/**
 * [Cache] 插件的配置。
 *
 * Configuration for the [Cache] plugin.
 */
public class CacheConfig {

    /**
     * 缓存条目上限；超出后按最近最少使用淘汰。`0` 关闭缓存。
     *
     * Maximum number of cached entries; the least recently used entry is evicted beyond it.
     * `0` disables the cache.
     */
    public var maxEntries: Int = 128

    /**
     * 条目存活毫秒数；`0` 表示不过期。
     *
     * Entry lifetime in milliseconds; `0` means entries never expire.
     */
    public var ttlMillis: Long = 0

    internal val counters: CacheCounters = CacheCounters()
}

/**
 * 缓存命中数、未命中数和当前条目数的只读快照。
 *
 * Immutable snapshot of cache hits, misses and the current entry count.
 */
public class CacheStats internal constructor(
    /** 命中缓存、未访问后端的查询次数。 Number of lookups served from the cache without touching the backend. */
    public val hits: Long,
    /** 未命中缓存、直接回源的查询次数。 Number of lookups with no usable cached entry, so the backend was queried. */
    public val misses: Long,
    /** 当前缓存持有的条目数。 Number of entries currently held by the cache. */
    public val entries: Int,
)

/**
 * 返回当前数据库的缓存计数快照。未安装 [Cache] 插件时立即抛出 `IllegalStateException`。
 *
 * Returns a snapshot of the cache counters for this database.
 *
 * Throws `IllegalStateException` immediately when the [Cache] plugin is not installed.
 */
public fun Database.cacheStats(): CacheStats = Cache.requireInstalled(this).counters.snapshot()

internal class CacheCounters {
    val lock = SynchronizedObject()
    var hits: Long = 0
    var misses: Long = 0
    var entryCount: Int = 0

    fun snapshot(): CacheStats = coroutineSynchronized(lock) { CacheStats(hits, misses, entryCount) }
}

/**
 * 查询结果缓存。
 *
 * 语义：
 * - 查询侧记下 `SqlPlan.referencedTables`，写侧由 DSL 带上被写的表名，因此**按表精确失效**；
 * - `execSQL` 这类任意 SQL 带不上表名，则整片作废（保守但不错误）；
 * - 命中直接返回内存行，完全不碰后端；事务内的查询不走缓存（read-your-writes）。
 *
 * Query-result cache.
 *
 * Semantics:
 * - the read path records `SqlPlan.referencedTables` and the write path carries the written table
 *   names from the DSL, so entries are invalidated **per table**;
 * - arbitrary SQL such as `execSQL` carries no table names, so the whole cache is dropped
 *   (conservative, never wrong);
 * - a hit returns in-memory rows without touching the backend; queries inside a transaction
 *   bypass the cache (read-your-writes).
 */
public object Cache : StormPlugin<CacheConfig> {

    override val key: AttributeKey<CacheConfig> = AttributeKey("cache")

    override fun createConfig(): CacheConfig = CacheConfig()

    override suspend fun interceptor(config: CacheConfig): SqlInterceptor? =
        if (config.maxEntries == 0) null else CacheInterceptor(config)
}

private class CacheEntry(
    val rows: List<SqlRow>,
    val tables: Set<String>,
    val createdAt: TimeSource.Monotonic.ValueTimeMark,
)

private class CacheInterceptor(private val config: CacheConfig) : SqlInterceptor {

    private val counters = config.counters
    private val entries: MutableMap<String, CacheEntry> = LinkedHashMap()

    private inline fun <T> locked(block: () -> T): T = coroutineSynchronized(counters.lock) {
        try {
            block()
        } finally {
            counters.entryCount = entries.size
        }
    }

    override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long {
        val result = next(call.plan)
        if (call.plan.kind == StatementKind.Write || call.plan.kind == StatementKind.Ddl) {
            invalidate(call.plan.referencedTables)
        }
        return result
    }

    override fun fetch(call: SqlCall, next: (SqlPlan) -> Flow<SqlRow>): Flow<SqlRow> = flow {
        if (call.plan.inTransaction || call.plan.kind != StatementKind.Read) {
            next(call.plan).collect { emit(it) }
            return@flow
        }
        val key = keyOf(call.plan)
        val cached = get(key)
        if (cached != null) {
            cached.forEach { emit(it) }
            return@flow
        }

        val collected = mutableListOf<SqlRow>()
        next(call.plan).collect { row ->
            collected += row
            emit(row)
        }
        if (collected.isNotEmpty()) put(key, collected, call.plan.referencedTables)
    }

    private fun get(key: String): List<SqlRow>? = locked {
        val entry = entries.remove(key)
        if (entry == null ||
            config.ttlMillis > 0 && entry.createdAt.elapsedNow().inWholeMilliseconds >= config.ttlMillis
        ) {
            counters.misses++
            return null
        }
        counters.hits++
        entries[key] = entry
        entry.rows
    }

    private fun put(key: String, rows: List<SqlRow>, tables: Set<String>) {
        locked {
            entries[key] = CacheEntry(rows, tables, TimeSource.Monotonic.markNow())
            while (entries.size > config.maxEntries) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
        }
    }

    /**
     * 失效：知道写了哪些表就只丢依赖这些表的条目；不知道（`execSQL` 的任意 SQL）就整片作废。
     *
     * Invalidates entries: when the written tables are known, only entries depending on them are
     * dropped; when they are unknown (arbitrary SQL from `execSQL`), the whole cache is dropped.
     */
    private fun invalidate(tables: Set<String>) {
        locked {
            if (tables.isEmpty()) {
                entries.clear()
                return
            }
            entries.entries.removeAll { (_, entry) -> entry.tables.any { it in tables } }
        }
    }

    private fun keyOf(plan: SqlPlan): String = buildString {
        append(plan.sql)
        plan.args.forEach { append('\u001f').append(it) }
    }
}
