@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.sqlx4k.Sqlx4kDriver
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * PostgreSQL 路径上的事务语义。
 * 事务原语由 sqlx4k 提供；这些测试固定住 Storm 在其上补充的部分：失败时回滚、嵌套保存点，
 * 以及「未持有事务作用域的函数所发出的写入仍会加入该事务」这一保证。
 *
 * Transaction semantics on the PostgreSQL path.
 *
 * sqlx4k owns the transaction primitives; these tests pin the parts Storm adds
 * on top: rollback on failure, nested savepoints, and the guarantee that a write
 * issued from a function without the transaction in scope still joins it.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresTransactionTest {

    private object Entry : Table("t_pg_entry") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            // 这里也删掉 storm_meta，让每个测试都从全新的模式版本开始，这正是迁移测试所需要的。
            // storm_meta is dropped too so every test starts from a fresh schema
            // version, which is what the migration test needs.
            PostgresEnv.admin()
                .execute("DROP TABLE IF EXISTS ${Entry.tableName}, storm_meta;")
                .getOrThrow()
            db = PostgresEnv.open()
            db.createTable(Entry)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking {
                db.execSQL("DROP TABLE IF EXISTS ${Entry.tableName};")
            }
            db.close()
        }
    }

    private suspend fun count(): Long = db.form(Entry).selectAll().count()

    @Test
    fun transactionCommitsOnSuccess() = runBlocking {
        db.transaction {
            insert(Entry) { this[Entry.name] = "committed" }
        }
        assertEquals(1L, count())
    }

    @Test
    fun transactionRollsBackOnFailure() = runBlocking {
        assertFailsWith<IllegalStateException> {
            db.transaction {
                insert(Entry) { this[Entry.name] = "rolled-back" }
                error("boom")
            }
        }
        assertEquals(0L, count())
    }

    @Test
    fun nestedTransactionRollsBackOnlyTheInnerScope() = runBlocking {
        db.transaction {
            insert(Entry) { this[Entry.name] = "outer" }
            try {
                db.transaction {
                    insert(Entry) { this[Entry.name] = "inner" }
                    error("inner boom")
                }
            } catch (_: IllegalStateException) {
                // 故意吞掉异常：保存点回滚，外层事务继续存活
                // swallowed on purpose: the savepoint rolls back, the outer transaction lives
            }
        }

        assertEquals(
            listOf("outer"),
            db.form(Entry).selectAll().toList().map { it[Entry.name] },
        )
    }

    @Test
    fun writeFromFunctionJoinsTheOuterTransaction() = runBlocking {
        val repository = EntryRepository()

        assertFailsWith<IllegalStateException> {
            db.transaction {
                insert(Entry) { this[Entry.name] = "direct" }
                repository.create(db, "from-repository")
                error("roll everything back")
            }
        }

        assertEquals(
            0L,
            count(),
            "the repository's write must be part of the outer transaction, not a separate one",
        )
    }

    @Test
    fun versionUpgradeRewritesTheMetaRow() = runBlocking {
        db.close()

        val upgraded = ReadWriteDatabase {
            driver = Sqlx4kDriver(db = PostgresEnv.admin(), dialect = PostgreSqlDialect)
            version = 2
            migrations {
                // 一个空操作就足够了：重点在于 writeSchemaVersion 走的是 INSERT … ON CONFLICT
                // 分支，而不是 INSERT OR REPLACE。
                // A no-op step is enough: the point is that writeSchemaVersion goes
                // through the INSERT … ON CONFLICT branch instead of INSERT OR REPLACE.
                migrate(1, 2) { }
            }
        }

        try {
            assertEquals(2, upgraded.version)
            assertEquals(0L, upgraded.form(Entry).selectAll().count())
        } finally {
            upgraded.close()
        }

        // 把模式版本留在 1 供 tearDown 使用，它会在版本 1 处重新打开。
        // Leave the schema version at 1 for tearDown, which reopens at version 1.
        PostgresEnv.admin()
            .execute("UPDATE storm_meta SET value = 1 WHERE key = 'schema_version';")
            .getOrThrow()
        db = PostgresEnv.open()
    }

    private class EntryRepository {
        suspend fun create(db: ReadWriteDatabase, name: String) {
            db.insert(Entry) { this[Entry.name] = name }
        }
    }
}
