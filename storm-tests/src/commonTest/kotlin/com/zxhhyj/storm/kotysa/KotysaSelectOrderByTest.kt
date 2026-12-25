@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.dsl.SortOrder
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalStormApi::class)
class KotysaSelectOrderByTest : KotysaTestBase() {

    @Test
    fun testOrderByIdAsc() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers).selectAll().orderBy(KotysaUsers.id, SortOrder.ASC).toList()
        }
        assertEquals(
            listOf(1, 2, 3, 4, 5),
            rows.map { it[KotysaUsers.id] },
        )
        db.close()
    }

    @Test
    fun testOrderByIdDesc() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers).selectAll().orderBy(KotysaUsers.id, SortOrder.DESC).toList()
        }
        assertEquals(
            listOf(5, 4, 3, 2, 1),
            rows.map { it[KotysaUsers.id] },
        )
        db.close()
    }

    @Test
    fun testOrderByLastnameAsc() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .orderBy(KotysaUsers.lastname, SortOrder.ASC)
                .toList()
        }

        assertEquals(
            listOf("Boss", "Doe", "Duck", "Wall", "Wayne"),
            rows.map { it[KotysaUsers.lastname] },
        )
        db.close()
    }

    @Test
    fun testOrderByFirstnameThenId() = runOnEachDriver { driver ->
        val db = driver.openKotysaDb()
        db.seed()
        val rows = db.transaction {
            db.form(KotysaUsers)
                .selectAll()
                .orderBy(KotysaUsers.firstname, SortOrder.ASC)
                .orderBy(KotysaUsers.id, SortOrder.ASC)
                .toList()
        }

        assertEquals(
            listOf("Big", "Bryan", "Donald", "John", "John"),
            rows.map { it[KotysaUsers.firstname] },
        )
        assertEquals(
            listOf(
                KotysaSample.userBboss.id,
                KotysaSample.userBwall.id,
                KotysaSample.userDduck.id,
                KotysaSample.userJdoe.id,
                KotysaSample.userJwayne.id,
            ),
            rows.map { it[KotysaUsers.id] },
        )
        db.close()
    }
}
