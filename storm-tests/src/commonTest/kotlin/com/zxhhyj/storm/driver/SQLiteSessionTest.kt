package com.zxhhyj.storm.driver

import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.driver.sqlite.disableCaseSensitiveLike
import com.zxhhyj.storm.driver.sqlite.enableCaseSensitiveLike
import com.zxhhyj.storm.driver.sqlite.foreignKeysEnabled
import com.zxhhyj.storm.driver.sqlite.pragma
import com.zxhhyj.storm.driver.sqlite.pragmaQuery
import com.zxhhyj.storm.plugin.pragmas.Pragmas
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqliteDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SQLiteSessionTest : MultiDriverTest() {
    @Test
    fun plainOpenEnablesForeignKeysBeforeSchemaAndExposesSessionExtensions() = runOnEachDriver { backend ->
        val db = backend.openDb(onDatabaseCreate = { assertTrue(foreignKeysEnabled()) })
        try {
            val reader: Database = db
            db.pragma("user_version", 17)
            assertEquals(17L, reader.pragmaQuery("user_version").single()["user_version"])
            assertFailsWith<IllegalArgumentException> { reader.pragmaQuery("foreign_keys = OFF") }
            assertTrue(reader.foreignKeysEnabled())

            db.pragma("foreign_keys", "OFF")
            db.transaction {
                db.pragma("foreign_keys", 1)
                assertFalse(reader.foreignKeysEnabled())
            }
            assertFalse(reader.foreignKeysEnabled())
            db.pragma("foreign_keys", 1)
            assertTrue(reader.foreignKeysEnabled())
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun openingAnAlreadyConfiguredDriverDoesNotResetIt() = runOnEachDriver { backend ->
        val compatible = object : Dialect by SqliteDialect { override val name = "custom-sqlite" }
        val transport = SQLiteDriver(backend.openConnection(":memory:"), compatible)
        try {
            transport.execute("PRAGMA foreign_keys = OFF")
            val db = openReadWriteDatabase {
                driver = transport
                onDatabaseCreate { assertFalse(foreignKeysEnabled()) }
            }
            try {
                assertFalse(db.foreignKeysEnabled())
            } finally {
                db.shutdown()
            }
        } finally {
            transport.closeAsync()
        }
    }

    @Test
    fun sessionExtensionsRejectDialectsWithoutSessionPragmas() = runOnEachDriver { backend ->
        val otherDialect = object : Dialect by SqliteDialect {
            override fun supports(feature: SqlFeature): Boolean = feature != SqlFeature.SessionPragma && SqliteDialect.supports(feature)
        }
        val db = openReadWriteDatabase { driver = SQLiteDriver(backend.openConnection(":memory:"), otherDialect) }
        try {
            val reader: Database = db
            assertFailsWith<IllegalStateException> { db.enableCaseSensitiveLike() }
            assertFailsWith<IllegalStateException> { db.disableCaseSensitiveLike() }
            assertFailsWith<IllegalStateException> { db.pragma("optimize") }
            assertFailsWith<IllegalStateException> { db.pragma("foreign_keys", 0) }
            assertFailsWith<IllegalStateException> { db.pragma("foreign_keys", "OFF") }
            assertFailsWith<IllegalStateException> { reader.pragmaQuery("foreign_keys") }
            assertFailsWith<IllegalStateException> { reader.foreignKeysEnabled() }
            assertFailsWith<IllegalArgumentException> { Pragmas.onOpen(db, Pragmas.createConfig()) }
        } finally {
            db.shutdown()
        }
    }
}
