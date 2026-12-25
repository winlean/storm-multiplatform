package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.error.UniqueConstraintViolation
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
 * 数据库错误以 Storm 的类型到达调用方。
 * 否则「邮箱已被占用」只能靠先查后插来发现，而这在并发注册下存在竞态。
 *
 * Database errors reach the caller as Storm types.
 *
 * Without this, "the email is already taken" can only be detected by a
 * check-then-insert, which is racy under concurrent registration.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresErrorMappingTest {

    private object Account : Table("t_pg_account") {
        val id = long("id").primaryKey().autoincrement()
        val email = varchar("email").notNull().unique()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Account.tableName};")
            db.createTable(Account)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking { db.execSQL("DROP TABLE IF EXISTS ${Account.tableName};") }
            db.close()
        }
    }

    @Test
    fun duplicateInsertRaisesUniqueConstraintViolation() = runBlocking {
        db.insert(Account) { this[Account.email] = "taken@example.com" }

        assertFailsWith<UniqueConstraintViolation> {
            db.insert(Account) { this[Account.email] = "taken@example.com" }
        }

        assertEquals(1L, db.form(Account).selectAll().count())
    }

    @Test
    fun classificationReachesTheCallerThroughTransaction() = runBlocking {
        db.insert(Account) { this[Account.email] = "taken@example.com" }

        // 事务回滚，分类后的错误依然会抛出来。
        // The transaction rolls back, and the classified error still surfaces.
        assertFailsWith<UniqueConstraintViolation> {
            db.transaction {
                insert(Account) { this[Account.email] = "taken@example.com" }
            }
        }

        assertEquals(1L, db.form(Account).selectAll().count())
    }
}
