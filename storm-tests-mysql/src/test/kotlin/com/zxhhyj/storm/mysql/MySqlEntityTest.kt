package com.zxhhyj.storm.mysql

import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.dropTable
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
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
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class MySqlEntityTest {
    interface Entry : Entity<Entry> {
        companion object : Entity.Factory<Entry>()
        val id: Long
        var label: String
    }

    private class Entries(name: String) : EntityTable<Entry>(name) {
        val id = long("id").primaryKey().autoincrement().bindTo(Entry::id)
        val label = varchar("entry_label").default("draft").bindTo(Entry::label)
    }

    private class Rollback : RuntimeException()

    @Test
    fun defaultInsertAndWritesAfterSavepointRollback() = runBlocking {
        assumeTrue(
            "Configure STORM_TEST_MYSQL_* to run the MariaDB entity smoke test.",
            System.getenv().keys.any { it.startsWith("STORM_TEST_MYSQL_") } || System.getenv("STORM_TEST_REQUIRE_DATABASES") == "1",
        )
        MySqlEnv.assumeAvailable()
        val entries = Entries("storm_entity_${UUID.randomUUID().toString().replace("-", "")}")
        val driver = JdbcDriver(MySqlEnv.pooledJdbcDataSource(), MySqlDialect)
        StormClient(driver) {
            schemaManagement(SchemaManagement.OFF)
            install(Entities)
        }.use { client ->
            val db = client.open()
            db.createTable(entries)
            try {
                val entry = Entry()
                val key = assertNotNull(db.insert(entries, entry))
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
                    assertEquals("draft", db.entities(entries).first().label)
                    assertEquals(1L, db.flushChanges(entry))
                }
                assertEquals("edited", db.entities(entries).first().label)
                assertEquals(1L, db.delete(entry))
                assertEquals(0L, db.entities(entries).count())
            } finally {
                db.dropTable(entries)
            }
        }
    }
}
