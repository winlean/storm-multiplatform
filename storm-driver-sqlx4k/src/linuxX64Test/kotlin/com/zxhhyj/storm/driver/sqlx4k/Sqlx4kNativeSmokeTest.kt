package com.zxhhyj.storm.driver.sqlx4k

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * sqlx4k 传输层的 Native 冒烟测试。
 *
 * JVM 集成套件跑的是 sqlx4k 的 JDBC 变体；在 Kotlin/Native 上同一份 Storm 代码走
 * sqlx4k 自己的 FFI 驱动，因此 JVM 侧通过并不能说明 Native 侧如何。这些测试需要
 * 一个可连通的 PostgreSQL 测试数据库。
 *
 * Native smoke test for the sqlx4k transport.
 *
 * The JVM integration suite exercises sqlx4k's JDBC variant; on Kotlin/Native the
 * same Storm code goes through sqlx4k's own FFI driver, so a passing JVM run says
 * nothing about the native one. These tests require a reachable PostgreSQL test database.
 */
class Sqlx4kNativeSmokeTest {

    private object Item : Table("t_native_smoke") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    private object TransactionItem : Table("t_native_tx_smoke") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    private object Bearer : Table("t_native_bearer") {
        val id = varchar("id").primaryKey()
        val status = varchar("status").notNull()
        val note = varchar("note").nullable()
        val createdAt = long("created_at").notNull()
    }

    private object VerifyCode : Table("t_native_code") {
        val id = varchar("id").primaryKey()
        val target = varchar("target").notNull()
        val attempts = int("attempts").notNull()
        val consumedAt = long("consumed_at").nullable()
        val createdAt = long("created_at").notNull()
    }

    private object Token : Table("t_native_token") {
        val id = varchar("id").primaryKey()
        val bearerId = varchar("bearer_id").notNull()
        val kind = varchar("kind").notNull()
        val value = varchar("value").notNull()
    }

    @Test
    fun roundTripWorksOnNative() = runBlocking {
        val db = open()

        try {
            db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            db.createTable(Item)

            val id = db.insert(Item) { this[Item.name] = "native" }
            assertNotNull(id)

            val row = db.form(Item).selectAll().firstOrNull()
            assertNotNull(row)
            assertEquals("native", row[Item.name])
            assertEquals(1L, db.form(Item).selectAll().count())
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
            }
            db.close()
        }
    }

    @Test
    fun joinOverFiveColumnsWorksOnNative() = runBlocking {
        val db = open()

        try {
            db.execSQL("DROP TABLE IF EXISTS ${Token.tableName}, ${Bearer.tableName};")
            db.createTable(Bearer)
            db.createTable(Token)

            db.transaction {
                insert(Bearer) {
                    this[Bearer.id] = "b1"
                    this[Bearer.status] = "active"
                    this[Bearer.createdAt] = 1L
                }
                insert(Token) {
                    this[Token.id] = "b1#email"
                    this[Token.bearerId] = "b1"
                    this[Token.kind] = "email"
                    this[Token.value] = "a@b.c"
                }
            }

            val row = db.form(Token)
                .select(
                    Bearer.id,
                    Bearer.note,
                    Bearer.status,
                    Bearer.createdAt,
                    Token.value,
                )
                .innerJoin(Bearer) { Token.bearerId eq Bearer.id }
                .where { (Token.kind eq "email") and (Token.value eq "a@b.c") }
                .firstOrNull()

            assertNotNull(row)
            assertEquals("b1", row[Bearer.id])
            assertEquals("a@b.c", row[Token.value])
            assertEquals(null, row.getOrNull(Bearer.note))
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${Token.tableName}, ${Bearer.tableName};")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
            }
            db.close()
        }
    }

    private fun open(): ReadWriteDatabase {
        val url = env("STORM_TEST_PG_URL") ?: "postgresql://127.0.0.1:55432/stormtest"
        val user = env("STORM_TEST_PG_USER") ?: "postgres"
        val password = env("STORM_TEST_PG_PASSWORD") ?: ""
        val executor = PostgreSQL(url = url, username = user, password = password)
        return ReadWriteDatabase {
            driver = Sqlx4kDriver(db = executor, dialect = PostgreSqlDialect)
            version = 1
            onDatabaseCreate { }
            onCreate { }
            onClose { }
        }
    }

    @Test
    fun nullableColumnsAndTextPrimaryKeyWorkOnNative() = runBlocking {
        val db = open()

        try {
            db.execSQL("DROP TABLE IF EXISTS ${VerifyCode.tableName};")
            db.createTable(VerifyCode)

            // 对应 t_verify_code 表：一个文本主键加一个 NULL 的 bigint。
            // Mirrors t_verify_code: a text primary key and a NULL bigint.
            db.insert(VerifyCode) {
                this[VerifyCode.id] = "c1"
                this[VerifyCode.target] = "a@b.c"
                this[VerifyCode.attempts] = 0
                this[VerifyCode.consumedAt] = null
                this[VerifyCode.createdAt] = 1L
            }

            val row = db.form(VerifyCode).selectAll().firstOrNull()
            assertNotNull(row)
            assertEquals(null, row.getOrNull(VerifyCode.consumedAt))
            assertEquals(0, row[VerifyCode.attempts])
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${VerifyCode.tableName};")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
            }
            db.close()
        }
    }

    @Test
    fun databaseIsUsableFromAnotherDispatcher() = runBlocking {
        val db = open()

        try {
            db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            db.createTable(Item)

            // 服务器会把请求交给 Ktor 的调度器，而不是打开连接池的那个线程；这里确认跨线程是安全的。
            // A server hands requests to Ktor's dispatcher, not the thread that
            // opened the pool; make sure that crossing threads is safe.
            withContext(Dispatchers.Default) {
                db.insert(Item) { this[Item.name] = "cross-thread" }
                assertEquals(1L, db.form(Item).selectAll().count())
                assertEquals("cross-thread", db.form(Item).selectAll().first()[Item.name])
            }
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${Item.tableName};")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
            }
            db.close()
        }
    }

    @Test
    fun concurrentTransactionsKeepTheirConnectionsAndSurviveCancellation() = runBlocking {
        val db = open()
        try {
            db.execSQL("DROP TABLE IF EXISTS ${TransactionItem.tableName};")
            db.createTable(TransactionItem)

            withTimeout(15_000) {
                val firstWritten = CompletableDeferred<Long>()
                val secondWritten = CompletableDeferred<Unit>()
                val releaseSecond = CompletableDeferred<Unit>()
                val cancelled = launch {
                    db.transaction {
                        val pid = db.backendPid()
                        insert(TransactionItem) { this[TransactionItem.name] = "cancelled" }
                        assertEquals(pid, db.backendPid())
                        firstWritten.complete(pid)
                        awaitCancellation()
                    }
                }
                val firstPid = firstWritten.await()
                val committed = async {
                    db.transaction {
                        val pid = db.backendPid()
                        assertNotEquals(firstPid, pid)
                        assertEquals(emptyList(), db.transactionNames())
                        insert(TransactionItem) { this[TransactionItem.name] = "committed" }
                        secondWritten.complete(Unit)
                        releaseSecond.await()
                        assertEquals(pid, db.backendPid())
                        db.transaction { assertEquals(pid, db.backendPid()) }
                        assertEquals(pid, db.backendPid())
                        assertEquals(listOf("committed"), db.transactionNames())
                    }
                }
                secondWritten.await()
                cancelled.cancelAndJoin()
                releaseSecond.complete(Unit)
                committed.await()

                assertEquals(listOf("committed"), db.transactionNames())
                db.transaction {
                    insert(TransactionItem) { this[TransactionItem.name] = "after-cancellation" }
                }
                assertEquals(listOf("after-cancellation", "committed"), db.transactionNames())
            }
        } finally {
            try {
                db.execSQL("DROP TABLE IF EXISTS ${TransactionItem.tableName};")
            } finally {
                db.shutdown()
            }
        }
    }

    private suspend fun ReadWriteDatabase.backendPid(): Long =
        (fetch("SELECT pg_backend_pid();").first().value(0) as Number).toLong()

    private suspend fun ReadWriteDatabase.transactionNames(): List<String> =
        form(TransactionItem).selectAll().toList().map { it[TransactionItem.name] }.sorted()

    @OptIn(ExperimentalForeignApi::class)
    private fun env(name: String): String? =
        getenv(name)?.toKString()?.takeIf { it.isNotBlank() }
}