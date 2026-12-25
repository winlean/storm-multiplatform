package com.zxhhyj.storm.database

import com.zxhhyj.storm.StormDsl

/**
 * 当磁盘上的版本落后于数据库声明的 [ReadWriteDatabase.version] 时，按顺序应用的模式迁移列表。
 *
 * 把 lambda 传给 [ReadWriteDatabase] 工厂或 [ReadWriteDatabaseBuilder.migrations] 即可填充
 * 迁移计划，这样整条链路会在开始前校验，每一步的接收者也会做类型检查。标注了 [StormDsl]
 * 以限定嵌套构建器调用。
 *
 * Ordered list of schema migrations applied when the on-disk version lags
 * behind the [ReadWriteDatabase.version] declared on the database.
 *
 * Populate a plan by passing a lambda to the [ReadWriteDatabase] factory or
 * to [ReadWriteDatabaseBuilder.migrations], so the chain is validated up-front
 * and the per-step receiver is type-checked. Annotated with [StormDsl] to
 * scope nested builder calls.
 *
 * Example:
 * ```
 * ReadWriteDatabase(conn, version = 2, migrations = {
 *     migrate(1, 2) {
 *         addColumn(UserTable, UserTable.password)
 *     }
 *     migrate(2, 3) {
 *         createTable(LoginLogTable, ifNotExists = true)
 *     }
 * }, onDatabaseCreate = { ... }, onCreate = { ... }, onClose = { ... })
 * ```
 */
@StormDsl
public class MigrationPlan internal constructor() {

    internal val steps: MutableList<MigrationStep> = mutableListOf()

    /**
     * 注册一步迁移，把数据库从 [from] 版本带到 [to] 版本。整条升级路径会在执行任何一步之前校验；
     * 所有步骤都在初始化事务中执行，DDL 是否原子取决于数据库支持。block 的接收器就是
     * [ReadWriteDatabase] 本身，因此所有 DDL 扩展函数（[createTable]、[addColumn]、[dropTable]、
     * [dropTableIfExists]、[dropIndex]）与 [execSQL] 都无需前缀即可调用。
     *
     * Registers a single migration step that brings the database from
     * version [from] to version [to].
     *
     * The entire upgrade path is validated before any step runs. All steps run
     * in the initialization transaction; atomic DDL depends on database support.
     * The block's receiver is [ReadWriteDatabase] itself, so every DDL extension function
     * ([createTable], [addColumn], [dropTable], [dropTableIfExists],
     * [dropIndex]) and [execSQL] is available
     * without prefix.
     */
    public fun migrate(from: Int, to: Int, block: suspend ReadWriteDatabase.() -> Unit) {
        require(from >= 1 && to > from) {
            "Migration versions must start at 1 or later and move forward: v$from → v$to."
        }
        require(steps.none { it.from == from }) {
            "A migration starting at v$from is already registered in this plan. " +
                    "Each source version must have exactly one upgrade step."
        }
        steps += MigrationStep(from, to, block)
    }

    internal fun sorted(): List<MigrationStep> = steps.sortedBy { it.from }
}

/**
 * 一步模式迁移，从 [from] 版本升级到 [to] 版本，并携带要执行的 DDL/DML [block]。
 * 该 block 由 [ReadWriteDatabase] 的迁移执行器运行，本类从不直接执行它。
 *
 * A single schema migration step from version [from] to version [to] with
 * a [block] of DDL/DML to apply. The block is executed by the
 * [ReadWriteDatabase] migration runner, never by this class directly.
 */
public class MigrationStep internal constructor(
    /** 该步骤的起始版本。 Version this step starts from. */
    public val from: Int,
    /** 该步骤把数据库升级到的版本。 Version this step upgrades the database to. */
    public val to: Int,
    internal val block: suspend ReadWriteDatabase.() -> Unit,
)
