package com.zxhhyj.storm.postgres

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 迁移真实仓库之前的试运行。
 * `star-music/server-native` 的 `PgUserRepository` 目前是手写的 sqlx4k SQL；这里用 Storm 的 DSL
 * 复刻它的形态（一条用户行加一条身份行，通过连接两者来查询），并在真实 PostgreSQL 上运行。
 * 目的在于：在改动应用仓库之前，先弄清 DSL 究竟能不能表达那段代码。
 *
 * Dry run of porting a real repository.
 *
 * `star-music/server-native`'s `PgUserRepository` is hand-written sqlx4k SQL today;
 * this mirrors its shape (a user row plus an identity row, looked up by joining the
 * two) using Storm's DSL, and runs it against a real PostgreSQL. The point is to
 * find out whether the DSL can express that code at all before touching the
 * application repository.
 */
@OptIn(ExperimentalStormApi::class)
class PostgresRepositoryTest {

    private object Users : Table("t_pg_user") {
        val id = varchar("id").primaryKey()
        val passwordHash = varchar("pwd_hash").notNull()
        val status = varchar("status").notNull()
        val createdAt = long("created_at").notNull()
    }

    private object Identities : Table("t_pg_identity") {
        val id = varchar("id").primaryKey()
        val userId = varchar("user_id").notNull()
        val kind = varchar("kind").notNull()
        val value = varchar("value").notNull()
    }

    data class UserRecord(
        val id: String,
        val passwordHash: String,
        val status: String,
        val createdAt: Long,
        val email: String,
    )

    private lateinit var db: ReadWriteDatabase
    private lateinit var repository: UserRepository

    @Before
    fun setUp() {
        PostgresEnv.assumeAvailable()
        runBlocking {
            db = PostgresEnv.open()
            db.execSQL("DROP TABLE IF EXISTS ${Identities.tableName}, ${Users.tableName};")
            db.createTable(Users)
            db.createTable(Identities)
            repository = UserRepository(db)
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            runBlocking {
                db.execSQL("DROP TABLE IF EXISTS ${Identities.tableName}, ${Users.tableName};")
            }
            db.close()
        }
    }

    @Test
    fun createWritesBothRowsInOneTransaction() = runBlocking {
        assertTrue(repository.create("u1", "hash", "alice@example.com", now = 1_700_000_000_000L))

        assertEquals(1L, db.form(Users).selectAll().count())
        assertEquals(1L, db.form(Identities).selectAll().count())

        val found = repository.findByEmail("alice@example.com")
        assertNotNull(found)
        assertEquals("u1", found.id)
        assertEquals("hash", found.passwordHash)
        assertEquals("alice@example.com", found.email)
    }

    @Test
    fun duplicateEmailIsRejected() = runBlocking {
        assertTrue(repository.create("u1", "hash", "alice@example.com", 1L))
        assertFalse(repository.create("u2", "hash2", "alice@example.com", 2L))

        assertEquals(1L, db.form(Users).selectAll().count())
        assertEquals(1L, db.form(Identities).selectAll().count())
    }

    @Test
    fun findByEmailJoinsIdentityAndUser() = runBlocking {
        repository.create("u1", "hash", "alice@example.com", 10L)
        repository.create("u2", "hash2", "bob@example.com", 20L)

        val bob = repository.findByEmail("bob@example.com")
        assertNotNull(bob)
        assertEquals("u2", bob.id)
        assertEquals(20L, bob.createdAt)
        assertNull(repository.findByEmail("nobody@example.com"))
    }

    @Test
    fun updatePasswordReportsAffectedRows() = runBlocking {
        repository.create("u1", "old-hash", "alice@example.com", 1L)

        assertEquals(1L, repository.updatePassword("u1", "new-hash"))
        assertEquals("new-hash", repository.findByEmail("alice@example.com")?.passwordHash)
        assertEquals(0L, repository.updatePassword("missing", "x"))
    }

    private class UserRepository(private val db: ReadWriteDatabase) {

        suspend fun findByEmail(email: String): UserRecord? =
            db.form(Identities)
                .select(
                    Users.id,
                    Users.passwordHash,
                    Users.status,
                    Users.createdAt,
                    Identities.value,
                )
                .innerJoin(Users) { Identities.userId eq Users.id }
                .where { (Identities.kind eq "email") and (Identities.value eq email) }
                .firstOrNull()
                ?.let { row ->
                    UserRecord(
                        id = row[Users.id],
                        passwordHash = row[Users.passwordHash],
                        status = row[Users.status],
                        createdAt = row[Users.createdAt],
                        email = row[Identities.value],
                    )
                }

        suspend fun create(id: String, passwordHash: String, email: String, now: Long): Boolean =
            db.transaction {
                val exists = db.form(Identities).selectAll()
                    .where { (Identities.kind eq "email") and (Identities.value eq email) }
                    .count() > 0L
                if (exists) return@transaction false

                insert(Users) {
                    this[Users.id] = id
                    this[Users.passwordHash] = passwordHash
                    this[Users.status] = "active"
                    this[Users.createdAt] = now
                }
                insert(Identities) {
                    this[Identities.id] = "$id#email"
                    this[Identities.userId] = id
                    this[Identities.kind] = "email"
                    this[Identities.value] = email
                }
                true
            }

        suspend fun updatePassword(id: String, passwordHash: String): Long =
            db.update(Users).set {
                this[Users.passwordHash] = passwordHash
            }.where { Users.id eq id }.execute()
    }
}
