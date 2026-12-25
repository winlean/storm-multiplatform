@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.driver.SupportSQLiteConnection
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.driver.InsertKeySource
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.error.ForeignKeyViolation
import com.zxhhyj.storm.sql.SqlFeature
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidSQLiteBindingAndForeignKeyTest {
    @Test
    fun legacyPlatformBindsNativeTypesAndSparseParameters() = runBlocking {
        verifyBindings(openConnection(":memory:"))
    }

    @Test
    fun androidxPlatformBindsNativeTypesAndSparseParameters() = runBlocking {
        verifyBindings(AndroidXSQLiteConnection(AndroidSQLiteDriver().open(":memory:")))
    }

    @Test
    fun legacyPlatformForeignKeysAndReturningCapability() = runBlocking {
        verifyForeignKeysAndReturning(openConnection(":memory:"))
    }

    @Test
    @Suppress("RestrictedApi")
    fun androidxFrameworkConnectionConfiguresForeignKeysForItsPool() = runBlocking {
        val platform = androidx.sqlite.driver.AndroidSQLiteConnection(SQLiteDatabase.create(null))
        verifyForeignKeysAndReturning(AndroidXSQLiteConnection(platform))
    }

    @Test
    fun androidxPlatformConfiguresForeignKeysForWalPool() = runBlocking {
        val file = RuntimeEnvironment.getApplication().getDatabasePath("storm-framework-fk-pool.db")
        SQLiteDatabase.deleteDatabase(file)
        file.parentFile?.mkdirs()
        try {
            val connection = AndroidSQLiteDriver().open(file.absolutePath)
            check(connection is SupportSQLiteConnection)
            assertTrue(connection.db.enableWriteAheadLogging())
            verifyForeignKeysAndReturning(AndroidXSQLiteConnection(connection))
        } finally {
            SQLiteDatabase.deleteDatabase(file)
        }
    }

    private suspend fun verifyBindings(connection: SQLiteConnection) {
        val driver = SQLiteDriver(connection)
        try {
            val blob = byteArrayOf(0, 42, -1, 127)
            val text = "O'Reilly?"
            val row = driver.fetch(
                "SELECT ?, typeof(?), ?, typeof(?), ?, typeof(?), ?, typeof(?), ?, typeof(?), '?' AS literal",
                listOf(blob, blob, 17L, 17L, 2.5, 2.5, text, text, null, null),
            ).first()
            assertContentEquals(blob, row.value(0) as ByteArray)
            assertEquals("blob", row.value(1))
            assertEquals(17L, row.value(2))
            assertEquals("integer", row.value(3))
            assertEquals(2.5, row.value(4))
            assertEquals("real", row.value(5))
            assertEquals(text, row.value(6))
            assertEquals("text", row.value(7))
            assertEquals(null, row.value(8))
            assertEquals("null", row.value(9))
            assertEquals("?", row.value(10))

            val numbered = driver.fetch("SELECT ?2, ?1, ?2, '?'", listOf(text, blob)).first()
            assertContentEquals(blob, numbered.value(0) as ByteArray)
            assertEquals(text, numbered.value(1))
            assertContentEquals(blob, numbered.value(2) as ByteArray)
            assertEquals("?", numbered.value(3))

            driver.execute("CREATE TABLE bound(value BLOB, label TEXT)")
            assertEquals(1L, driver.execute("INSERT INTO bound VALUES (?, 'literal ?') /* unused ? */", listOf(blob)))
            val selected = driver.fetch("/* ? comment */ SELECT value, label FROM bound WHERE value = ?", listOf(blob)).first()
            assertContentEquals(blob, selected.value(0) as ByteArray)
            assertEquals("literal ?", selected.value(1))
        } finally {
            driver.closeAsync()
        }
    }

    private suspend fun verifyForeignKeysAndReturning(connection: SQLiteConnection) {
        val driver = SQLiteDriver(connection)
        try {
            assertFalse(driver.dialect.supports(SqlFeature.Returning))
            assertEquals(1L, driver.fetch("PRAGMA foreign_keys").first().value(0))
            driver.execute("CREATE TABLE parents(id INTEGER PRIMARY KEY)")
            driver.execute("CREATE TABLE children(id INTEGER PRIMARY KEY, parent_id INTEGER REFERENCES parents(id))")
            driver.transaction {
                assertEquals(1L, driver.fetch("PRAGMA foreign_keys").first().value(0))
                assertFailsWith<ForeignKeyViolation> {
                    driver.execute("INSERT INTO children VALUES (1, 999)")
                }
            }
            assertFailsWith<ForeignKeyViolation> {
                driver.execute("INSERT INTO children VALUES (1, 999)")
            }
            assertEquals(0L, driver.fetch("SELECT count(*) FROM children").first().value(0))
            driver.execute("PRAGMA foreign_keys(OFF)")
            assertEquals(0L, driver.fetch("PRAGMA foreign_keys").first().value(0))
            driver.execute("INSERT INTO children VALUES (1, 999)")
            driver.execute("PRAGMA foreign_keys = TRUE")
            assertFailsWith<ForeignKeyViolation> {
                driver.execute("INSERT INTO children VALUES (2, 999)")
            }

            assertFailsWith<IllegalArgumentException> {
                driver.execute("INSERT INTO parents VALUES (1) RETURNING id")
            }
            assertFailsWith<IllegalArgumentException> {
                driver.fetch("WITH input(id) AS (VALUES (1)) INSERT INTO parents SELECT id FROM input RETURNING id").toList()
            }
            for (keySource in InsertKeySource.entries) {
                assertFailsWith<IllegalArgumentException> {
                    driver.executeInsert("INSERT INTO parents VALUES (1) RETURNING id", keySource = keySource)
                }
            }
            assertEquals(0L, driver.fetch("SELECT count(*) FROM parents").first().value(0))
            assertEquals(InsertResult(1L, 1L), driver.executeInsert("INSERT INTO parents VALUES (1) /* RETURNING is only a comment */"))
            driver.execute("CREATE TABLE words(word TEXT)")
            assertEquals(1L, driver.execute("INSERT INTO words VALUES ('returning')"))
            assertEquals("returning", driver.fetch("SELECT word FROM words").first().value(0))
        } finally {
            driver.closeAsync()
        }
    }
}
