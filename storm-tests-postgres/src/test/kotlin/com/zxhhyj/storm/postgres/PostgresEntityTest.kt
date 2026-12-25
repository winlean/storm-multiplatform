package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import com.zxhhyj.storm.plugin.entity.Entities
import com.zxhhyj.storm.plugin.entity.Entity
import com.zxhhyj.storm.plugin.entity.EntityTable
import com.zxhhyj.storm.plugin.entity.delete
import com.zxhhyj.storm.plugin.entity.entities
import com.zxhhyj.storm.plugin.entity.flushChanges
import com.zxhhyj.storm.plugin.entity.insert
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class PostgresEntityTest {
    interface Entry : Entity<Entry> {
        companion object : Entity.Factory<Entry>()
        val id: Long
        var label: String
    }

    private object Entries : EntityTable<Entry>("entity_entries") {
        val id = long("id").primaryKey().autoincrement().bindTo(Entry::id)
        val label = varchar("entry_label").default("draft").bindTo(Entry::label)
    }

    private class Rollback : RuntimeException()

    @Test
    fun defaultInsertAndWritesAfterSavepointRollback() = runBlocking {
        assumeTrue(
            "Set STORM_TEST_PG_URL to run the PostgreSQL entity smoke test.",
            System.getenv("STORM_TEST_PG_URL") != null || System.getenv("STORM_TEST_REQUIRE_DATABASES") == "1",
        )
        PostgresEnv.withIsolatedSchema { schema ->
            val driver = JdbcDriver(PostgresEnv.jdbcDataSource(schema), PostgreSqlDialect)
            StormClient(driver) {
                schemaManagement(SchemaManagement.OFF)
                install(Entities)
            }.use { client ->
                val db = client.open()
                db.createTable(Entries)
                val entry = Entry()
                val key = assertNotNull(db.insert(Entries, entry))
                assertEquals(key, entry.id)
                entry.label = "edited"
                db.transaction {
                    assertFailsWith<Rollback> {
                        db.transaction {
                            assertEquals(1L, db.flushChanges(entry))
                            assertEquals(1L, db.delete(entry))
                            throw Rollback()
                        }
                    }
                    assertEquals("draft", db.entities(Entries).first().label)
                    assertEquals(1L, db.flushChanges(entry))
                }
                assertEquals("edited", db.entities(Entries).first().label)
                assertEquals(1L, db.delete(entry))
                assertEquals(0L, db.entities(Entries).count())
            }
        }
    }
}
