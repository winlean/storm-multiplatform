@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.plugin.entity

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.zxhhyj.storm.AndroidXSQLiteConnection
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.blob
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EntityDatabaseTest {
    interface Named {
        var name: String
    }

    interface User : Entity<User>, Named {
        companion object : Entity.Factory<User>()
        val id: Long
        var email: String?
    }

    private object Users : EntityTable<User>("users") {
        val id = long("id").primaryKey().autoincrement().bindTo(User::id)
        val name = varchar("display_name")
            .transform<String>(save = { "db:$it" }, restore = { it.removePrefix("db:") })
            .bindTo(User::name)
        val email = varchar("email").nullable().default("team@example.test").bindTo(User::email)
    }

    interface Ticket : Entity<Ticket> {
        companion object : Entity.Factory<Ticket>()
        var id: Long
    }

    private object Tickets : EntityTable<Ticket>("tickets") {
        val id = long("id").primaryKey().bindTo(Ticket::id)
    }

    private object Directory : EntityTable<User>("directory") {
        val id = long("id").primaryKey().defaultRaw("7").bindTo(User::id)
        val email = varchar("email").nullable().primaryKey().bindTo(User::email)
        val name = varchar("name").bindTo(User::name)
    }

    data class Slug(val text: String)

    interface Document : Entity<Document> {
        companion object : Entity.Factory<Document>()
        var key: Slug
        var title: String
        var bytes: ByteArray
    }

    private object Documents : EntityTable<Document>("documents") {
        val key = varchar("slug").transform(save = Slug::text, restore = ::Slug).primaryKey().bindTo(Document::key)
        val title = varchar("title").bindTo(Document::title)
        val bytes = blob("bytes").bindTo(Document::bytes)
    }

    private fun client(withEntities: Boolean = true): StormClient {
        val driver = SQLiteDriver(AndroidXSQLiteConnection(BundledSQLiteDriver().open(":memory:")))
        return StormClient(driver) {
            if (withEntities) install(Entities)
            onDatabaseCreate { createTable(Users) }
        }
    }

    private fun withDb(withEntities: Boolean = true, test: suspend (ReadWriteDatabase) -> Unit) = runBlocking {
        client(withEntities).use { test(it.open()) }
    }

    private fun Database.userById(key: Long) = entities(Users).where { Users.id eq key }

    @Test
    fun insertAndQueryDistinguishAnUnsetColumnFromSqlNull() = withDb { db ->
        val ada = User { name = "Ada" }
        val adaId = assertNotNull(db.insert(Users, ada))
        val beaId = assertNotNull(db.insert(Users, User { name = "Bea"; email = null }))
        assertEquals(adaId, ada.id)
        assertEquals("db:Ada", db.fetch("SELECT display_name FROM users WHERE id = ?", listOf(adaId)).single().value(0))

        val loaded = db.userById(adaId).rows().single()
        assertEquals(adaId, loaded.id)
        assertEquals("Ada", loaded.name)
        assertEquals("team@example.test", loaded.email)
        assertNull(db.userById(beaId).first().email)
        assertEquals(1L, db.userById(adaId).count())
        assertEquals(setOf(adaId, beaId), db.entities(Users).toList().map { it.id }.toSet())
        assertNull(db.userById(-1L).firstOrNull())
    }

    @Test
    fun flushWritesOnlyTheChangedColumnAndOnlyOnce() = withDb { db ->
        val key = assertNotNull(db.insert(Users, User { name = "before" }))
        val user = db.userById(key).first()
        db.execSQL("CREATE TRIGGER guard_columns BEFORE UPDATE OF id, email ON users " +
                "BEGIN SELECT RAISE(ABORT, 'unchanged column in SET'); END")
        user.name = "after"
        assertEquals(1L, db.flushChanges(user))
        assertEquals("db:after", db.fetch("SELECT display_name FROM users WHERE id = ?", listOf(key)).single().value(0))
        val writes = db.fetch("SELECT total_changes()").single().value(0)
        assertEquals(0L, db.flushChanges(user))
        assertEquals(writes, db.fetch("SELECT total_changes()").single().value(0))
        assertEquals(1L, db.delete(user))
        assertNull(db.userById(key).firstOrNull())
    }

    @Test
    fun zeroIsAUsableKeyButAnUnattachedInstanceCannotUseIt() = withDb { db ->
        db.createTable(Tickets)
        val zero = Ticket { id = 0L }
        assertEquals(0L, db.insert(Tickets, zero))
        val detached = Ticket { id = 0L }
        assertFails { db.flushChanges(detached) }
        assertFails { db.delete(detached) }
        assertEquals(0L, db.entities(Tickets).first().id)
        assertEquals(1L, db.delete(zero))
    }

    @Test
    fun ignoredInsertLeavesTheSameInstanceDetachedAndRetryable() = withDb { db ->
        db.createTable(Tickets)
        db.execSQL("CREATE TRIGGER skip_ticket BEFORE INSERT ON tickets BEGIN SELECT RAISE(IGNORE); END")
        val ticket = Ticket { id = 4L }
        assertNull(db.insert(Tickets, ticket))
        assertEquals(0L, db.entities(Tickets).count())
        assertFails { db.flushChanges(ticket) }
        assertFails { db.delete(ticket) }

        db.execSQL("DROP TRIGGER skip_ticket")
        assertEquals(4L, db.insert(Tickets, ticket))
        assertEquals(1L, db.delete(ticket))
    }

    @Test
    fun compositeDmlNeedsEveryOriginalKeyEvenIfTheMissingPartWasEdited() = withDb { db ->
        db.createTable(Directory)
        for (emailValue in listOf("one", "two", null)) {
            val entry = User { name = emailValue ?: "incomplete"; email = emailValue }
            assertNull(db.insert(Directory, entry))
        }
        val incomplete = db.entities(Directory).where { Directory.name eq "incomplete" }.first()
        incomplete.email = "one"
        incomplete.name = "wrong row"
        assertFails { db.flushChanges(incomplete) }
        assertFails { db.delete(incomplete) }

        val complete = db.entities(Directory).where { Directory.name eq "one" }.first()
        complete.name = "edited"
        assertEquals(1L, db.flushChanges(complete))
        assertEquals(1L, db.delete(complete))
        assertEquals(setOf("two", "incomplete"), db.entities(Directory).toList().map { it.name }.toSet())
    }

    private class Rollback : RuntimeException()

    @Test
    fun textKeyRemainsWritableAcrossRollbackOfAnInPlaceBlobEdit() = withDb { db ->
        db.createTable(Documents)
        val slug = Slug("draft")
        val draft = Document { key = slug; title = "original"; bytes = byteArrayOf(1) }
        assertNull(db.insert(Documents, draft))
        db.execSQL("INSERT INTO documents (slug, title, bytes) VALUES ('other', 'untouched', X'FF')")
        suspend fun readDraft() = db.entities(Documents).where { Documents.key eq slug }.first()

        assertFailsWith<Rollback> {
            db.transaction {
                draft.bytes[0] = 2
                assertEquals(1L, db.flushChanges(draft))
                assertContentEquals(byteArrayOf(2), readDraft().bytes)
                draft.title = "edited after flush"
                throw Rollback()
            }
        }
        assertContentEquals(byteArrayOf(1), readDraft().bytes)
        assertEquals(1L, db.flushChanges(draft))
        val saved = readDraft()
        assertEquals(slug, saved.key)
        assertEquals("edited after flush", saved.title)
        assertContentEquals(byteArrayOf(2), saved.bytes)
        assertEquals(0L, db.flushChanges(draft))
        assertEquals(1L, db.delete(draft))
        assertEquals(Slug("other"), db.entities(Documents).toList().single().key)
    }

    @Test
    fun savepointRollbackRestoresTheDirtyColumnWithoutRedirtyingOuterWrites() = withDb { db ->
        val user = User { name = "original"; email = null }
        val key = assertNotNull(db.insert(Users, user))
        db.transaction {
            user.name = "outer"
            assertEquals(1L, db.flushChanges(user))
            assertFailsWith<Rollback> {
                db.transaction {
                    user.email = "inner@example.test"
                    assertEquals(1L, db.flushChanges(user))
                    assertEquals(1L, db.delete(user))
                    throw Rollback()
                }
            }
            val restored = db.userById(key).first()
            assertEquals("outer", restored.name)
            assertNull(restored.email)
            db.execSQL("UPDATE users SET display_name = 'db:external' WHERE id = ?", listOf(key))
            assertEquals(1L, db.flushChanges(user))
        }
        val saved = db.userById(key).first()
        assertEquals("external", saved.name)
        assertEquals("inner@example.test", saved.email)
    }

    @Test
    fun outerRollbackUndoesAReleasedSavepointsInsertButKeepsLaterEdits() = withDb { db ->
        val draft = User { name = "draft" }
        var oldKey: Long? = null
        assertFailsWith<Rollback> {
            db.transaction {
                db.transaction {
                    oldKey = assertNotNull(db.insert(Users, draft))
                    assertEquals(oldKey, draft.id)
                }
                draft.name = "edited after insert"
                throw Rollback()
            }
        }
        val reserved = assertNotNull(oldKey)
        db.execSQL("INSERT INTO users (id, display_name) VALUES (?, 'db:reserved')", listOf(reserved))
        assertFails { db.flushChanges(draft) }
        assertFails { db.delete(draft) }
        val newKey = assertNotNull(db.insert(Users, draft))
        assertNotEquals(reserved, newKey)
        assertEquals(newKey, draft.id)
        assertEquals("edited after insert", db.userById(newKey).first().name)
        assertEquals("reserved", db.userById(reserved).first().name)
    }

    @Test
    fun rolledBackQueryCannotWriteAnotherRowThatReusesItsKey() = withDb { db ->
        lateinit var escaped: User
        assertFailsWith<Rollback> {
            db.transaction {
                db.insert(Users, User { name = "temporary" })
                escaped = db.entities(Users).first()
                throw Rollback()
            }
        }
        db.execSQL("INSERT INTO users (id, display_name) VALUES (?, 'db:replacement')", listOf(escaped.id))
        escaped.name = "overwrite"
        assertFailsWith<IllegalStateException> { db.flushChanges(escaped) }
        assertFailsWith<IllegalStateException> { db.delete(escaped) }
        assertEquals("replacement", db.entities(Users).first().name)
    }

    @Test
    fun queryRequiresThePluginBeforeATerminalOperation() = withDb(withEntities = false) { db ->
        assertFailsWith<IllegalStateException> { db.entities(Users) }
    }

    @Test
    fun entitiesReadThroughADatabaseViewDoNotAcquireWriteAccess() = withDb { db ->
        val key = assertNotNull(db.insert(Users, User { name = "original" }))
        val view = object : Database by db {}
        val user = view.userById(key).first()
        assertEquals("original", user.name)
        user.name = "read-only edit"
        assertFails { db.flushChanges(user) }
        assertFails { db.delete(user) }
        assertEquals("original", db.userById(key).first().name)
    }

    @Test
    fun sameNumericIdOnAnotherDatabaseDoesNotTransferAttachment() = withDb { owner ->
        client().use { otherClient ->
            val other = otherClient.open()
            val user = User { name = "owner" }
            val key = assertNotNull(owner.insert(Users, user))
            other.execSQL("INSERT INTO users (id, display_name) VALUES (?, 'db:other')", listOf(key))
            user.name = "owner edit"
            assertFails { other.flushChanges(user) }
            assertFails { other.delete(user) }
            assertEquals(1L, owner.flushChanges(user))
            owner.close()
            assertFailsWith<IllegalStateException> { owner.entities(Users) }
            assertEquals("other", other.userById(key).first().name)
        }
    }
}
