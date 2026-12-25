@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.dsl

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.schema.CheckDsl
import com.zxhhyj.storm.schema.Collation
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.defaultCurrentDate
import com.zxhhyj.storm.schema.defaultCurrentTime
import com.zxhhyj.storm.schema.defaultCurrentTimestamp
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class CollateComplianceTable : Table("t") {
    init {
        varchar("name").collate(Collation.NOCASE)
    }
}

private class GeneratedVirtualTable : Table("t") {
    init {
        int("a")
        int("b")
        int("sum_ab").generatedAs("a + b")
    }
}

private class GeneratedStoredTable : Table("t") {
    init {
        int("a")
        int("b")
        int("sum_ab").generatedAs("a + b", stored = true)
    }
}

private class WithoutRowIdTable : Table("t") {
    init {
        int("id").primaryKey()
    }
}

private class StrictTable : Table("t") {
    init {
        int("id")
    }
}

private class StrictWithoutRowIdTable : Table("t") {
    init {
        int("id").primaryKey()
    }
}

private class DefaultCurrentTimeTable : Table("t") {
    init {
        varchar("only").defaultCurrentTime()
    }
}

private class DefaultCurrentDateTable : Table("t") {
    init {
        varchar("only").defaultCurrentDate()
    }
}

private class DefaultCurrentTimestampTable : Table("t") {
    init {
        varchar("only").defaultCurrentTimestamp()
    }
}

class SqliteFeatureComplianceTest {

    @Test
    fun collateAppearsAfterType() {
        val sql = CollateComplianceTable().createTable()
        assertTrue("COLLATE NOCASE" in sql, "expected COLLATE NOCASE in CREATE TABLE; got: $sql")
    }

    @Test
    fun generatedAlwaysAsAppearsAfterType() {
        val sql = GeneratedVirtualTable().createTable()
        assertTrue(
            "\"sum_ab\" INTEGER GENERATED ALWAYS AS (a + b) VIRTUAL NOT NULL" in sql,
            "expected GENERATED ALWAYS AS in CREATE TABLE; got: $sql",
        )
    }

    @Test
    fun generatedStored() {
        val sql = GeneratedStoredTable().createTable()
        assertTrue(
            "\"sum_ab\" INTEGER GENERATED ALWAYS AS (a + b) STORED NOT NULL" in sql,
            "STORED keyword missing; got: $sql",
        )
    }

    @Test
    fun withoutRowIdIsEmitted() {
        val sql = WithoutRowIdTable().createTable(withoutRowId = true)
        assertTrue(sql.trimEnd(';').endsWith("WITHOUT ROWID"), "WITHOUT ROWID missing; got: $sql")
    }

    @Test
    fun strictIsEmitted() {
        val sql = StrictTable().createTable(strict = true)
        assertTrue(sql.trimEnd(';').endsWith("STRICT"), "STRICT missing; got: $sql")
    }

    @Test
    fun strictAndWithoutRowIdCanCombine() {
        val sql = StrictWithoutRowIdTable().createTable(withoutRowId = true, strict = true)
        assertTrue(
            sql.trimEnd(';').endsWith("WITHOUT ROWID, STRICT"),
            "expected both WITHOUT ROWID and STRICT; got: $sql",
        )
    }

    @Test
    fun defaultCurrentTime() {
        val sql = DefaultCurrentTimeTable().createTable()
        assertTrue("DEFAULT CURRENT_TIME" in sql, "CURRENT_TIME default missing; got: $sql")
    }

    @Test
    fun defaultCurrentDate() {
        val sql = DefaultCurrentDateTable().createTable()
        assertTrue("DEFAULT CURRENT_DATE" in sql, "CURRENT_DATE default missing; got: $sql")
    }

    @Test
    fun defaultCurrentTimestampStillWorks() {
        val sql = DefaultCurrentTimestampTable().createTable()
        assertTrue(
            "DEFAULT CURRENT_TIMESTAMP" in sql,
            "CURRENT_TIMESTAMP default missing; got: $sql"
        )
    }

    @Test
    fun checkLikeUsesOfficialSemantics() {
        val sql = CheckDsl("email").like("%@%.%").build()
        assertEquals("email LIKE '%@%.%'", sql)
    }
}
