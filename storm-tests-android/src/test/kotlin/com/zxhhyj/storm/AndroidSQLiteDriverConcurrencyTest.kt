package com.zxhhyj.storm

import androidx.sqlite.driver.AndroidSQLiteDriver
import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidSQLiteDriverConcurrencyTest {
    @Test
    fun legacyPlatformConnectionPinsTransactionToPhysicalThread() = runBlocking {
        verify(openConnection(":memory:"))
    }

    @Test
    fun androidxFrameworkConnectionPinsTransactionToPhysicalThread() = runBlocking {
        verify(AndroidXSQLiteConnection(AndroidSQLiteDriver().open(":memory:")))
    }

    private suspend fun verify(connection: SQLiteConnection) {
        assertTrue(connection.requiresThreadAffinity)
        assertTrue(connection.hasConnectionPool)
        val driver = SQLiteDriver(connection)
        try {
            assertEquals(0L, driver.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, value INTEGER)"))
            assertFailsWith<IllegalArgumentException> {
                driver.transaction(TransactionOptions(readOnly = true)) { error("unsupported block must not run") }
            }
            assertFailsWith<IllegalArgumentException> {
                driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) { error("unsupported block must not run") }
            }
            assertFailsWith<IllegalArgumentException> {
                driver.transaction(TransactionOptions(immediate = false)) { error("unsupported block must not run") }
            }
            driver.transaction(TransactionOptions()) {
                assertEquals(0L, driver.fetch("SELECT count(*) FROM items").toList().single().value(0))
            }
            assertEquals(InsertResult(1L, 1L), driver.executeInsert("INSERT INTO items(value) VALUES (1)"))
            assertEquals(InsertResult(1L, 2L), driver.executeInsert("INSERT INTO items(value) VALUES (2)"))
            assertEquals(InsertResult(0L, null), driver.executeInsert("INSERT OR IGNORE INTO items(id, value) VALUES (2, 99)"))
            driver.transaction {
                val thread = Thread.currentThread()
                withContext(Dispatchers.Default) {
                    delay(1)
                    assertEquals(1L, driver.execute("INSERT INTO items(value) VALUES (3)"))
                }
                assertSame(thread, Thread.currentThread())
                assertFailsWith<IllegalArgumentException> {
                    driver.savepoint("test") {
                        driver.execute("INSERT INTO items(value) VALUES (99)")
                        delay(1)
                        throw IllegalArgumentException("rollback only savepoint")
                    }
                }
                assertEquals(1L, driver.execute("INSERT INTO items(value) VALUES (4)"))
            }
            assertEquals(listOf(1L, 2L, 3L, 4L), driver.fetch("SELECT value FROM items ORDER BY id").toList().map { it.value(0) as Long })
        } finally {
            driver.closeAsync()
        }
    }
}
