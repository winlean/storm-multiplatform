@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.database

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.IndexOrder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.index
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.zxhhyj.storm.prepare

/**
 * [createIndex]、[createTableAndIndex] 和 [dropIndex] 的运行时集成测试，
 * 并端到端验证声明的索引确实存在且能强制约束。
 *
 * Runtime integration tests for [createIndex], [createTableAndIndex], and [dropIndex],
 * plus end-to-end verification that declared indexes exist and enforce constraints.
 */
class IndexIntegrationTest : MultiDriverTest() {

    private object RuntimeIndexedTable : Table("t_runtime_indexed") {
        val id = long("id").primaryKey().autoincrement()
        val email = varchar("email").notNull()
        val name = varchar("name").notNull()
        val age = int("age").notNull()

        @Suppress("unused")
        private val idxEmail = index("idx_runtime_email").column(email).unique()

        @Suppress("unused")
        private val idxNameAge = index("idx_runtime_name_age")
            .column(name, IndexOrder.DESC)
            .column(age)
    }

    private suspend fun ReadWriteDatabase.indexExists(indexName: String): Boolean =
        prepare(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='$indexName';"
        ).use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0) == 1L
        }

    @Test
    fun createIndexCreatesDeclaredIndexesAtRuntime() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(RuntimeIndexedTable, ifNotExists = true)
        })
        assertTrue(!db.indexExists("idx_runtime_email"))
        assertTrue(!db.indexExists("idx_runtime_name_age"))

        db.createIndex(RuntimeIndexedTable)

        assertTrue(db.indexExists("idx_runtime_email"))
        assertTrue(db.indexExists("idx_runtime_name_age"))
        db.close()
    }

    @Test
    fun createIndexIsIdempotentWithIfNotExists() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(RuntimeIndexedTable, ifNotExists = true)
        })
        db.createIndex(RuntimeIndexedTable, ifNotExists = true)
        db.createIndex(RuntimeIndexedTable, ifNotExists = true)
        assertTrue(db.indexExists("idx_runtime_email"))
        db.close()
    }

    @Test
    fun createTableAndIndexCreatesAllIndexesAtRuntime() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTableAndIndex(RuntimeIndexedTable)
        })
        assertTrue(db.indexExists("idx_runtime_email"))
        assertTrue(db.indexExists("idx_runtime_name_age"))
        db.close()
    }

    @Test
    fun uniqueDeclaredIndexEnforcesConstraintAtRuntime() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTableAndIndex(RuntimeIndexedTable)
        })
        db.transaction {
            insert(RuntimeIndexedTable) {
                this[RuntimeIndexedTable.email] = "a@example.com"
                this[RuntimeIndexedTable.name] = "alice"
                this[RuntimeIndexedTable.age] = 20
            }
        }
        val duplicateRejected = runCatching {
            db.transaction {
                insert(RuntimeIndexedTable) {
                    this[RuntimeIndexedTable.email] = "a@example.com"
                    this[RuntimeIndexedTable.name] = "bob"
                    this[RuntimeIndexedTable.age] = 30
                }
            }
        }.isFailure
        assertTrue(duplicateRejected, "unique index must reject duplicate email")
        val rowCount = db.transaction {
            db.form(RuntimeIndexedTable).selectAll().count()
        }
        assertEquals(1L, rowCount)
        db.close()
    }

    @Test
    fun dropIndexRemovesIndexFromSchema() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTableAndIndex(RuntimeIndexedTable)
        })
        assertTrue(db.indexExists("idx_runtime_email"))
        db.dropIndex("idx_runtime_email", ifExists = true)
        assertTrue(!db.indexExists("idx_runtime_email"))
        db.close()
    }

    @Test
    fun queryByIndexedColumnReturnsMatchingRows() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTableAndIndex(RuntimeIndexedTable)
        })
        db.transaction {
            insert(RuntimeIndexedTable) {
                this[RuntimeIndexedTable.email] = "find-me@example.com"
                this[RuntimeIndexedTable.name] = "target"
                this[RuntimeIndexedTable.age] = 42
            }
            insert(RuntimeIndexedTable) {
                this[RuntimeIndexedTable.email] = "other@example.com"
                this[RuntimeIndexedTable.name] = "noise"
                this[RuntimeIndexedTable.age] = 1
            }
        }
        val match = db.transaction {
            db.form(RuntimeIndexedTable)
                .selectAll()
                .where { RuntimeIndexedTable.email eq "find-me@example.com" }
                .firstOrNull()
        }
        assertEquals("target", match!![RuntimeIndexedTable.name])
        db.close()
    }
}
