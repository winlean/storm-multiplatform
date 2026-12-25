@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.storm.plugin

import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.client.StormClientConfig
import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteStatement
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.BundledTestDriver
import com.zxhhyj.storm.driver.deleteDbFile
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.plugin.migrations.MigrationMode
import com.zxhhyj.storm.plugin.migrations.Migrations
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationModeTest {

    private object Item : Table("migration_item") {
        val id = long("id").primaryKey()
    }

    private companion object {
        const val META = "CREATE TABLE storm_meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL);"
        const val V1 = "INSERT INTO storm_meta VALUES ('schema_version', 1);"
        const val V2 = "INSERT INTO storm_meta VALUES ('schema_version', 2);"
        const val ITEM = "CREATE TABLE migration_item (id INTEGER PRIMARY KEY);"
        const val READ_VERSION = "SELECT value FROM storm_meta WHERE key = 'schema_version';"
    }

    private class Recorder(private val connection: SQLiteConnection) : SQLiteConnection by connection {
        val statements = mutableListOf<String>()

        override suspend fun executeAsync(sql: String) {
            statements += sql
            connection.executeAsync(sql)
        }

        override suspend fun prepareAsync(sql: String): SQLiteStatement {
            statements += sql
            return connection.prepareAsync(sql)
        }

        fun assertOnlyVerificationReads() {
            val sql = statements.map { it.trimStart().uppercase() }
            assertTrue(sql.any { it.startsWith("SELECT ") && "STORM_META" in it }, statements.toString())
            assertTrue(sql.all { it.startsWith("SELECT ") || it.startsWith("PRAGMA ") && '=' !in it }, statements.toString())
        }
    }

    private suspend fun connection(vararg setup: String, queryOnly: Boolean = true, path: String = ":memory:"): Recorder {
        val connection = BundledTestDriver.openConnection(path)
        for (sql in setup) connection.executeAsync(sql)
        if (queryOnly) connection.executeAsync("PRAGMA query_only = ON;")
        return Recorder(connection)
    }

    private fun Recorder.client(policy: MigrationMode, before: StormClientConfig.() -> Unit = {}) =
        StormClient(SQLiteDriver(this)) {
            before()
            install(Migrations) {
                mode = policy
                version = 2
                onFirstCreate { error("must not create") }
                migrate(1, 2) { error("must not migrate") }
                validateOnOpen(Item)
            }
        }

    @Test
    fun verifyOnlyRejectsFreshDatabaseAndMissingVersionRowWithoutWriting() = runBlocking {
        for (setup in listOf(emptyList(), listOf(META))) {
            val recorder = connection(*setup.toTypedArray())
            recorder.client(MigrationMode.VerifyOnly).use { client ->
                val message = assertFailsWith<IllegalStateException> { client.open() }.message.orEmpty()
                assertTrue("storm_meta" in message && "schema_version" in message, message)
                if (setup.isNotEmpty()) assertTrue("no 'schema_version' row" in message, message)
                recorder.assertOnlyVerificationReads()
            }
        }
    }

    @Test
    fun verifyOnlyRejectsThePersistedVersionWithoutMigrating() = runBlocking {
        val recorder = connection(META, V1, ITEM)
        recorder.client(MigrationMode.VerifyOnly).use { client ->
            val message = assertFailsWith<IllegalStateException> { client.open() }.message.orEmpty()
            assertTrue("v1" in message && "v2" in message, message)
            recorder.assertOnlyVerificationReads()
        }
    }

    @Test
    fun verifyOnlyChecksDeclaredTablesBeforeAnyPluginOpens() = runBlocking {
        val recorder = connection(META, V2, "CREATE TABLE migration_item (wrong INTEGER);")
        var opened = false
        recorder.client(MigrationMode.VerifyOnly) {
            install(object : StormPlugin<Unit> {
                override val key = AttributeKey<Unit>("before-migrations")
                override fun createConfig() = Unit
                override suspend fun onOpen(database: ReadWriteDatabase, config: Unit) { opened = true }
            })
        }.use { client ->
            val message = assertFailsWith<IllegalStateException> { client.open() }.message.orEmpty()
            assertTrue("migration_item" in message && "missing: id" in message, message)
            assertFalse(opened)
            recorder.assertOnlyVerificationReads()
        }
    }

    @Test
    fun verifyOnlyOpensMatchingReadOnlySchema() = runBlocking {
        val recorder = connection(META, V2, ITEM)
        recorder.client(MigrationMode.VerifyOnly).use { client ->
            assertEquals(SchemaManagement.VERIFY_ONLY, client.open().schemaManagement)
            recorder.assertOnlyVerificationReads()
        }
    }

    @Test
    fun offDoesNotIssueAnySqlOnFreshOrExistingDatabase() = runBlocking {
        for (existing in listOf(false, true)) {
            val recorder = if (existing) connection(META, V1) else connection()
            recorder.client(MigrationMode.Off).use { client ->
                val db = client.open()
                assertTrue(recorder.statements.isEmpty(), recorder.statements.toString())
                if (existing) {
                    assertEquals(1L, db.fetch(READ_VERSION).first().value(0))
                } else {
                    assertEquals(0L, db.fetch("SELECT count(*) FROM sqlite_master WHERE type = 'table';").first().value(0))
                }
            }
        }
    }

    @Test
    fun coreOffAndVerifyOnlySkipExplicitWritableSchemaCallbacks() = runBlocking {
        for (policy in listOf(SchemaManagement.OFF, SchemaManagement.VERIFY_ONLY)) {
            for (existing in listOf(false, true)) {
                val path = "build/storm-migration-mode-${policy.name}-$existing.db"
                deleteDbFile(path)
                try {
                    if (existing) BundledTestDriver.openConnection(path).use { seed ->
                        seed.executeAsync(META)
                        seed.executeAsync(if (policy == SchemaManagement.OFF) V1 else V2)
                        seed.executeAsync(ITEM)
                    }
                    val recorder = connection(path = path)
                    suspend fun open() = openReadWriteDatabase {
                        driver = SQLiteDriver(recorder)
                        schemaManagement = policy
                        version = 2
                        validationTables = listOf(Item)
                        migrations { migrate(1, 2) { execSQL("CREATE TABLE unexpected_migration (id INTEGER);") } }
                        onDatabaseCreate { execSQL("CREATE TABLE unexpected_first_create (id INTEGER);") }
                        onCreate { execSQL("CREATE TABLE unexpected_open (id INTEGER);") }
                    }
                    if (policy == SchemaManagement.VERIFY_ONLY && !existing) {
                        assertFailsWith<IllegalStateException> { open() }
                    } else {
                        open().shutdown()
                    }
                    if (policy == SchemaManagement.OFF) {
                        assertTrue(recorder.statements.isEmpty(), recorder.statements.toString())
                    } else {
                        recorder.assertOnlyVerificationReads()
                    }

                    val check = SQLiteDriver(BundledTestDriver.openConnection(path))
                    try {
                        val tables = check.fetch("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name;")
                            .toList().map { it.value(0) }
                        assertEquals(if (existing) listOf("migration_item", "storm_meta") else emptyList(), tables)
                        if (existing) {
                            val expectedVersion = if (policy == SchemaManagement.OFF) 1L else 2L
                            assertEquals(expectedVersion, check.fetch(READ_VERSION).first().value(0))
                        }
                    } finally {
                        check.closeAsync()
                    }
                } finally {
                    deleteDbFile(path)
                }
            }
        }
    }

    @Test
    fun coreExternalStillRunsTheExplicitOpenCallbackInATransaction() = runBlocking {
        val recorder = connection(queryOnly = false)
        openReadWriteDatabase {
            driver = SQLiteDriver(recorder)
            schemaManagement = SchemaManagement.EXTERNAL
            onCreate {
                assertTrue(isInTransaction())
                createTable(Item)
            }
        }.use { db ->
            assertEquals(0L, db.fetch("SELECT count(*) FROM migration_item;").first().value(0))
            assertEquals(0L, db.fetch("SELECT count(*) FROM sqlite_master WHERE name = 'storm_meta';").first().value(0))
        }
    }

    @Test
    fun applyCreatesOrUpgradesInATransactionAndPersistsTheVersion() = runBlocking {
        for (existing in listOf(false, true)) {
            val recorder = if (existing) connection(META, V1, queryOnly = false) else connection(queryOnly = false)
            var created = false
            var migrated = false
            StormClient(SQLiteDriver(recorder)) {
                install(Migrations) {
                    version = 2
                    onFirstCreate {
                        assertTrue(isInTransaction())
                        created = true
                        createTable(Item)
                    }
                    migrate(1, 2) {
                        assertTrue(isInTransaction())
                        migrated = true
                        createTable(Item)
                    }
                    validateOnOpen(Item)
                }
            }.use { client ->
                val db = client.open()
                assertEquals(!existing, created)
                assertEquals(existing, migrated)
                assertEquals(2L, db.fetch(READ_VERSION).first().value(0))
                assertEquals(0L, db.fetch("SELECT count(*) FROM migration_item;").first().value(0))
            }
        }
    }
}
