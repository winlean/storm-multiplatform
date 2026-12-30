@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class KotysaInsertTest : KotysaTestBase() {

    @Test
    fun testInsertSingleUser() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        db.transaction { deleteAll(KotysaUsers) }
        assertEquals(
            0L,
            db.transaction { db.form(KotysaUsers).selectAll().count() },
            "users table should be empty after delete",
        )
        db.transaction {
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 42
                this[KotysaUsers.firstname] = "Eve"
                this[KotysaUsers.lastname] = "Adams"
                this[KotysaUsers.isAdmin] = false
                this[KotysaUsers.roleId] = KotysaSample.roleUser.id
                this[KotysaUsers.companyId] = null
                this[KotysaUsers.alias] = null
            }
        }
        val count = db.transaction { db.form(KotysaUsers).selectAll().count() }
        assertEquals(1L, count)
        val eve = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.firstname eq "Eve" }
                .first()
        }
        assertEquals("Adams", eve[KotysaUsers.lastname])
        assertEquals(false, eve[KotysaUsers.isAdmin])
        db.close()
    }

    @Test
    fun testInsertManyUsersInOneTransaction() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        db.transaction { deleteAll(KotysaUsers) }
        db.transaction {
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 1
                this[KotysaUsers.firstname] = "A"
                this[KotysaUsers.lastname] = "1"
                this[KotysaUsers.isAdmin] = false
                this[KotysaUsers.roleId] = KotysaSample.roleUser.id
            }
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 2
                this[KotysaUsers.firstname] = "B"
                this[KotysaUsers.lastname] = "2"
                this[KotysaUsers.isAdmin] = false
                this[KotysaUsers.roleId] = KotysaSample.roleUser.id
            }
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 3
                this[KotysaUsers.firstname] = "C"
                this[KotysaUsers.lastname] = "3"
                this[KotysaUsers.isAdmin] = true
                this[KotysaUsers.roleId] = KotysaSample.roleAdmin.id
            }
        }
        val users = db.transaction {
            db.form(KotysaUsers).selectAll().orderBy(KotysaUsers.id, SortOrder.ASC).toList()
        }
        assertEquals(3, users.size)
        assertEquals(listOf("A", "B", "C"), users.map { it[KotysaUsers.firstname] })
        db.close()
    }

    @Test
    fun testInsertDuplicateRoleLabelFails() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()

        val threw = runCatching {
            db.transaction {
                insert(KotysaRoles) {
                    this[KotysaRoles.id] = 99
                    this[KotysaRoles.label] = KotysaSample.roleUser.label
                }
            }
        }.isFailure
        assertTrue(threw, "expected UNIQUE-constraint failure on duplicate role label")
        val stillThree = db.transaction { db.form(KotysaRoles).selectAll().count() }
        assertEquals(3L, stillThree, "no row should have been inserted")
        db.close()
    }

    @Test
    fun testInsertAndUpdateReturnsToUser() = runOnEachDriver { driver ->

        val db = driver.openKotysaDb()
        db.seed()
        db.transaction { deleteAll(KotysaUsers) }
        db.transaction {
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 7
                this[KotysaUsers.firstname] = "Foo"
                this[KotysaUsers.lastname] = "Bar"
                this[KotysaUsers.isAdmin] = false
                this[KotysaUsers.roleId] = KotysaSample.roleUser.id
            }
        }
        val updated = db.transaction {
            db.update(KotysaUsers)
                .set { this[KotysaUsers.lastname] = "Baz" }
                .where { KotysaUsers.id eq 7 }
                .execute()
        }
        assertEquals(1L, updated, "update should touch the one inserted row")
        val row = db.transaction { db.form(KotysaUsers).selectAll().first() }
        assertEquals("Baz", row[KotysaUsers.lastname])
        assertEquals(7, row[KotysaUsers.id])
        db.close()
    }
}
