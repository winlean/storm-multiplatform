package com.zxhhyj.storm

import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.sqlite.SQLiteConnection
import com.zxhhyj.storm.plugin.entity.Entities
import com.zxhhyj.storm.plugin.entity.Entity
import com.zxhhyj.storm.plugin.entity.EntityTable
import com.zxhhyj.storm.plugin.entity.entities
import com.zxhhyj.storm.plugin.entity.insert
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(AndroidJUnit4::class)
class AndroidDeviceDatabaseTest {
    interface Note : Entity<Note> {
        companion object : Entity.Factory<Note>()
        val id: Long
        var title: String
    }

    private object Notes : EntityTable<Note>("notes") {
        val id = long("id").primaryKey().autoincrement().bindTo(Note::id)
        val title = varchar("note_title").bindTo(Note::title)
    }

    @Test
    fun entityProxyRoundTripOnAndroidRuntime() = runBlocking {
        StormClient(SQLiteDriver(openConnection(":memory:"))) {
            install(Entities)
            onDatabaseCreate { createTable(Notes) }
        }.use { client ->
            val db = client.open()
            val note = Note { title = "Android" }
            val id = db.insert(Notes, note)
            assertEquals(id, note.id)
            assertEquals("Android", db.entities(Notes).first().title)
        }
    }

    @Test
    fun legacyFrameworkConnection() = runBlocking {
        verify(openConnection(":memory:"))
    }

    @Test
    fun androidxFrameworkConnection() = runBlocking {
        verify(AndroidXSQLiteConnection(AndroidSQLiteDriver().open(":memory:")))
    }

    private suspend fun verify(connection: SQLiteConnection) {
        val driver = SQLiteDriver(connection)
        try {
            withTimeout(10_000) {
                driver.execute("CREATE TABLE item(id INTEGER PRIMARY KEY, label TEXT NOT NULL)")
                driver.execute("CREATE TABLE item_ref(item_id INTEGER REFERENCES item(id))")
                assertFailsWith<Throwable> { driver.execute("INSERT INTO item_ref VALUES (999)") }
                val payload = byteArrayOf(1, 0, 127, -1)
                val selected = driver.fetch("SELECT ? AS payload", listOf(payload)).toList().single().value(0)
                check(selected is ByteArray && selected.contentEquals(payload))
                val entered = CompletableDeferred<Unit>()
                val first = launch(Dispatchers.Default) {
                    driver.transaction(immediate = true) {
                        driver.execute("INSERT INTO item(label) VALUES (?)", listOf("rolled-back"))
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
                entered.await()
                val second = async(Dispatchers.Default) {
                    driver.transaction(immediate = true) {
                        assertEquals(0L, driver.fetch("SELECT count(*) FROM item").toList().single().value(0))
                        val inserted = driver.executeInsert("INSERT INTO item(label) VALUES (?)", listOf("outer"))
                        assertEquals(InsertResult(1L, 1L), inserted)
                        assertFailsWith<IllegalStateException> {
                            driver.savepoint("inner") {
                                withContext(Dispatchers.Default) {
                                    driver.execute("INSERT INTO item(label) VALUES (?)", listOf("inner"))
                                }
                                error("rollback savepoint")
                            }
                        }
                        driver.execute("INSERT INTO item(label) VALUES (?)", listOf("committed"))
                    }
                }
                first.cancelAndJoin()
                second.await()
                assertEquals(listOf("outer", "committed"), driver.fetch("SELECT label FROM item ORDER BY id").toList().map { it.value(0) })
            }
        } finally {
            driver.closeAsync()
        }
    }
}
