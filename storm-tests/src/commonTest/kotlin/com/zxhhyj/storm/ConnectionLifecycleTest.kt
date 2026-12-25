package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.StormDriver
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * 关闭操作是幂等的，而挂起版本会真正释放句柄——服务端是在协程里关闭连接池，
 * 而不是通过 `AutoCloseable.close`。
 *
 * Closing is idempotent, and the suspending variant really releases the handle — a
 * server shuts its pool down from a coroutine, not from `AutoCloseable.close`.
 */
class ConnectionLifecycleTest : MultiDriverTest() {

    private object Item : Table("t_lifecycle_item") {
        val id = long("id").primaryKey()
    }

    @Test
    fun closeIsIdempotent() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = { createTable(Item, ifNotExists = true) })

        db.close()
        db.close()
    }

    @Test
    fun shutdownIsIdempotentAndReleasesTheHandle() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = { createTable(Item, ifNotExists = true) })
        assertEquals(0L, db.form(Item).selectAll().count())

        db.shutdown()
        db.shutdown()

        assertFailsWith<Throwable> { db.form(Item).selectAll().count() }
    }

    @Test
    fun suspendingOpenWorksOnTheDriverDispatcher() = runOnEachDriver { driver ->
        val transport = SQLiteDriver(driver.openConnection(":memory:"))
        withTimeout(5_000) {
            withContext(transport.ioContext) {
                val db = openReadWriteDatabase {
                    this.driver = transport
                    onDatabaseCreate { createTable(Item) }
                }
                try {
                    assertEquals(0L, db.form(Item).selectAll().count())
                } finally {
                    db.shutdown()
                }
            }
        }
    }

    @Test
    fun externallyManagedSchemaDoesNotCreateStormMetadata() = runOnEachDriver { driver ->
        val transport = SQLiteDriver(driver.openConnection(":memory:"))
        transport.execute("CREATE TABLE t_lifecycle_item (id INTEGER PRIMARY KEY);")
        var opened = false
        val db = openReadWriteDatabase {
            this.driver = transport
            schemaManagement = SchemaManagement.EXTERNAL
            onCreate {
                assertEquals(0L, form(Item).selectAll().count())
                opened = true
            }
        }
        try {
            assertEquals(true, opened)
            assertEquals(SchemaManagement.EXTERNAL, db.schemaManagement)
            assertNull(db.fetch("SELECT name FROM sqlite_master WHERE name = 'storm_meta';").firstOrNull())
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun externalSchemaRejectsManagedMigrationsAndClosesTheDriver() = runOnEachDriver { driver ->
        val transport = SQLiteDriver(driver.openConnection(":memory:"))
        assertFailsWith<IllegalArgumentException> {
            openReadWriteDatabase {
                this.driver = transport
                schemaManagement = SchemaManagement.EXTERNAL
                migrations { migrate(1, 2) { error("must not run") } }
            }
        }
        assertFailsWith<IllegalStateException> { transport.execute("SELECT 1;") }
    }

    @Test
    fun cancellingInitializationClosesTheConnection() = runOnEachDriver { driver ->
        val transport = SQLiteDriver(driver.openConnection(":memory:"))
        withTimeout(5_000) {
            val initializing = CompletableDeferred<Unit>()
            val opening = launch {
                openReadWriteDatabase {
                    this.driver = transport
                    onDatabaseCreate {
                        initializing.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            initializing.await()
            opening.cancelAndJoin()
            assertFailsWith<IllegalStateException> { transport.execute("SELECT 1;") }
            transport.closeAsync()
        }
    }

    @Test
    fun shutdownAfterCloseWaitsForAdmittedTransaction() = runOnEachDriver { driver ->
        var closeCalls = 0
        val db = driver.openDb(
            onDatabaseCreate = { createTable(Item) },
            onClose = { closeCalls++ },
        )
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val transaction = async {
                db.transaction {
                    entered.complete(Unit)
                    release.await()
                    insert(Item) { this[Item.id] = 1L }
                }
            }
            entered.await()
            db.close()
            val shutdown = async { db.shutdown() }
            assertNull(withTimeoutOrNull(100) { shutdown.await() })
            assertFailsWith<IllegalStateException> { db.form(Item).selectAll().count() }
            release.complete(Unit)
            transaction.await()
            shutdown.await()
            db.shutdown()
            assertEquals(1, closeCalls)
        }
    }

    @Test
    fun committedCleanupFailureNotifiesOnlyTheDatabaseThatCommitted() = runOnEachDriver { driver ->
        val delegate = SQLiteDriver(driver.openConnection(":memory:"))
        val transport = object : StormDriver by delegate {
            var failAfterCommit = false

            override suspend fun <T> transaction(options: TransactionOptions, block: suspend () -> T): T {
                val result = delegate.transaction(options, block)
                if (failAfterCommit) throw TransactionCommittedException("committed, cleanup failed", IllegalStateException("cleanup"), this)
                return result
            }
        }
        useObservedDatabase(transport, Item) { committedDb ->
            val rollbackDriver = SQLiteDriver(driver.openConnection(":memory:"))
            useObservedDatabase(rollbackDriver, Item) { rolledBackDb ->
                transport.failAfterCommit = true
                withTimeout(5_000) {
                    val committed = committedDb.observe(Item) { it.form(Item).selectAll().count() }.produceIn(this)
                    val rolledBack = rolledBackDb.observe(Item) { it.form(Item).selectAll().count() }.produceIn(this)
                    try {
                        assertEquals(0L, committed.receive())
                        assertEquals(0L, rolledBack.receive())
                        assertFailsWith<TransactionCommittedException> {
                            rolledBackDb.transaction {
                                insert(Item) { this[Item.id] = 2L }
                                committedDb.transaction { insert(Item) { this[Item.id] = 1L } }
                            }
                        }
                        assertEquals(1L, committed.receive())
                        assertNull(withTimeoutOrNull(150) { rolledBack.receive() })
                        assertEquals(0L, rolledBackDb.form(Item).selectAll().count())
                    } finally {
                        committed.cancel()
                        rolledBack.cancel()
                    }
                }
            }
        }
    }

    @Test
    fun shutdownFromTransactionIsRejectedWithoutClosingDatabase() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(Item) })
        try {
            db.transaction {
                assertFailsWith<IllegalStateException> { db.shutdown() }
                insert(Item) { this[Item.id] = 1L }
            }
            assertEquals(1L, db.form(Item).selectAll().count())
        } finally {
            db.shutdown()
        }
    }
}
