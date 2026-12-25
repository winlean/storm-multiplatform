@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.error.ForeignKeyViolation
import com.zxhhyj.storm.error.NotNullViolation
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 各后端上的约束违例都映射为相同的 Storm 类型。
 * SQLite 既不提供可移植的错误类型，也没有 SQLState——只有消息里的扩展结果码——
 * 因此这里固定住基于文本的分类方式，让 `catch (UniqueConstraintViolation)`
 * 在客户端与服务端之间通用。
 *
 * Constraint violations are the same Storm types on every backend.
 *
 * SQLite exposes neither a portable error type nor SQLState — only the extended
 * result code inside the message — so this pins the text-based classification that
 * makes `catch (UniqueConstraintViolation)` portable between client and server.
 */
class SqliteErrorClassificationTest : MultiDriverTest() {

    private object Parent : Table("t_err_parent") {
        val id = long("id").primaryKey().autoincrement()
        val email = varchar("email").notNull().unique()
    }

    @Test
    fun constraintFailuresMapToStormTypes() = runOnEachDriver { driver ->
        val db = driver.openDb(
            version = 1,
            onDatabaseCreate = {
                createTable(Parent, ifNotExists = true)
                execSQL(
                    "CREATE TABLE IF NOT EXISTS t_err_child (" +
                        "id INTEGER PRIMARY KEY, " +
                        "parent_id INTEGER NOT NULL REFERENCES t_err_parent(id));"
                )
            },
        )
        try {
            db.insert(Parent) { this[Parent.email] = "taken" }

            val duplicate = assertFailsWith<UniqueConstraintViolation> {
                db.insert(Parent) { this[Parent.email] = "taken" }
            }
            // 出错的语句会随异常一起传递：从错误本身诊断 500 比从别处的日志行更容易。
            // The failing statement travels with the exception: a 500 is easier to
            // diagnose from the error than from a log line elsewhere.
            val context = duplicate.context
            assertNotNull(context, "classified failures carry their statement")
            assertTrue(context.sql.contains("t_err_parent"), context.sql)
            assertTrue(context.args.isNotEmpty())

            assertFailsWith<NotNullViolation> {
                db.execSQL("INSERT INTO t_err_parent (email) VALUES (NULL);")
            }

            assertFailsWith<ForeignKeyViolation> {
                db.execSQL("INSERT INTO t_err_child (id, parent_id) VALUES (1, 999);")
            }
        } finally {
            db.close()
        }
    }
}
