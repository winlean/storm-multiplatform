@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class CompositePrimaryKeyTest : MultiDriverTest() {

    private object UserRole : Table("t_user_role") {
        val userId = int("user_id").primaryKey()
        val roleId = int("role_id").primaryKey()
        val grantedAt = long("granted_at")
    }

    private object SinglePkTable : Table("t_single_pk") {
        val id = int("id").primaryKey()
        val name = varchar("name")
    }

    private fun TestDriver.openUserRoleDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(UserRole createTable IfNotExists)
    })

    @Test
    fun compositePkDdlHasTableLevelConstraint() {

        val ddl = UserRole createTable IfNotExists
        assertEquals(
            "CREATE TABLE IF NOT EXISTS \"t_user_role\" (" +
                    "\"user_id\" INTEGER NOT NULL, " +
                    "\"role_id\" INTEGER NOT NULL, " +
                    "\"granted_at\" INTEGER NOT NULL, " +
                    "PRIMARY KEY (\"user_id\", \"role_id\")" +
                    ");",
            ddl,
        )

        assertTrue(
            "\"user_id\" INTEGER NOT NULL PRIMARY KEY" !in ddl,
            "composite PK must not emit per-column PRIMARY KEY on user_id",
        )
        assertTrue(
            "\"role_id\" INTEGER NOT NULL PRIMARY KEY" !in ddl,
            "composite PK must not emit per-column PRIMARY KEY on role_id",
        )
    }

    @Test
    fun singlePkDdlStaysInline() = runOnEachDriver { _ ->
        val ddl = SinglePkTable createTable IfNotExists
        assertEquals(
            "CREATE TABLE IF NOT EXISTS \"t_single_pk\" (" +
                    "\"id\" INTEGER NOT NULL PRIMARY KEY, " +
                    "\"name\" TEXT NOT NULL" +
                    ");",
            ddl,
            "single-column PK must continue to render as an inline modifier",
        )
    }

    @Test
    fun insertAndQueryByCompositePk() = runOnEachDriver { driver ->
        val db = driver.openUserRoleDb()
        db.transaction {
            insert(UserRole) {
                this[UserRole.userId] = 1
                this[UserRole.roleId] = 10
                this[UserRole.grantedAt] = 1_700_000_000L
            }
            insert(UserRole) {
                this[UserRole.userId] = 1
                this[UserRole.roleId] = 20
                this[UserRole.grantedAt] = 1_700_000_001L
            }
            insert(UserRole) {
                this[UserRole.userId] = 2
                this[UserRole.roleId] = 10
                this[UserRole.grantedAt] = 1_700_000_002L
            }
        }
        val count = db.transaction { db.form(UserRole).selectAll().count() }
        assertEquals(3L, count, "all three user-role pairs should be present")
        db.close()
    }

    @Test
    fun compositePkRejectsDuplicatePair() = runOnEachDriver { driver ->
        val db = driver.openUserRoleDb()
        db.transaction {
            insert(UserRole) {
                this[UserRole.userId] = 1
                this[UserRole.roleId] = 10
                this[UserRole.grantedAt] = 1L
            }
        }
        val threw = runCatching {
            db.transaction {
                insert(UserRole) {
                    this[UserRole.userId] = 1
                    this[UserRole.roleId] = 10
                    this[UserRole.grantedAt] = 2L
                }
            }
        }.isFailure
        assertTrue(
            threw,
            "INSERT-ing a duplicate (userId, roleId) pair must fail with a UNIQUE/PRIMARY KEY violation",
        )

        val survivor = db.transaction { db.form(UserRole).selectAll().firstOrNull() }
        assertNotNull(survivor)
        assertEquals(1L, survivor[UserRole.grantedAt])
        db.close()
    }

    @Test
    fun compositePkAllowsDifferentSecondColumn() = runOnEachDriver { driver ->

        val db = driver.openUserRoleDb()
        db.transaction {
            insert(UserRole) {
                this[UserRole.userId] = 1
                this[UserRole.roleId] = 10
                this[UserRole.grantedAt] = 1L
            }
            insert(UserRole) {
                this[UserRole.userId] = 1
                this[UserRole.roleId] = 20
                this[UserRole.grantedAt] = 2L
            }
        }
        val rows = db.transaction {
            db.form(UserRole)
                .selectAll()
                .where { UserRole.userId eq 1 }
                .toList()
        }
        assertEquals(2, rows.size, "user 1 should have two distinct role rows")
        db.close()
    }
}
