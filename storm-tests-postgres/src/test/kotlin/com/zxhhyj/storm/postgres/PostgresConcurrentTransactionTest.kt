package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
@RunWith(Parameterized::class)
class PostgresConcurrentTransactionTest(private val transport: Transport) {

    enum class Transport { SQLX4K, JDBC }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun transports() = Transport.entries.map { arrayOf(it) }
    }

    private class EntryTable(name: String) : Table(name) {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    private val entry = EntryTable("t_pg_tx_${UUID.randomUUID().toString().replace("-", "")}")
    private lateinit var db: ReadWriteDatabase

    private fun open(): ReadWriteDatabase = when (transport) {
        Transport.SQLX4K -> PostgresEnv.open()
        Transport.JDBC -> {
            val dataSource = PGSimpleDataSource().apply {
                setUrl("jdbc:postgresql://" + PostgresEnv.url.removePrefix("jdbc:").substringAfter("://").substringAfter("@"))
                user = PostgresEnv.user
                password = PostgresEnv.password
            }
            ReadWriteDatabase {
                driver = JdbcDriver(dataSource = dataSource, dialect = PostgreSqlDialect)
                version = 1
            }
        }
    }

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = open()
            db.createTable(entry)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking {
                try {
                    db.execSQL("DROP TABLE IF EXISTS ${entry.tableName};")
                } finally {
                    db.shutdown()
                }
            }
        }
    }

    private suspend fun ReadWriteDatabase.backendPid(): Long =
        (fetch("SELECT pg_backend_pid();").first().value(0) as Number).toLong()

    private suspend fun ReadWriteDatabase.names(): List<String> =
        form(entry).selectAll().toList().map { it[entry.name] }.sorted()

    @Test
    fun independentTransactionsUseDifferentConnectionsAndCommitInParallel() = runBlocking {
        withTimeout(15_000) {
            val firstWritten = CompletableDeferred<Long>()
            val releaseFirst = CompletableDeferred<Unit>()
            val first = async {
                val failure = assertFailsWith<IllegalStateException> {
                    db.transaction {
                        assertEquals(0, depth)
                        assertTrue(db.isInTransaction())
                        db.insert(entry) { this[entry.name] = "rolled-back" }
                        val pid = db.backendPid()
                        firstWritten.complete(pid)
                        releaseFirst.await()
                        assertEquals(pid, db.backendPid())
                        error("roll back first")
                    }
                }
                assertEquals("roll back first", failure.message)
                assertFalse(db.isInTransaction())
            }
            val firstPid = firstWritten.await()
            assertFalse(db.isInTransaction())
            assertFailsWith<IllegalStateException> {
                db.form(entry).selectAll().forUpdate().toList()
            }
            val second = async {
                db.transaction {
                    assertEquals(0, depth)
                    assertTrue(db.isInTransaction())
                    assertNotEquals(firstPid, db.backendPid())
                    assertEquals(emptyList(), db.names())
                    db.insert(entry) { this[entry.name] = "committed" }
                }
                assertFalse(db.isInTransaction())
            }
            second.await()
            assertEquals(listOf("committed"), db.names())
            releaseFirst.complete(Unit)
            first.await()
            assertEquals(listOf("committed"), db.names())
        }
    }

    @Test
    fun cancellingTransactionRollsBackAndDoesNotAffectIndependentCommit() = runBlocking {
        withTimeout(15_000) {
            val firstWritten = CompletableDeferred<Long>()
            val secondWritten = CompletableDeferred<Long>()
            val releaseSecond = CompletableDeferred<Unit>()
            val first = launch {
                db.transaction {
                    insert(entry) { this[entry.name] = "cancelled" }
                    firstWritten.complete(db.backendPid())
                    awaitCancellation()
                }
            }
            val firstPid = firstWritten.await()
            val second = async {
                db.transaction {
                    val pid = db.backendPid()
                    assertNotEquals(firstPid, pid)
                    insert(entry) { this[entry.name] = "committed" }
                    secondWritten.complete(pid)
                    releaseSecond.await()
                    assertEquals(pid, db.backendPid())
                    assertEquals(listOf("committed"), db.names())
                }
            }
            secondWritten.await()
            first.cancelAndJoin()
            releaseSecond.complete(Unit)
            second.await()
            assertFalse(db.isInTransaction())
            assertEquals(listOf("committed"), db.names())
            db.transaction {
                assertEquals(0, depth)
                insert(entry) { this[entry.name] = "after-cancellation" }
            }
            assertEquals(listOf("after-cancellation", "committed"), db.names())
        }
    }

    @Test
    fun cancelledSavepointDoesNotRollBackOuterTransaction() = runBlocking {
        withTimeout(15_000) {
            db.transaction {
                val pid = db.backendPid()
                insert(entry) { this[entry.name] = "outer" }
                coroutineScope {
                    val innerWritten = CompletableDeferred<Unit>()
                    val inner = launch {
                        db.transaction {
                            assertEquals(1, depth)
                            assertEquals(pid, db.backendPid())
                            insert(entry) { this[entry.name] = "cancelled-savepoint" }
                            innerWritten.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    innerWritten.await()
                    inner.cancelAndJoin()
                }
                assertTrue(db.isInTransaction())
                assertEquals(listOf("outer"), db.names())
                db.transaction {
                    assertEquals(1, depth)
                    assertEquals(pid, db.backendPid())
                    insert(entry) { this[entry.name] = "next-savepoint" }
                }
            }
            assertEquals(listOf("next-savepoint", "outer"), db.names())
        }
    }

    @Test
    fun caughtBackendErrorsCannotProduceFalseCommitButSavepointsRecover() = runBlocking {
        assertFailsWith<IllegalStateException> {
            db.transaction {
                db.execSQL("INSERT INTO ${entry.tableName}(id, name) VALUES (1, 'rolled-back')")
                assertFailsWith<UniqueConstraintViolation> {
                    db.execSQL("INSERT INTO ${entry.tableName}(id, name) VALUES (1, 'duplicate')")
                }
            }
        }
        assertTrue(db.names().isEmpty())

        db.transaction {
            db.execSQL("INSERT INTO ${entry.tableName}(id, name) VALUES (2, 'outer')")
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    db.execSQL("INSERT INTO ${entry.tableName}(id, name) VALUES (3, 'nested-discard')")
                    assertFailsWith<UniqueConstraintViolation> {
                        db.fetch("INSERT INTO ${entry.tableName}(id, name) VALUES (2, 'duplicate') RETURNING id").first()
                    }
                }
            }
            assertEquals(listOf("outer"), db.names())
            db.execSQL("INSERT INTO ${entry.tableName}(id, name) VALUES (4, 'after-savepoint')")
        }
        assertEquals(listOf("after-savepoint", "outer"), db.names())
    }

    @Test
    fun interleavedDatabaseTransactionsKeepTheirOwnConnections() = runBlocking {
        val other = open()
        try {
            withTimeout(15_000) {
                val failure = assertFailsWith<IllegalStateException> {
                    db.transaction {
                        assertEquals(0, depth)
                        val aPid = db.backendPid()
                        db.insert(entry) { this[entry.name] = "a-outer" }
                        assertTrue(db.isInTransaction())
                        assertFalse(other.isInTransaction())
                        assertNotEquals(aPid, other.backendPid())
                        assertEquals(emptyList(), other.names())
                        other.transaction {
                            assertEquals(0, depth)
                            val bPid = other.backendPid()
                            assertNotEquals(aPid, bPid)
                            assertTrue(db.isInTransaction())
                            assertTrue(other.isInTransaction())
                            other.insert(entry) { this[entry.name] = "b-committed" }
                            assertEquals(aPid, db.backendPid())
                            assertEquals(listOf("a-outer"), db.names())
                            db.transaction {
                                assertEquals(1, depth)
                                assertEquals(aPid, db.backendPid())
                                assertEquals(bPid, other.backendPid())
                                db.insert(entry) { this[entry.name] = "a-nested" }
                            }
                            assertEquals(aPid, db.backendPid())
                            assertEquals(bPid, other.backendPid())
                            assertEquals(listOf("a-nested", "a-outer"), db.names())
                            assertEquals(listOf("b-committed"), other.names())
                        }
                        assertEquals(aPid, db.backendPid())
                        assertTrue(db.isInTransaction())
                        assertFalse(other.isInTransaction())
                        error("roll back only a")
                    }
                }
                assertEquals("roll back only a", failure.message)
                assertFalse(db.isInTransaction())
                assertFalse(other.isInTransaction())
                assertEquals(listOf("b-committed"), db.names())
                assertEquals(listOf("b-committed"), other.names())
            }
        } finally {
            other.shutdown()
        }
    }
}
