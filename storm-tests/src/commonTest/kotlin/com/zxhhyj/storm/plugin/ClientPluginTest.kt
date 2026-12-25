package com.zxhhyj.storm.plugin

import com.zxhhyj.storm.driver.BundledTestDriver
import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.client.StormClientConfig
import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.driver.sqlite.foreignKeysEnabled
import com.zxhhyj.storm.plugin.cache.Cache
import com.zxhhyj.storm.plugin.cache.cacheStats
import com.zxhhyj.storm.plugin.logging.Logging
import com.zxhhyj.storm.plugin.metrics.Metrics
import com.zxhhyj.storm.plugin.metrics.metricsSnapshot
import com.zxhhyj.storm.plugin.metrics.resetMetrics
import com.zxhhyj.storm.plugin.observe.Observe
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.plugin.pragmas.JournalMode
import com.zxhhyj.storm.plugin.pragmas.Pragmas
import com.zxhhyj.storm.plugin.migrations.Migrations
import com.zxhhyj.storm.plugin.retry.Retry
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object ClientTable : Table("t_client") {
    val id = long("id").primaryKey().autoincrement()
    val name = varchar("name")
}

class ClientPluginTest {

    private fun driver() = SQLiteDriver(BundledTestDriver.openConnection(":memory:"))

    private fun assertStatsUnavailable(db: Database) {
        assertFailsWith<IllegalStateException> { db.metricsSnapshot() }
        assertFailsWith<IllegalStateException> { db.resetMetrics() }
        assertFailsWith<IllegalStateException> { db.cacheStats() }
    }

    @Test
    fun clientAssemblesPluginsAndRunsMigrations() = runBlocking {
        val client = StormClient(driver()) {
            install(Migrations) {
                version = 1
                onFirstCreate { createTable(ClientTable, ifNotExists = true) }
            }
            install(Metrics)
            install(Retry)
        }
        try {
            val db = client.open()
            db.resetMetrics()
            db.transaction { insert(ClientTable) { this[ClientTable.name] = "a" } }
            assertEquals(1, db.form(ClientTable).selectAll().toList().size)
            val recorded = db.metricsSnapshot()
            db.resetMetrics()

            assertEquals(2L, recorded.total)
            assertEquals(1L, recorded.writes)
            assertEquals(1L, recorded.reads)
            val reset = db.metricsSnapshot()
            assertEquals(0L, reset.total)
            assertEquals(0L, reset.writes)
            assertEquals(0L, reset.reads)
        } finally {
            client.close()
        }
    }

    private class DependencyProbe(
        name: String,
        private val events: MutableList<String>,
        vararg dependencies: AttributeKey<*>,
    ) : StormPlugin<Unit> {
        override val key = AttributeKey<Unit>(name)
        override val requires = dependencies.toList()
        override fun createConfig() = Unit
        override fun configure(client: StormClientConfig, config: Unit) {
            events += "configure ${key.name}"
        }
        override suspend fun interceptor(config: Unit): SqlInterceptor? {
            events += "interceptor ${key.name}"
            return null
        }
    }

    @Test
    fun requiresAcceptsAnEarlierProviderAfterReplacement() = runBlocking {
        val events = mutableListOf<String>()
        val consumer = DependencyProbe("consumer", events, Retry.key)
        StormClient(driver()) {
            install(Retry) { maxAttempts = 1 }
            install(consumer)
            installOrReplace(Retry) { maxAttempts = 2 }
        }.use { client ->
            client.open()
            assertEquals(2, client.plugin(Retry).maxAttempts)
            assertEquals(listOf("configure consumer", "interceptor consumer"), events)
        }
    }

    @Test
    fun requiresRejectsInvalidDeclarationsBeforePluginSetup() = runBlocking {
        val events = mutableListOf<String>()
        val consumer = DependencyProbe("consumer", events, Retry.key)
        val impostor = DependencyProbe(Retry.key.name, events)

        suspend fun assertRejected(vararg plugins: StormPlugin<*>, forgeAttribute: Boolean = false) {
            StormClient(driver()) {
                for (plugin in plugins) install(plugin)
                onDatabaseCreate { events += "create database" }
            }.use { client ->
                if (forgeAttribute) client.attributes.put(Retry.key, Retry.createConfig())
                val failure = assertFailsWith<IllegalStateException> { client.open() }
                val message = failure.message.orEmpty()
                assertTrue(consumer.key.name in message && Retry.key.name in message, message)
                assertTrue(events.isEmpty(), events.toString())
                assertFalse(client.isOpen)
                for (plugin in plugins) assertFalse(client.isInstalled(plugin), plugin.key.name)
                assertEquals(forgeAttribute, client.isInstalled(Retry))
            }
        }

        assertRejected(consumer)
        assertRejected(consumer, Retry)
        assertRejected(impostor, consumer)
        assertRejected(consumer, forgeAttribute = true)
    }

    @Test
    fun duplicateInstallIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            StormClient(driver()) {
                install(Migrations) { version = 1 }
                install(Migrations) { version = 2 }
            }
        }
    }

    @Test
    fun openTwiceFailsAndCloseIsIdempotent(): Unit = runBlocking<Unit> {
        val client = StormClient(driver()) {
            install(Migrations) { version = 1; onFirstCreate { createTable(ClientTable, ifNotExists = true) } }
        }
        client.open()
        assertFailsWith<IllegalStateException> { client.open() }
        client.close()
        client.close()
    }

    @Test
    fun observeChecksTheReceivingDatabaseBeforeReturningAFlow() = runBlocking<Unit> {
        val plain = StormClient(driver())
        val client = StormClient(driver()) { install(Observe) }
        try {
            val otherDb = plain.open()
            val db = client.open()
            val query = otherDb.form(ClientTable).selectAll()
            assertFailsWith<IllegalStateException> { Observe.onOpen(otherDb, Observe.createConfig()) }
            fun assertNotInstalled(call: () -> Unit) {
                val error = assertFailsWith<IllegalStateException>(block = call)
                assertTrue("install(Observe)" in error.message.orEmpty())
            }
            assertNotInstalled { query.observe() }
            assertNotInstalled { query.observe { it.count() } }
            assertNotInstalled { otherDb.observe(ClientTable) { Unit } }

            val flow = db.observe(ClientTable) { it }
            withTimeout(5_000) {
                val updates = flow.produceIn(this)
                try {
                    assertEquals(db, updates.receive())
                    client.close()
                    val end = updates.receiveCatching()
                    assertTrue(end.isClosed)
                    assertNull(end.exceptionOrNull())
                    assertNull(flow.firstOrNull())
                } finally {
                    updates.cancel()
                }
            }
            assertNotInstalled { db.observe(ClientTable) { Unit } }
        } finally {
            client.close()
            plain.close()
        }
    }

    @Test
    fun directDatabaseShutdownRevokesObservation() = runBlocking<Unit> {
        val client = StormClient(driver()) { install(Observe) }
        try {
            val db = client.open()
            db.shutdown()
            assertFailsWith<IllegalStateException> { db.form(ClientTable).selectAll().observe() }
            assertFailsWith<IllegalStateException> { db.observe(ClientTable) { Unit } }
        } finally {
            client.close()
        }
    }

    @Test
    fun failedOpenRemovesObservationFromTheDatabase() = runBlocking<Unit> {
        lateinit var opened: ReadWriteDatabase
        val client = StormClient(driver()) {
            install(Observe)
            install(Metrics)
            install(Cache)
            install(object : StormPlugin<Unit> {
                override val key = AttributeKey<Unit>("reject-open")
                override fun createConfig() = Unit
                override suspend fun onOpen(database: ReadWriteDatabase, config: Unit) {
                    opened = database
                    error("reject open")
                }
            })
        }
        try {
            assertEquals("reject open", assertFailsWith<IllegalStateException> { client.open() }.message)
            assertFailsWith<IllegalStateException> { opened.observe(ClientTable) { Unit } }
            assertStatsUnavailable(opened)
        } finally {
            client.close()
        }
    }

    @Test
    fun metricsAndCacheExtensionsRequireTheirOwnPlugin() = runBlocking {
        fun assertRequires(plugin: String, operation: () -> Unit) {
            val error = assertFailsWith<IllegalStateException>(block = operation)
            assertTrue("install($plugin)" in error.message.orEmpty(), error.message)
        }

        StormClient(driver()) { install(Metrics) }.use { client ->
            val db: Database = client.open()
            assertRequires("Cache") { db.cacheStats() }
        }
        StormClient(driver()) { install(Cache) }.use { client ->
            val db: Database = client.open()
            assertRequires("Metrics") { db.metricsSnapshot() }
            assertRequires("Metrics") { db.resetMetrics() }
        }
    }

    @Test
    fun pluginStatsAreIsolatedAcrossDatabaseLifecycles() = runBlocking {
        fun instrumentedClient() = StormClient(driver()) {
            install(Metrics)
            install(Cache)
        }

        instrumentedClient().use { firstClient ->
            instrumentedClient().use { secondClient ->
                val first = firstClient.open()
                val second = secondClient.open()
                first.resetMetrics()
                second.resetMetrics()
                val before = second.cacheStats()
                repeat(2) { first.fetch("SELECT 1;").toList() }
                assertEquals(0L, second.metricsSnapshot().total)
                assertEquals(before.entries, second.cacheStats().entries)

                second.fetch("SELECT 1;").toList()
                val after = second.cacheStats()
                assertEquals(before.hits, after.hits)
                assertEquals(before.misses + 1, after.misses)
                assertEquals(before.entries + 1, after.entries)
                first.resetMetrics()
                assertEquals(1L, second.metricsSnapshot().reads)

                firstClient.close()
                assertStatsUnavailable(first)
                assertEquals(after.entries, second.cacheStats().entries)
                assertEquals(1L, second.metricsSnapshot().reads)
                second.shutdown()
                assertStatsUnavailable(second)
            }
        }
    }

    @Test
    fun loggingObservesStatements() = runBlocking {
        val lines = mutableListOf<String>()
        val client = StormClient(driver()) {
            install(Migrations) { version = 1; onFirstCreate { createTable(ClientTable, ifNotExists = true) } }
            install(Logging) { logger = { line -> lines += line } }
        }
        val db = client.open()
        db.transaction { insert(ClientTable) { this[ClientTable.name] = "logged" } }
        db.form(ClientTable).selectAll().toList()
        client.close()

        assertTrue(lines.any { it.contains("write") && it.contains("INSERT") }, lines.toString())
        assertTrue(lines.any { it.contains("read") && it.contains("SELECT") }, lines.toString())
    }

    @Test
    fun pragmasCanOverrideDefaultsOnASqliteCompatibleDialect() = runBlocking {
        val compatible = object : Dialect by SqliteDialect { override val name = "custom-sqlite" }
        val client = StormClient(SQLiteDriver(BundledTestDriver.openConnection(":memory:"), compatible)) {
            install(Migrations) { version = 1; onFirstCreate { createTable(ClientTable, ifNotExists = true) } }
            install(Pragmas) { journalMode = JournalMode.Memory; busyTimeoutMillis = 2_000; foreignKeys = false }
        }
        try {
            val db = client.open()
            val mode = db.fetch("PRAGMA journal_mode;", emptyList()).firstOrNull()
                ?.let { row -> row.value(0) as String }
            assertEquals("memory", mode?.lowercase())
            db.transaction { assertEquals(false, db.foreignKeysEnabled()) }
        } finally {
            client.close()
        }
    }

    @Test
    fun cacheServesRepeatedQueriesAndDropsOnWrite() = runBlocking {
        val client = StormClient(driver()) {
            install(Migrations) { version = 1; onFirstCreate { createTable(ClientTable, ifNotExists = true) } }
            install(Cache) { maxEntries = 8 }
            install(Metrics)
        }
        try {
            val db = client.open()
            db.transaction { insert(ClientTable) { this[ClientTable.name] = "one" } }
            val before = db.cacheStats()
            assertEquals(0, before.entries)

            assertEquals(1, db.form(ClientTable).selectAll().toList().size)
            val miss = db.cacheStats()
            assertEquals(before.misses + 1, miss.misses)
            assertEquals(1, miss.entries)

            assertEquals(1, db.form(ClientTable).selectAll().toList().size)
            val hit = db.cacheStats()
            assertEquals(miss.hits + 1, hit.hits, "second identical query must be served from cache")
            assertEquals(miss.misses, hit.misses)
            assertEquals(1, hit.entries)

            db.transaction { insert(ClientTable) { this[ClientTable.name] = "two" } }
            assertEquals(0, db.cacheStats().entries)
            assertEquals(1, hit.entries, "a prior snapshot must not change on invalidation")
            assertEquals(2, db.form(ClientTable).selectAll().toList().size, "a write must drop the cache")
            val reloaded = db.cacheStats()
            assertEquals(hit.misses + 1, reloaded.misses)
            assertEquals(1, reloaded.entries)
        } finally {
            client.close()
        }
    }

    @Test
    fun transactionReadsBypassBothWarmAndColdCacheEntries() = runBlocking {
        StormClient(driver()) { install(Cache); install(Metrics) }.use { client ->
            val db = client.open()
            val warm = db.fetch("SELECT 11")
            warm.toList()
            val before = db.cacheStats()
            db.resetMetrics()

            db.transaction {
                assertEquals(11L, warm.toList().single().value(0))
                assertEquals(12L, db.fetch("SELECT 12").toList().single().value(0))
            }
            val after = db.cacheStats()
            assertEquals(before.hits, after.hits)
            assertEquals(before.misses, after.misses)
            assertEquals(before.entries, after.entries)
            assertEquals(2L, db.metricsSnapshot().reads)

            warm.toList()
            assertEquals(before.hits + 1, db.cacheStats().hits)
            assertEquals(2L, db.metricsSnapshot().reads)
        }
    }

    @Test
    fun cacheNeverPublishesRowsReadBeforeRollback() = runBlocking {
        StormClient(driver()) {
            install(Cache)
            onDatabaseCreate { createTable(ClientTable) }
        }.use { client ->
            val db = client.open()
            suspend fun names() = db.form(ClientTable).select(ClientTable.name).toList().map { it[ClientTable.name] }.toSet()
            db.insert(ClientTable) { this[ClientTable.name] = "committed" }

            assertFailsWith<IllegalStateException> {
                db.transaction {
                    insert(ClientTable) { this[ClientTable.name] = "rolled back" }
                    assertEquals(setOf("committed", "rolled back"), names())
                    error("rollback transaction")
                }
            }
            assertEquals(setOf("committed"), names())

            db.transaction {
                insert(ClientTable) { this[ClientTable.name] = "outer" }
                assertFailsWith<IllegalStateException> {
                    db.transaction {
                        insert(ClientTable) { this[ClientTable.name] = "savepoint" }
                        assertEquals(setOf("committed", "outer", "savepoint"), names())
                        error("rollback savepoint")
                    }
                }
                assertEquals(setOf("committed", "outer"), names())
            }
            assertEquals(setOf("committed", "outer"), names())
        }
    }

    @Test
    fun zeroCapacityCacheStillExposesAnEmptySnapshot() = runBlocking {
        StormClient(driver()) { install(Cache) { maxEntries = 0 } }.use { client ->
            val db = client.open()
            repeat(2) { assertEquals(1, db.fetch("SELECT 1;").toList().size) }
            val stats = db.cacheStats()
            assertEquals(0L, stats.hits)
            assertEquals(0L, stats.misses)
            assertEquals(0, stats.entries)
        }
    }

    @Test
    fun cacheInvalidatesOnlyTheWrittenTable() = runBlocking {
        val other = object : Table("t_other") {
            val id = long("id").primaryKey()
        }
        val client = StormClient(driver()) {
            install(Migrations) {
                version = 1
                onFirstCreate {
                    createTable(ClientTable, ifNotExists = true)
                    createTable(other, ifNotExists = true)
                }
            }
            install(Cache) { maxEntries = 16 }
        }
        try {
            val db = client.open()
            db.transaction { insert(ClientTable) { this[ClientTable.name] = "a" } }
            db.transaction { insert(other) { this[other.id] = 1L } }

            db.form(ClientTable).selectAll().toList()
            db.form(other).selectAll().toList()
            assertEquals(2, db.cacheStats().entries)

            db.transaction { insert(ClientTable) { this[ClientTable.name] = "b" } }
            val invalidated = db.cacheStats()
            assertEquals(1, invalidated.entries)
            db.form(other).selectAll().toList()
            assertEquals(invalidated.hits + 1, db.cacheStats().hits, "unrelated table must stay cached")
        } finally {
            client.close()
        }
    }
}
