@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalStormApi::class)
class KotysaUpdateDeleteTest : KotysaTestBase() {

    @Test
    fun testUpdateOneUserLastname() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val updated = db.transaction {
            db.update(KotysaUsers)
                .set { this[KotysaUsers.lastname] = "Doe-Renamed" }
                .where { KotysaUsers.id eq KotysaSample.userJdoe.id }
                .execute()
        }
        assertEquals(1L, updated)
        val row = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.id eq KotysaSample.userJdoe.id }
                .first()
        }
        assertEquals("Doe-Renamed", row[KotysaUsers.lastname])
        db.close()
    }

    @Test
    fun testUpdateManyUsersByCompany() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val updated = db.transaction {
            db.update(KotysaUsers)
                .set { this[KotysaUsers.alias] = "tagged" }
                .where { KotysaUsers.companyId eq KotysaSample.companyGoogle.id }
                .execute()
        }

        assertEquals(1L, updated)
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.alias eq "tagged" }
                .toList()
        }
        assertEquals(1, rows.size)
        assertEquals(KotysaSample.userBwall.id, rows[0][KotysaUsers.id])
        db.close()
    }

    @Test
    fun testDeleteAllUsers() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val deleted = db.transaction { deleteAll(KotysaUsers) }
        assertEquals(KotysaSample.users.size.toLong(), deleted)
        assertEquals(
            0L,
            db.transaction { db.form(KotysaUsers).selectAll().count() },
        )
        db.close()
    }

    @Test
    fun testDeleteByRole() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val deleted = db.transaction {
            db.delete(KotysaUsers).where { KotysaUsers.roleId eq KotysaSample.roleUser.id }
                .execute()
        }

        assertEquals(4L, deleted)
        val remaining = db.transaction { db.form(KotysaUsers).selectAll().toList() }
        assertEquals(1, remaining.size)
        assertEquals(KotysaSample.userBboss.id, remaining[0][KotysaUsers.id])
        db.close()
    }

    @Test
    fun testInsertAndUpdateReturning() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        db.transaction { deleteAll(KotysaUsers) }
        db.transaction {
            insert(KotysaUsers) {
                this[KotysaUsers.id] = 42
                this[KotysaUsers.firstname] = "Initial"
                this[KotysaUsers.lastname] = "Name"
                this[KotysaUsers.isAdmin] = false
                this[KotysaUsers.roleId] = KotysaSample.roleUser.id
            }
        }
        val updated = db.transaction {
            db.update(KotysaUsers)
                .set { this[KotysaUsers.lastname] = "Renamed" }
                .where { KotysaUsers.id eq 42 }
                .execute()
        }
        assertEquals(1L, updated)
        val row = db.transaction {
            db.form(KotysaUsers).selectAll().first()
        }
        assertNotNull(row)
        assertEquals("Renamed", row[KotysaUsers.lastname])
        db.close()
    }
}
