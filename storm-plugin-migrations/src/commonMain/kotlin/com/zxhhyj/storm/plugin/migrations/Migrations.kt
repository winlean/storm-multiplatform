package com.zxhhyj.storm.plugin.migrations

import com.zxhhyj.storm.client.StormClientConfig
import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.schema.Table

/**
 * 迁移策略，由 core 在开库时执行。
 *
 * Migration strategy executed by core while the database opens.
 */
public enum class MigrationMode(internal val schemaManagement: SchemaManagement) {
    /**
     * 打开时建库/迁移到目标版本。
     *
     * Creates or migrates the database to the target version on open.
     */
    Apply(SchemaManagement.MANAGED),

    /**
     * 只读取真实版本并校验声明的表。
     *
     * Only reads the real version and validates the declared tables.
     */
    VerifyOnly(SchemaManagement.VERIFY_ONLY),

    /**
     * 完全跳过版本、结构和建库回调。
     *
     * Skips version reading, schema validation and the create callback entirely.
     */
    Off(SchemaManagement.OFF),
}

/**
 * 配置：目标版本、迁移链与首次建库脚本。
 *
 * Configuration: target version, migration chain and first-create script.
 */
public class MigrationsConfig {

    /**
     * 迁移策略，默认 [MigrationMode.Apply]。
     *
     * Migration strategy, [MigrationMode.Apply] by default.
     */
    public var mode: MigrationMode = MigrationMode.Apply

    internal var validationTables: List<Table> = emptyList()
        private set

    /**
     * Apply / VerifyOnly 在返回数据库前校验声明的表；Off 不读取结构。
     *
     * Validates the declared tables before the database is returned under Apply / VerifyOnly;
     * Off reads no schema at all.
     */
    public fun validateOnOpen(vararg tables: Table) {
        validationTables = tables.toList()
    }

    /**
     * 期望的 schema 版本。
     *
     * Expected schema version.
     */
    public var version: Int = 1

    private val steps: MutableList<Triple<Int, Int, suspend ReadWriteDatabase.() -> Unit>> = mutableListOf()

    private var firstCreate: suspend ReadWriteDatabase.() -> Unit = {}

    /**
     * 注册仅在全新库首次建库时执行的脚本。
     *
     * Registers the script that runs only when the database is created from scratch.
     */
    public fun onFirstCreate(block: suspend ReadWriteDatabase.() -> Unit) {
        firstCreate = block
    }

    /**
     * 注册一步从版本 [from] 到版本 [to] 的迁移。
     *
     * Registers one migration step from version [from] to version [to].
     *
     * @throws IllegalArgumentException 当 [to] 不大于 [from] 或同一步迁移已经注册时抛出。 / when [to] is not greater than [from] or the same step is already registered.
     */
    public fun migrate(from: Int, to: Int, block: suspend ReadWriteDatabase.() -> Unit) {
        require(to > from) { "Migration target $to must be greater than source $from." }
        require(steps.none { it.first == from && it.second == to }) {
            "A migration from v$from to v$to is already registered."
        }
        steps += Triple(from, to, block)
    }

    internal val registeredSteps: List<Triple<Int, Int, suspend ReadWriteDatabase.() -> Unit>>
        get() = steps.toList()

    internal val createBlock: suspend ReadWriteDatabase.() -> Unit get() = firstCreate
}

/**
 * 在 core 开库前提供迁移策略、目标版本、迁移链和需要校验的表。
 *
 * Supplies the migration strategy, target version, migration chain and tables to validate before
 * core opens the database.
 */
public object Migrations : StormPlugin<MigrationsConfig> {

    override val key: AttributeKey<MigrationsConfig> = AttributeKey("migrations")

    override fun createConfig(): MigrationsConfig = MigrationsConfig()

    override fun configure(client: StormClientConfig, config: MigrationsConfig) {
        client.schemaManagement(config.mode.schemaManagement, config.validationTables)
        client.version(config.version)
        client.migrations {
            config.registeredSteps.forEach { (from, to, block) -> migrate(from, to, block) }
        }
        client.onDatabaseCreate(config.createBlock)
    }
}
