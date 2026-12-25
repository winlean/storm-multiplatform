@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.schema

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.sql.DataType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private enum class ArticleStatus { ACTIVE, BANNED }

private object ArticleKClassTable : Table("t_article_enum_kclass") {
    val id = long("id").primaryKey().autoincrement()
    val status = enum("status", ArticleStatus::class).notNull()
}

private class ArticleRestoreTable : Table("t_article_enum_restore") {
    val id = long("id").primaryKey().autoincrement()
    val status = enum("status", { enumValueOf<ArticleStatus>(it) }, "ArticleStatus").notNull()
}

/**
 * 移除 [Table] 的自类型参数之后，针对 [enum] 列的模式元数据与持久化覆盖。
 *
 * Schema metadata and persistence coverage for [enum] columns after removing [Table]'s self type parameter.
 */
class EnumColumnTest : MultiDriverTest() {

    @Test
    fun enumKClassColumnMetadata() {
        val column = ArticleKClassTable.status
        assertEquals(DataType.TEXT, column.dataType)
        assertNotNull(column.save)
        assertNotNull(column.restore)
        assertEquals("BANNED", column.save!!(ArticleStatus.BANNED))
        assertEquals(ArticleStatus.ACTIVE, column.restore!!("ACTIVE"))
    }

    @Test
    fun enumRestoreLambdaReportsInvalidConstantName() {
        val column = ArticleRestoreTable().status
        val error = assertFailsWith<IllegalArgumentException> {
            column.restore!!("NOT_A_STATUS")
        }
        assertTrue(error.message!!.contains("Cannot restore enum column \"status\""))
        assertTrue(error.message!!.contains("NOT_A_STATUS"))
        assertTrue(error.message!!.contains("ArticleStatus"))
    }

    @Test
    fun enumKClassRoundTripInsertAndQuery() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(
                ArticleKClassTable,
                ifNotExists = true
            )
        })
        db.transaction {
            insert(ArticleKClassTable) { this[ArticleKClassTable.status] = ArticleStatus.ACTIVE }
            insert(ArticleKClassTable) { this[ArticleKClassTable.status] = ArticleStatus.BANNED }
        }
        runBlocking {
            val rows =
                db.form(ArticleKClassTable).selectAll().orderBy(ArticleKClassTable.id).toList()
            assertEquals(2, rows.size)
            assertEquals(ArticleStatus.ACTIVE, rows[0][ArticleKClassTable.status])
            assertEquals(ArticleStatus.BANNED, rows[1][ArticleKClassTable.status])

            val activeOnly = db.form(ArticleKClassTable).selectAll()
                .where { ArticleKClassTable.status eq ArticleStatus.ACTIVE }
                .toList()
            assertEquals(1, activeOnly.size)
            assertEquals(ArticleStatus.ACTIVE, activeOnly[0][ArticleKClassTable.status])
        }
        db.close()
    }

    @Test
    fun enumRestoreLambdaRoundTripOnClassTable() = runOnEachDriver { driver ->
        val table = ArticleRestoreTable()
        val db = driver.openDb(onDatabaseCreate = { createTable(table, ifNotExists = true) })
        db.transaction {
            insert(table) { this[table.status] = ArticleStatus.BANNED }
        }
        runBlocking {
            val row = db.form(table).selectAll().first()
            assertEquals(ArticleStatus.BANNED, row[table.status])
        }
        db.close()
    }

    @Test
    fun enumKClassUpdatePersistsNewValue() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(
                ArticleKClassTable,
                ifNotExists = true
            )
        })
        db.transaction {
            insert(ArticleKClassTable) { this[ArticleKClassTable.status] = ArticleStatus.ACTIVE }
        }
        runBlocking {
            db.update(ArticleKClassTable)
                .set { this[ArticleKClassTable.status] = ArticleStatus.BANNED }
                .where { ArticleKClassTable.status eq ArticleStatus.ACTIVE }
                .execute()
            val row = db.form(ArticleKClassTable).selectAll().first()
            assertEquals(ArticleStatus.BANNED, row[ArticleKClassTable.status])
        }
        db.close()
    }

    @Test
    fun invalidStoredEnumNameFailsOnRead() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(
                ArticleKClassTable,
                ifNotExists = true
            )
        })
        db.execSQL(
            "INSERT INTO ${ArticleKClassTable.tableName} (${ArticleKClassTable.status.fieldName}) " +
                    "VALUES ('GARBAGE');",
        )
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                val row = db.form(ArticleKClassTable).selectAll().first()
                row[ArticleKClassTable.status]
            }
        }
        db.close()
    }
}
