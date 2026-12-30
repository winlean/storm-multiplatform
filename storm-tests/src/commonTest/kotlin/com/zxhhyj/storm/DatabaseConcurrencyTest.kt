@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.deleteDbFile
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class DatabaseConcurrencyTest : MultiDriverTest() {

    private object ItemTable : Table("t_item_conc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
    }

    private fun seed(count: Int, db: com.zxhhyj.storm.database.ReadWriteDatabase) {
        runBlocking {
            repeat(count) { i ->
                db.transaction {
                    insert(ItemTable) {
                        this[ItemTable.id] = (i + 1).toLong()
                        this[ItemTable.name] = "row_$i"
                    }
                }
            }
        }
    }

    @Test
    fun singleInstanceServesConcurrentReaders() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            seed(200, db)

            val threadCount = 16
            val perThread = 200
            val localCounts = arrayOfNulls<Long>(threadCount)
            val localErrors = arrayOfNulls<Throwable>(threadCount)

            coroutineScope {
                val jobs = (0 until threadCount).map { idx ->
                    async(Dispatchers.Default) {
                        try {
                            repeat(perThread) {
                                val count = db.form(ItemTable).selectAll().count()
                                localCounts[idx] = count
                            }
                        } catch (t: Throwable) {
                            localErrors[idx] = t
                        }
                    }
                }
                jobs.awaitAll()
            }

            assertEquals(0, localErrors.count { it != null }, "no exception should be thrown")
            assertEquals(
                setOf(200L),
                localCounts.filterNotNull().toSet(),
                "all readers should see count = 200"
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun singleInstanceServesConcurrentWriters() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            val threadCount = 8
            val perThread = 50
            val localErrors = arrayOfNulls<Throwable>(threadCount)

            coroutineScope {
                val jobs = (0 until threadCount).map { idx ->
                    async(Dispatchers.Default) {
                        try {
                            repeat(perThread) { i ->
                                db.transaction {
                                    insert(ItemTable) {
                                        this[ItemTable.name] = "writer_${idx}_$i"
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            localErrors[idx] = t
                        }
                    }
                }
                jobs.awaitAll()
            }

            assertEquals(0, localErrors.count { it != null }, "no exception should be thrown")
            val total = db.form(ItemTable).selectAll().count()
            assertEquals(
                (threadCount * perThread).toLong(),
                total,
                "all written rows should be persisted"
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun mixedConcurrentReadsAndWrites() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            val readerCount = 8
            val writerCount = 8
            val totalThreads = readerCount + writerCount
            val localErrors = arrayOfNulls<Throwable>(totalThreads)

            coroutineScope {
                val readerJobs = (0 until readerCount).map { idx ->
                    async(Dispatchers.Default) {
                        try {
                            repeat(200) {
                                db.form(ItemTable).selectAll().count()
                            }
                        } catch (t: Throwable) {
                            localErrors[idx] = t
                        }
                    }
                }
                val writerJobs = (0 until writerCount).map { idx ->
                    async(Dispatchers.Default) {
                        try {
                            repeat(50) { i ->
                                db.transaction {
                                    insert(ItemTable) {
                                        this[ItemTable.name] = "mixed_${idx}_$i"
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            localErrors[readerCount + idx] = t
                        }
                    }
                }
                readerJobs.awaitAll()
                writerJobs.awaitAll()
            }

            assertEquals(0, localErrors.count { it != null }, "no exception should be thrown")
        } finally {
            db.close()
        }
    }

    @Test
    fun coroutineTransactionsRollbackCorrectly() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            val jobCount = 8
            val perJob = 20
            val localErrors = arrayOfNulls<Throwable>(jobCount * perJob)
            val successFlags = BooleanArray(jobCount * perJob)

            coroutineScope {
                val jobs = (0 until jobCount).map { jobIdx ->
                    async(Dispatchers.Default) {
                        repeat(perJob) { i ->
                            val slot = jobIdx * perJob + i
                            try {
                                if (i % 5 == 0) {
                                    runCatching {
                                        db.transaction {
                                            insert(ItemTable) {
                                                this[ItemTable.name] = "rb_${jobIdx}_$i"
                                            }
                                            error("intentional rollback")
                                        }
                                    }
                                } else {
                                    db.transaction {
                                        insert(ItemTable) {
                                            this[ItemTable.name] = "ok_${jobIdx}_$i"
                                        }
                                    }
                                    successFlags[slot] = true
                                }
                            } catch (t: Throwable) {
                                localErrors[slot] = t
                            }
                        }
                    }
                }
                jobs.awaitAll()
            }

            assertEquals(
                0,
                localErrors.count { it != null },
                "no unexpected exception should be thrown"
            )
            val expected = (jobCount * perJob - jobCount * (perJob / 5)).toLong()
            val total = db.form(ItemTable).selectAll().count()
            assertEquals(expected, total, "rolled-back rows should not be persisted")
            assertEquals(expected.toInt(), successFlags.count { it })
        } finally {
            db.close()
        }
    }

    @Test
    fun independentTransactionsWaitRatherThanShareSavepoints() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            withTimeout(5_000) {
                val firstWritten = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val secondEntered = CompletableDeferred<Unit>()
                val first = async {
                    val failure = assertFailsWith<IllegalStateException> {
                        db.transaction {
                            assertEquals(0, depth)
                            insert(ItemTable) { this[ItemTable.name] = "rolled-back" }
                            firstWritten.complete(Unit)
                            releaseFirst.await()
                            error("roll back first")
                        }
                    }
                    assertEquals("roll back first", failure.message)
                    assertFalse(db.isInTransaction())
                }
                firstWritten.await()
                assertFalse(db.isInTransaction(), "another coroutine's transaction is not ours")
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    assertFalse(db.isInTransaction())
                    db.transaction {
                        secondEntered.complete(Unit)
                        assertEquals(0, depth)
                        assertEquals(0L, db.form(ItemTable).selectAll().count())
                        insert(ItemTable) { this[ItemTable.name] = "committed" }
                    }
                    assertFalse(db.isInTransaction())
                }
                assertNull(
                    withTimeoutOrNull(500) { secondEntered.await() },
                    "SQLite must wait until the independent first transaction ends",
                )
                releaseFirst.complete(Unit)
                first.await()
                second.await()
                assertEquals(
                    listOf("committed"),
                    db.form(ItemTable).selectAll().toList().map { it[ItemTable.name] },
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun cancellingActiveAndWaitingTransactionsReleasesConnection() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL(ItemTable createTable IfNotExists)
        })
        try {
            withTimeout(5_000) {
                val written = CompletableDeferred<Unit>()
                val waitingEntered = CompletableDeferred<Unit>()
                val active = launch {
                    db.transaction {
                        insert(ItemTable) { this[ItemTable.name] = "cancelled-active" }
                        written.complete(Unit)
                        awaitCancellation()
                    }
                }
                written.await()
                val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                    db.transaction {
                        waitingEntered.complete(Unit)
                        insert(ItemTable) { this[ItemTable.name] = "cancelled-waiting" }
                    }
                }
                assertNull(withTimeoutOrNull(500) { waitingEntered.await() })
                waiting.cancelAndJoin()
                active.cancelAndJoin()
                assertFalse(db.isInTransaction())
                db.transaction {
                    assertEquals(0, depth)
                    assertEquals(0L, db.form(ItemTable).selectAll().count())
                    insert(ItemTable) { this[ItemTable.name] = "after-cancellation" }
                }
                assertEquals(
                    listOf("after-cancellation"),
                    db.form(ItemTable).selectAll().toList().map { it[ItemTable.name] },
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun concurrentOpensOfSameFileFailFast() = runOnEachDriver { driver ->
        // 单实例语义：一个 db 文件只能有一个 Database。
        // 当 N 个协程同时为同一文件构造实例时，BEGIN IMMEDIATE 写锁保证只有一个成功，
        // 其余必须以 SQLITE_BUSY 快速失败（默认 busy_timeout = 0）。抛异常正是期望的行为——
        // 静默成功会损坏 storm_meta。
        // Single-instance semantics: a db file must have exactly one Database.
        // When N coroutines race to construct one for the same file, the
        // BEGIN IMMEDIATE write lock means exactly one wins and the rest must
        // fail fast with SQLITE_BUSY (default busy_timeout = 0). Throwing is
        // the desired behavior �?silent success would corrupt storm_meta.
        val path = "build/storm-conc-open.db"
        deleteDbFile(path)

        val coroutineCount = 16
        val outcomes = arrayOfNulls<Throwable>(coroutineCount)

        coroutineScope {
            // 用 Semaphore 让所有协程在同一时刻开始 BEGIN IMMEDIATE，尽可能制造真正的竞态。
            // Use a Semaphore to force all coroutines to start their BEGIN
            // IMMEDIATE at the same instant, maximizing the chance of a real race.
            val gate = Semaphore(permits = coroutineCount)
            val jobs = (0 until coroutineCount).map { idx ->
                async(Dispatchers.Default) {
                    gate.withPermit {
                        try {
                            val db = driver.openFileDb(
                                path,
                                version = 1,
                                onDatabaseCreate = {
                                    execSQL(ItemTable createTable IfNotExists)
                                }
                            )
                            db.close()
                        } catch (t: Throwable) {
                            outcomes[idx] = t
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        deleteDbFile(path)

        val successes = outcomes.count { it == null }
        val failures = outcomes.count { it != null }
        assertTrue(successes >= 1, "at least one coroutine should succeed opening the db")
        assertEquals(
            coroutineCount - successes,
            failures,
            "every other coroutine should fail rather than silently produce a parallel Database"
        )
    }
}
