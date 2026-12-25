@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class KotysaSelectTest : KotysaTestBase() {

    @Test
    fun testSelectAllUsers() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val users = db.transaction { db.form(KotysaUsers).selectAll().toList() }
        assertEquals(KotysaSample.users.size, users.size)
        db.close()
    }

    @Test
    fun testSelectAllRoles() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val roles = db.transaction { db.form(KotysaRoles).selectAll().toList() }
        assertEquals(KotysaSample.roles.size, roles.size)
        val labels = roles.map { it[KotysaRoles.label] }.toSet()
        assertEquals(
            setOf(
                KotysaSample.roleUser.label,
                KotysaSample.roleAdmin.label,
                KotysaSample.roleGod.label,
            ),
            labels,
        )
        db.close()
    }

    @Test
    fun testSelectByIdEq() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val row = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.id eq KotysaSample.userBboss.id }
                .firstOrNull()
        }
        assertNotNull(row)
        assertEquals(KotysaSample.userBboss.firstname, row[KotysaUsers.firstname])
        assertEquals(KotysaSample.userBboss.isAdmin, row[KotysaUsers.isAdmin])
        db.close()
    }

    @Test
    fun testSelectByAdminEq() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val admins = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.isAdmin eq true }
                .toList()
        }
        assertEquals(1, admins.size)
        assertEquals(KotysaSample.userBboss.id, admins[0][KotysaUsers.id])
        val nonAdmins = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.isAdmin eq false }
                .toList()
        }
        assertEquals(KotysaSample.users.size - 1, nonAdmins.size)
        assertTrue(nonAdmins.none { it[KotysaUsers.isAdmin] == true })
        db.close()
    }

    @Test
    fun testSelectByLastnameNeq() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.lastname neq KotysaSample.userJdoe.lastname }
                .toList()
        }

        assertEquals(KotysaSample.users.size - 1, rows.size)
        assertTrue(rows.none { it[KotysaUsers.lastname] == KotysaSample.userJdoe.lastname })
        db.close()
    }

    @Test
    fun testCountUsers() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val count = db.transaction { db.form(KotysaUsers).selectAll().count() }
        assertEquals(KotysaSample.users.size.toLong(), count)
        db.close()
    }
}
