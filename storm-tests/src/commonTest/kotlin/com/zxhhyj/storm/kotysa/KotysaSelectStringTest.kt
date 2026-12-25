@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.like
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalStormApi::class)
class KotysaSelectStringTest : KotysaTestBase() {

    @Test
    fun testSelectByFirstnameEq() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.firstname eq "John" }
                .toList()
        }

        assertEquals(2, rows.size)
        assertTrue(rows.all { it[KotysaUsers.firstname] == "John" })
        db.close()
    }

    @Test
    fun testSelectByFirstnameLikePrefix() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.firstname.like("J%") }
                .toList()
        }
        assertEquals(2, rows.size)
        assertTrue(rows.all { it[KotysaUsers.firstname].startsWith("J") })
        db.close()
    }

    @Test
    fun testSelectByAliasLikeSuffix() = runOnEachDriver { driver ->

        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .where { KotysaUsers.alias eq "jw" }
                .toList()
        }

        assertEquals(1, rows.size)
        assertEquals("jw", rows[0][KotysaUsers.alias])
        db.close()
    }

    @Test
    fun testSelectByRoleLabel() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaRoles)
                .selectAll()
                .where { KotysaRoles.label eq "admin" }
                .toList()
        }
        assertEquals(1, rows.size)
        assertEquals("admin", rows[0][KotysaRoles.label])
        db.close()
    }

    @Test
    fun testSelectByCompanyName() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaCompanies)
                .selectAll()
                .where { KotysaCompanies.name eq "Apple" }
                .toList()
        }
        assertEquals(1, rows.size)
        assertEquals("Apple", rows[0][KotysaCompanies.name])
        db.close()
    }
}
