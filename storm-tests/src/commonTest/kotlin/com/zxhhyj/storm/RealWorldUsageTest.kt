@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.crud.upsert
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalStormApi::class)
class RealWorldUsageTest : MultiDriverTest() {

    sealed class TriggerEvent {
        object AppLaunch : TriggerEvent()
        object TimeOfDay : TriggerEvent()
        object NetworkState : TriggerEvent()
        data class Calendar(val name: String) : TriggerEvent()
        data class Location(val lat: Double, val lng: Double) : TriggerEvent()
    }

    sealed class Recurrence {
        object Once : Recurrence()
        object Daily : Recurrence()
        object Weekly : Recurrence()
        data class Custom(val daysOfWeek: Set<Int>) : Recurrence()
    }

    sealed class TriggerAction {
        data class ShowNotification(val title: String, val body: String) : TriggerAction()
        data class RunScript(val scriptId: Long) : TriggerAction()
        data class HttpRequest(val url: String, val method: String) : TriggerAction()
    }

    private object TriggerTable : Table("trigger") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val enabled = boolean("enabled")
        val event = varchar("event")
        val recurrence = varchar("recurrence")
        val action = varchar("action")
        val createdAt = long("created_at")
    }

    private object KeywordTable : Table("keyword") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val enabled = boolean("enabled")
        val lastTriggeredAt = long("last_triggered_at").nullable()
        val online = boolean("online")
    }

    private fun TestDriver.openRealWorldDb() = openDb(
        version = 1,
        onDatabaseCreate = {
            execSQL(TriggerTable createTable IfNotExists)
            execSQL(KeywordTable createTable IfNotExists)
        }
    )

    @Test
    fun testCreateTrigger() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(TriggerTable) {
                this[TriggerTable.id] = 1L
                this[TriggerTable.name] = "morning-reminder"
                this[TriggerTable.enabled] = true
                this[TriggerTable.event] = "TimeOfDay"
                this[TriggerTable.recurrence] = "Daily"
                this[TriggerTable.action] = "ShowNotification:Good morning:Time to start"
                this[TriggerTable.createdAt] = 1_700_000_000_000L
            }
        }
        val row = db.transaction {
            db.form(TriggerTable).selectAll().first()
        }
        assertEquals("morning-reminder", row[TriggerTable.name])
        assertEquals(true, row[TriggerTable.enabled])
        db.close()
    }

    @Test
    fun testUpdateTriggerName() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(TriggerTable) {
                this[TriggerTable.id] = 1L
                this[TriggerTable.name] = "old"
                this[TriggerTable.enabled] = true
                this[TriggerTable.event] = "AppLaunch"
                this[TriggerTable.recurrence] = "Once"
                this[TriggerTable.action] = "ShowNotification:a:b"
                this[TriggerTable.createdAt] = 1L
            }
        }
        val updated = db.transaction {
            db.update(TriggerTable)
                .set { this[TriggerTable.name] = "new" }
                .where { TriggerTable.id eq 1L }
                .execute()
        }
        assertTrue(updated >= 1)
        val row = db.transaction {
            db.form(TriggerTable).selectAll().where { TriggerTable.id eq 1L }.first()
        }
        assertEquals("new", row[TriggerTable.name])
        db.close()
    }

    @Test
    fun testDeleteTriggerCascadesManually() = runOnEachDriver { driver ->

        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(TriggerTable) {
                this[TriggerTable.id] = 1L
                this[TriggerTable.name] = "t1"
                this[TriggerTable.enabled] = true
                this[TriggerTable.event] = "AppLaunch"
                this[TriggerTable.recurrence] = "Once"
                this[TriggerTable.action] = "ShowNotification:a:b"
                this[TriggerTable.createdAt] = 1L
            }
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k1"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        db.transaction {
            db.delete(TriggerTable).where { TriggerTable.id eq 1L }.execute()
            db.delete(KeywordTable).where { KeywordTable.id eq 1L }.execute()
        }
        val countT = db.transaction { db.form(TriggerTable).selectAll().count() }
        val countK = db.transaction { db.form(KeywordTable).selectAll().count() }
        assertEquals(0L, countT)
        assertEquals(0L, countK)
        db.close()
    }

    @Test
    fun testToggleTriggerEnabled() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(TriggerTable) {
                this[TriggerTable.id] = 1L
                this[TriggerTable.name] = "t1"
                this[TriggerTable.enabled] = true
                this[TriggerTable.event] = "AppLaunch"
                this[TriggerTable.recurrence] = "Once"
                this[TriggerTable.action] = "ShowNotification:a:b"
                this[TriggerTable.createdAt] = 1L
            }
        }

        db.transaction {
            db.update(TriggerTable)
                .set { this[TriggerTable.enabled] = false }
                .where { TriggerTable.id eq 1L }
                .execute()
        }
        val disabled = db.transaction {
            db.form(TriggerTable).selectAll().first()
        }
        assertEquals(false, disabled[TriggerTable.enabled])

        db.transaction {
            db.update(TriggerTable)
                .set { this[TriggerTable.enabled] = true }
                .where { TriggerTable.id eq 1L }
                .execute()
        }
        val reenabled = db.transaction {
            db.form(TriggerTable).selectAll().first()
        }
        assertEquals(true, reenabled[TriggerTable.enabled])
        db.close()
    }

    @Test
    fun testMarkTriggeredAppendsTimestamp() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "wake-word"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        val ts1 = 1_700_000_001_000L
        db.transaction {
            db.update(KeywordTable)
                .set { this[KeywordTable.lastTriggeredAt] = ts1 }
                .where { KeywordTable.id eq 1L }
                .execute()
        }
        val row1 = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(ts1, row1[KeywordTable.lastTriggeredAt])
        val ts2 = 1_700_000_002_500L
        db.transaction {
            db.update(KeywordTable)
                .set { this[KeywordTable.lastTriggeredAt] = ts2 }
                .where { KeywordTable.id eq 1L }
                .execute()
        }
        val row2 = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(ts2, row2[KeywordTable.lastTriggeredAt])
        db.close()
    }

    @Test
    fun testMarkTriggeredInstant() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        val now = Instant.fromEpochMilliseconds(1_700_000_003_000L)
        db.transaction {
            db.update(KeywordTable)
                .set { this[KeywordTable.lastTriggeredAt] = now.toEpochMilliseconds() }
                .where { KeywordTable.id eq 1L }
                .execute()
        }
        val row = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(now.toEpochMilliseconds(), row[KeywordTable.lastTriggeredAt])
        db.close()
    }

    @Test
    fun testUpsertKeyword() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()

        db.transaction {
            db.upsert(KeywordTable)
                .set {
                    this[KeywordTable.id] = 1L
                    this[KeywordTable.name] = "alpha"
                    this[KeywordTable.enabled] = true
                    this[KeywordTable.lastTriggeredAt] = null
                    this[KeywordTable.online] = false
                }
                .onConflict(KeywordTable.id)
                .execute()
        }
        val first = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals("alpha", first[KeywordTable.name])

        db.transaction {
            db.upsert(KeywordTable)
                .set {
                    this[KeywordTable.id] = 1L
                    this[KeywordTable.name] = "alpha-renamed"
                    this[KeywordTable.enabled] = true
                    this[KeywordTable.lastTriggeredAt] = null
                    this[KeywordTable.online] = false
                }
                .onConflict(KeywordTable.id)
                .execute()
        }
        val second = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals("alpha-renamed", second[KeywordTable.name])
        db.close()
    }

    @Test
    fun testDeleteKeyword() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        db.delete(KeywordTable).where { KeywordTable.id eq 1L }.execute()
        val count = db.transaction { db.form(KeywordTable).selectAll().count() }
        assertEquals(0L, count)
        db.close()
    }

    @Test
    fun testEnableKeywordToggle() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        db.transaction {
            db.update(KeywordTable)
                .set { this[KeywordTable.enabled] = false }
                .where { KeywordTable.id eq 1L }
                .execute()
        }
        val offRow = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(false, offRow[KeywordTable.enabled])
        db.transaction {
            db.update(KeywordTable)
                .set { this[KeywordTable.enabled] = true }
                .where { KeywordTable.id eq 1L }
                .execute()
        }
        val onRow = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(true, onRow[KeywordTable.enabled])
        db.close()
    }

    @Test
    fun testObserveOfflineKeywords() = runOnEachObservedDatabase(KeywordTable) { db ->
        val query = db.form(KeywordTable).selectAll().where { KeywordTable.online eq false }
        withTimeout(2_000) {
            val offline = query.observe().produceIn(this)
            try {
                assertTrue(offline.receive().isEmpty())
                db.transaction {
                    insert(KeywordTable) {
                        this[KeywordTable.id] = 1L
                        this[KeywordTable.name] = "k"
                        this[KeywordTable.enabled] = true
                        this[KeywordTable.lastTriggeredAt] = null
                        this[KeywordTable.online] = false
                    }
                    insert(KeywordTable) {
                        this[KeywordTable.id] = 2L
                        this[KeywordTable.name] = "k-online"
                        this[KeywordTable.enabled] = true
                        this[KeywordTable.lastTriggeredAt] = null
                        this[KeywordTable.online] = true
                    }
                }
                assertEquals(listOf("k"), offline.receive().map { it[KeywordTable.name] })
            } finally {
                offline.cancel()
            }
        }
    }

    @Test
    fun testLastTriggeredAtParsedAsLong() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        val ts = 1_700_000_004_123L
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = ts
                this[KeywordTable.online] = false
            }
        }
        val row = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals(ts, row[KeywordTable.lastTriggeredAt])
        db.close()
    }

    @Test
    fun testLastTriggeredAtNullableWhenAbsent() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "k"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        val row = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertNull(row[KeywordTable.lastTriggeredAt])
        db.close()
    }

    @Test
    fun testCompositeWhereConditions() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "matching"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 2L
                this[KeywordTable.name] = "non-matching"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = true
            }
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 3L
                this[KeywordTable.name] = "matching-but-disabled"
                this[KeywordTable.enabled] = false
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = false
            }
        }
        val rows = db.transaction {
            db.form(KeywordTable).selectAll()
                .where { (KeywordTable.online eq false) and (KeywordTable.enabled eq true) }
                .toList()
        }
        assertEquals(1, rows.size, "only enabled+offline keywords")
        assertEquals("matching", rows[0][KeywordTable.name])
        db.close()
    }

    @Test
    fun testKeywordOnlineFlagIsPersisted() = runOnEachDriver { driver ->
        val db = driver.openRealWorldDb()
        db.transaction {
            db.insert(KeywordTable) {
                this[KeywordTable.id] = 1L
                this[KeywordTable.name] = "hello"
                this[KeywordTable.enabled] = true
                this[KeywordTable.lastTriggeredAt] = null
                this[KeywordTable.online] = true
            }
        }
        val row = db.transaction {
            db.form(KeywordTable).selectAll().first()
        }
        assertEquals("hello", row[KeywordTable.name])
        assertEquals(true, row[KeywordTable.online])
        db.close()
    }
}
