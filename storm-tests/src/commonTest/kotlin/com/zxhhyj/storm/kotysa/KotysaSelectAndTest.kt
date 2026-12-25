@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class KotysaSelectAndTest : KotysaTestBase() {

    @Test
    fun testAndByFirstnameAndIsAdmin() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where {
                    (KotysaUsers.firstname eq "John") and (KotysaUsers.isAdmin eq false)
                }
                .toList()
        }

        assertEquals(2, rows.size)
        assertTrue(rows.all { it[KotysaUsers.firstname] == "John" && it[KotysaUsers.isAdmin] == false })
        db.close()
    }

    @Test
    fun testAndByRoleAndAdminFlag() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where {
                    (KotysaUsers.roleId eq KotysaSample.roleUser.id) and
                            (KotysaUsers.isAdmin eq false)
                }
                .toList()
        }

        assertEquals(4, rows.size)
        assertTrue(rows.all { it[KotysaUsers.roleId] == KotysaSample.roleUser.id })
        assertTrue(rows.all { it[KotysaUsers.isAdmin] == false })
        db.close()
    }

    @Test
    fun testAndByFirstnameNeqAndLastnameEq() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where {
                    (KotysaUsers.firstname neq "John") and
                            (KotysaUsers.lastname eq "Boss")
                }
                .toList()
        }

        assertEquals(1, rows.size)
        assertEquals(KotysaSample.userBboss.id, rows[0][KotysaUsers.id])
        db.close()
    }

    @Test
    fun testAndByCompanyAndAdmin() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where {
                    (KotysaUsers.companyId eq KotysaSample.companyApple.id) and
                            (KotysaUsers.isAdmin eq false)
                }
                .toList()
        }

        assertEquals(1, rows.size)
        assertEquals(KotysaSample.userDduck.id, rows[0][KotysaUsers.id])
        db.close()
    }
}
