@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.jsonb
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 针对真实 PostgreSQL 的 JDBC 传输实现。
 * 与 sqlx4k 测试套件使用相同的场景：如果两种传输实现表现不一致，调用方就会因平台选用哪一个
 * 而得到不同的行为。
 *
 * The JDBC transport against a real PostgreSQL.
 *
 * Same scenarios as the sqlx4k suite: if the two transports disagree, callers would
 * get different behaviour depending on which one their platform uses.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresJdbcTest {

    private object Doc : Table("t_pg_jdbc_doc") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
        val note = varchar("note").nullable()
        val active = boolean("active").notNull()
        val meta = jsonb("meta").nullable()
    }

    private lateinit var db: ReadWriteDatabase

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = open()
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

    private fun open(): ReadWriteDatabase {
        val dataSource = PGSimpleDataSource().apply {
            // PG JDBC 要求 `jdbc:postgresql://host:port/db` 这种形式，而且用户名要单独传入，
            // 不从 URL 里解析。
            // PG JDBC wants `jdbc:postgresql://host:port/db`, and takes the user
            // separately instead of reading it out of the URL.
            setUrl(jdbcUrl(PostgresEnv.url))
            user = PostgresEnv.user
            password = PostgresEnv.password
        }
        return ReadWriteDatabase {
            driver = JdbcDriver(dataSource = dataSource, dialect = PostgreSqlDialect)
            version = 1
            onDatabaseCreate { }
            onCreate { }
            onClose { }
        }
    }

    private fun jdbcUrl(raw: String): String {
        val scheme = raw.removePrefix("jdbc:").substringAfter("://")
        return "jdbc:postgresql://" + scheme.substringAfter("@")
    }

    @Test
    fun crudRoundTripThroughJdbc() = runBlocking {
        val id = db.insert(Doc) {
            this[Doc.name] = "jdbc"
            this[Doc.note] = null
            this[Doc.active] = true
            this[Doc.meta] = """{"via":"jdbc"}"""
        }
        assertTrue(assertNotNull(id) > 0, "insert() must return the generated id through RETURNING, got $id")

        val row = db.form(Doc).selectAll().where { Doc.id eq id }.firstOrNull()
        assertNotNull(row)
        assertEquals("jdbc", row[Doc.name])
        assertNull(row.getOrNull(Doc.note))
        assertEquals(true, row[Doc.active])
        assertTrue(row.getOrNull(Doc.meta)!!.contains("jdbc"))

        assertEquals(1L, db.update(Doc).set { this[Doc.name] = "renamed" }.where { Doc.id eq id }.execute())
        assertEquals("renamed", db.form(Doc).selectAll().where { Doc.id eq id }.first()!![Doc.name])
        assertEquals(1L, db.form(Doc).selectAll().count())
    }

    @Test
    fun transactionsAndSavepointsWorkThroughJdbc() = runBlocking {
        assertFailsWith<IllegalStateException> {
            db.transaction {
                insert(Doc) { this[Doc.name] = "rolled-back"; this[Doc.active] = true }
                error("boom")
            }
        }
        assertEquals(0L, db.form(Doc).selectAll().count())

        db.transaction {
            insert(Doc) { this[Doc.name] = "outer"; this[Doc.active] = true }
            try {
                db.transaction {
                    insert(Doc) { this[Doc.name] = "inner"; this[Doc.active] = true }
                    error("inner boom")
                }
            } catch (_: IllegalStateException) {
                // 保存点回滚，外层事务继续存活
                // the savepoint rolls back, the outer transaction survives
            }
        }

        assertEquals(
            listOf("outer"),
            db.form(Doc).selectAll().toList().map { it[Doc.name] },
        )
    }

    @Test
    fun uniqueViolationsAreClassifiedThroughJdbc() = runBlocking {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS ux_pg_jdbc_doc_name ON ${Doc.tableName} (name);")
        db.insert(Doc) { this[Doc.name] = "taken"; this[Doc.active] = true }

        assertFailsWith<UniqueConstraintViolation> {
            db.insert(Doc) { this[Doc.name] = "taken"; this[Doc.active] = true }
        }
        Unit
    }

}
