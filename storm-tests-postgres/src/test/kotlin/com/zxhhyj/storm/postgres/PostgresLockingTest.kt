package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.updateVersioned
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.OptimisticLockException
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
import kotlin.test.assertNotNull

/**
 * PostgreSQL 路径上的行锁：悲观锁（`FOR UPDATE`）与乐观锁（版本列），
 * 两者都只有在事务中才有意义。
 *
 * Row locking on the PostgreSQL path: pessimistic (`FOR UPDATE`) and optimistic
 * (version column), both of which only mean something around a transaction.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresLockingTest {

    private object Doc : Table("t_pg_doc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val version = long("version").notNull()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};")
            db.createTable(Doc)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Doc.tableName};") }
            db.close()
        }
    }

    @Test
    fun forUpdateLocksInsideATransaction() = runBlocking {
        db.insert(Doc) {
            this[Doc.name] = "locked"
            this[Doc.version] = 1L
        }

        db.transaction {
            val row = db.form(Doc).selectAll().forUpdate().firstOrNull()
            assertNotNull(row)
            assertEquals("locked", row[Doc.name])
        }
    }

    @Test
    fun forUpdateOfUsesOwningTableAndItsAlias() = runBlocking {
        db.insert(Doc) {
            this[Doc.name] = "locked"
            this[Doc.version] = 1L
        }
        db.transaction {
            val byTable = db.form(Doc).selectAll().forUpdate(Doc.id, Doc.name).first()
            assertEquals("locked", byTable[Doc.name])
            val byAlias = db.form(Doc).selectAll().forUpdate(Doc.id, Doc.name)
                .fromAlias("locked_doc").first()
            assertEquals("locked", byAlias[Doc.name])
        }
    }

    @Test
    fun forUpdateIsRejectedOutsideATransaction() = runBlocking {
        // 没有事务的话，锁会在调用方来得及据此动作之前就消失。
        // Without a transaction the lock would be gone before the caller could act on it.
        assertFailsWith<IllegalStateException> {
            db.form(Doc).selectAll().forUpdate().toList()
        }
        Unit
    }

    @Test
    fun versionedUpdateBumpsAndRejectsStaleWriters() = runBlocking {
        db.insert(Doc) {
            this[Doc.name] = "v1"
            this[Doc.version] = 1L
        }
        val id = db.form(Doc).selectAll().first()!![Doc.id]

        db.updateVersioned(
            table = Doc,
            versionColumn = Doc.version,
            expectedVersion = 1L,
            where = { Doc.id eq id },
        ) {
            this[Doc.name] = "v2"
        }

        val updated = db.form(Doc).selectAll().where { Doc.id eq id }.first()
        assertEquals("v2", updated!![Doc.name])
        assertEquals(2L, updated[Doc.version])

        // 仍持有版本 1 的写入方不得覆盖该行。
        // A writer still holding version 1 must not overwrite the row.
        assertFailsWith<OptimisticLockException> {
            db.updateVersioned(
                table = Doc,
                versionColumn = Doc.version,
                expectedVersion = 1L,
                where = { Doc.id eq id },
            ) {
                this[Doc.name] = "stale"
            }
        }

        assertEquals("v2", db.form(Doc).selectAll().where { Doc.id eq id }.first()!![Doc.name])
    }
}
