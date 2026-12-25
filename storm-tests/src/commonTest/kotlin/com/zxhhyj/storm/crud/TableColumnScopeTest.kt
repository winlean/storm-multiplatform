@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.crud

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

private object ScopeUserTable : Table("t_scope_user") {
    val id = long("id").primaryKey().autoincrement()
    val email = varchar("email").notNull()
}

private object ScopeOtherTable : Table("t_scope_other") {
    val id = long("id").primaryKey().autoincrement()
    val label = varchar("label").notNull()
}

/**
 * 针对 [com.zxhhyj.storm.schema.TableColumn] 作用域写入 API 的运行时覆盖。
 * 跨表误用列在编译期就会被拒绝（参见各 API 的 KDoc）。
 *
 * Runtime coverage for [com.zxhhyj.storm.schema.TableColumn]-scoped write APIs.
 * Cross-table column misuse is rejected at compile time (see KDoc on each API).
 */
class TableColumnScopeTest : MultiDriverTest() {

    @Test
    fun insertSetAndReturningUseOwnTableColumns() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(ScopeUserTable, ifNotExists = true)
        })
        runBlocking {
            db.insertInto(ScopeUserTable)
                .values { this[ScopeUserTable.email] = "a@example.com" }
                .returning(ScopeUserTable.id, ScopeUserTable.email)
                .executeReturningFirst()
        }!!.let { row ->
            assertEquals("a@example.com", row[ScopeUserTable.email])
        }
        db.close()
    }

    @Test
    fun upsertOnConflictAndReturningUseOwnTableColumns() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(ScopeUserTable, ifNotExists = true)
        })
        runBlocking {
            db.upsert(ScopeUserTable)
                .set { this[ScopeUserTable.email] = "b@example.com" }
                .onConflict(ScopeUserTable.id)
                .returning(ScopeUserTable.email)
                .executeReturningFirst()
        }
        db.close()
    }

    @Test
    fun updateSetAndReturningUseOwnTableColumns() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(ScopeUserTable, ifNotExists = true)
        })
        runBlocking {
            db.insert(ScopeUserTable) { this[ScopeUserTable.email] = "old@example.com" }
            db.update(ScopeUserTable)
                .set { this[ScopeUserTable.email] = "new@example.com" }
                .where { ScopeUserTable.email eq "old@example.com" }
                .returning(ScopeUserTable.email)
                .executeReturningFirst()
        }!!.let { row ->
            assertEquals("new@example.com", row[ScopeUserTable.email])
        }
        db.close()
    }
}

// 独立参考表——上面的断言并未使用；它说明 ScopeOtherTable.label 在编译期就无法
// 传给 ScopeUserTable 的写入 API。
// Standalone reference table — not used in assertions above; documents that
// ScopeOtherTable.label cannot be passed to ScopeUserTable write APIs at compile time.
