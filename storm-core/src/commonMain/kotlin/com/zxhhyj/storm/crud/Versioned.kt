package com.zxhhyj.storm.crud

import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.OptimisticLockException
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.TableColumn

/**
 * 仅在行仍处于 [expectedVersion] 时更新该行，并递增版本号。新版本在 Kotlin 侧计算而不是在 SQL 里：
 * 两个并发写入者都能匹配 `version = expected`，一个赢得更新，另一个影响行数为 0 并收到
 * [OptimisticLockException]。这样 DSL 无需支持算术运算，检查与写入也仍在同一条语句里。
 *
 * Updates one row only if it is still at [expectedVersion], and bumps the version.
 *
 * The new version is computed here rather than in SQL: two concurrent writers both
 * match `version = expected`, one wins the update, the other gets zero affected rows
 * and an [OptimisticLockException]. That needs no arithmetic support in the DSL and
 * keeps the check and the write in the same statement.
 *
 * @return 影响行数（恒为 1，否则抛出异常）。 / the number of affected rows (always 1; throws otherwise).
 */
public suspend fun <E : Table> ReadWriteDatabase.updateVersioned(
    table: E,
    versionColumn: TableColumn<E, Long, *>,
    expectedVersion: Long,
    where: E.() -> ConditionalExpression,
    builder: RowBuilder<E>.() -> Unit,
): Long {
    val affected = update(table).set {
        builder()
        this[versionColumn] = expectedVersion + 1
    }.where {
        where() and (versionColumn eq expectedVersion)
    }.execute()

    if (affected == 0L) {
        throw OptimisticLockException(
            "Row in '${table.tableName}' is no longer at version $expectedVersion; " +
                "it was modified or deleted concurrently."
        )
    }
    return affected
}
