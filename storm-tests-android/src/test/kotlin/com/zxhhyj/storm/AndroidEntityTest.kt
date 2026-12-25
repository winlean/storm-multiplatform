package com.zxhhyj.storm

import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.plugin.entity.*
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.long
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidEntityTest {
    interface Task : Entity<Task> {
        companion object : Entity.Factory<Task>()
        val id: Long
        var isDone: Boolean
    }

    private object Tasks : EntityTable<Task>("tasks") {
        val id = long("id").primaryKey().autoincrement().bindTo(Task::id)
        val done = boolean("done_flag").bindTo(Task::isDone)
    }

    @Test
    fun androidSqlitePersistsAndRollsBackProxiedProperties() = runBlocking {
        StormClient(SQLiteDriver(openConnection(":memory:"))) {
            install(Entities)
            onDatabaseCreate { createTable(Tasks) }
        }.use { client ->
            val db = client.open()
            val task = Task { isDone = false }
            val key = assertNotNull(db.insert(Tasks, task))
            assertEquals(key, task.id)
            val loaded: Task = db.entities(Tasks).where { id eq key }.first()
            assertFalse(loaded.isDone)
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    loaded.isDone = true
                    assertEquals(1L, db.flushChanges(loaded))
                    error("roll back the update")
                }
            }
            assertFalse(db.entities(Tasks).first().isDone)
            assertEquals(1L, db.flushChanges(loaded))
            assertTrue(db.entities(Tasks).first().isDone)
            assertEquals(1L, db.delete(loaded))
        }
    }
}
