package com.zxhhyj.storm.schema

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.sql.DataType
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format
import kotlinx.datetime.format.DateTimeFormat

/**
 * SQLite 表及其列的声明式描述。
 *
 * 作为 `object`（或匿名 `object : Table("…") { … }`）继承。列辅助函数
 * （[int]、[varchar] 等）是具体表类型 [O] 上的顶层扩展，因此每个列都被类型化为
 * [ColumnBuilder]&lt;O, …&gt; —— 从而让单表写入 API
 * （[com.zxhhyj.storm.crud.RowBuilder]、`returning`、`onConflict`）获得编译期校验。
 *
 * Declarative description of a SQLite table and its columns.
 *
 * Subclass as an `object` (or anonymous `object : Table("…") { … }`). Column helpers
 * ([int], [varchar], …) are top-level extensions on the concrete table type [O], so each
 * column is typed as [ColumnBuilder]&lt;O, …&gt; — enabling compile-time checks on
 * single-table write APIs ([com.zxhhyj.storm.crud.RowBuilder], `returning`, `onConflict`).
 *
 * ```kotlin
 * object UserTable : Table("t_user") {
 *     val id = int("id").primaryKey().autoincrement()
 * }
 * ```
 */
public abstract class Table(public val tableName: String) {

    protected val _columns: LinkedHashMap<String, Column<*, *>> = linkedMapOf()

    private val _indexes: MutableList<IndexDefinition> = mutableListOf()

    private val _pendingIndexBuilders = mutableListOf<IndexBuilder<*>>()

    private var _indexesFinalized: Boolean = false

    /** 该表注册的列，以 SQL 字段名为键。 Columns registered on this table, keyed by their SQL field name. */
    public val columns: Map<String, Column<*, *>> = _columns

    /**
     * 返回注册在 [fieldName] 名下的列。
     *
     * Returns the column registered under [fieldName].
     *
     * @throws IllegalStateException 表上没有该列时抛出。 / if no such column exists on this table.
     */
    public fun column(fieldName: String): Column<*, *> =
        _columns[fieldName] ?: error(
            "Column '$fieldName' is not registered on table '$tableName'. " +
                    "Available columns: ${_columns.keys.sorted()}."
        )

    /** 通过 [index] 在该表上声明的索引。 Indexes declared on this table via [index]. */
    public val indexes: List<IndexDefinition>
        get() {
            finalizePendingIndexes()
            return _indexes
        }

    internal fun declaredIndexesSnapshot(): List<IndexDefinition> =
        if (_indexesFinalized) _indexes.toList() else _indexes + _pendingIndexBuilders.map { it.build() }

    internal fun finalizePendingIndexes() {
        if (_indexesFinalized) return
        _pendingIndexBuilders.forEach { registerIndex(it.build()) }
        _pendingIndexBuilders.clear()
        _indexesFinalized = true
    }

    internal fun registerIndex(definition: IndexDefinition): IndexDefinition {
        _indexes += definition
        return definition
    }

    internal fun attachColumn(column: ColumnBuilder<out Table, *, *>) {
        column.tableName = tableName
        _columns[column.fieldName] = column
    }

    internal fun queueIndexBuilder(builder: IndexBuilder<*>) {
        _pendingIndexBuilders += builder
    }

    /**
     * 再次从表模型中移除 [column]。
     *
     * 诸如 [varchar] 的列访问器会立即注册列，因此当某个 DSL 操作拒绝该列时
     * （例如在没有默认值的 NOT NULL 列上调用 `addColumn`），必须回滚这次注册。
     * 否则不支持的列会留在模型中而数据库里始终没有它，
     * 之后每次 INSERT/UPDATE 都会引用一个不存在的列。
     *
     * Removes [column] from the table model again.
     *
     * Column accessors such as [varchar] register the column eagerly, so a DSL
     * operation that refuses the column (for example `addColumn` on a NOT NULL
     * column without a default) must roll that registration back. Otherwise the
     * unsupported column stays in the model while the database never gets it,
     * and every later INSERT/UPDATE would reference a column that does not exist.
     */
    internal fun detachColumn(column: Column<*, *>) {
        if (_columns[column.fieldName] === column) _columns.remove(column.fieldName)
    }
}

internal fun <O : Table, R, W> O.registerColumn(column: ColumnBuilder<O, R, W>): ColumnBuilder<O, R, W> {
    attachColumn(column)
    return column
}

/**
 * 开始声明名为 [indexName] 的索引；像列修饰符那样链式调用 [IndexBuilder.column] /
 * [IndexBuilder.unique] —— 表构建完成后会自动注册。
 *
 * Starts an index named [indexName]; chain [IndexBuilder.column] / [IndexBuilder.unique]
 * like column modifiers — registration happens automatically once the table is complete.
 */
public fun <O : Table> O.index(indexName: String): IndexBuilder<O> =
    IndexBuilder<O>(indexName).also { queueIndexBuilder(it) }

/** 块形式的 [index]，立即注册。 Block form of [index]; registers immediately. */
public fun <O : Table> O.index(
    indexName: String,
    block: IndexBuilder<O>.() -> Unit
): IndexDefinition =
    registerIndex(IndexBuilder<O>(indexName).apply(block).build())

/** 声明一个 `INTEGER` 列。 Declares an `INTEGER` column. */
public fun <O : Table> O.int(fieldName: String): ColumnBuilder<O, Int, Int> =
    registerColumn(ColumnBuilder(fieldName, Int::class, DataType.INTEGER))

/** 声明存放变长字符串的 `TEXT` 列。 Declares a `TEXT` column for variable-length strings. */
public fun <O : Table> O.varchar(fieldName: String): ColumnBuilder<O, String, String> =
    registerColumn(ColumnBuilder(fieldName, String::class, DataType.TEXT))

/** 声明一个 64 位 `INTEGER` 列。 Declares a 64-bit `INTEGER` column. */
public fun <O : Table> O.long(fieldName: String): ColumnBuilder<O, Long, Long> =
    registerColumn(ColumnBuilder(fieldName, Long::class, DataType.INTEGER))

/** 声明一个单精度 `REAL` 列。 Declares a single-precision `REAL` column. */
public fun <O : Table> O.real(fieldName: String): ColumnBuilder<O, Float, Float> =
    registerColumn(ColumnBuilder(fieldName, Float::class, DataType.REAL))

/** 声明存放二进制数据的 `BLOB` 列。 Declares a `BLOB` column for binary data. */
public fun <O : Table> O.blob(fieldName: String): ColumnBuilder<O, ByteArray, ByteArray> =
    registerColumn(ColumnBuilder(fieldName, ByteArray::class, DataType.BLOB))

/**
 * 声明一个布尔列。
 *
 * SQLite 以 `INTEGER` 存储 0/1；拥有原生 `BOOLEAN` 列的客户端/服务端后端则会使用该类型。
 * Kotlin 侧的值始终是 [Boolean]。
 *
 * Declares a boolean column.
 *
 * SQLite stores it as `INTEGER` 0/1; a client/server backend with a real `BOOLEAN`
 * column gets one. The Kotlin-side value is always [Boolean].
 */
public fun <O : Table> O.boolean(fieldName: String): ColumnBuilder<O, Boolean, Boolean> =
    registerColumn(ColumnBuilder(fieldName, Boolean::class, DataType.BOOLEAN))

/**
 * 声明一个瞬时时间列。
 *
 * SQLite 存储 ISO-8601 的 `TEXT` 值；PostgreSQL 使用原生的 `TIMESTAMPTZ`。
 * Kotlin 侧始终是 [kotlin.time.Instant]。
 *
 * Declares an instant column.
 *
 * SQLite stores an ISO-8601 `TEXT` value; PostgreSQL uses a native `TIMESTAMPTZ`.
 * The Kotlin side is always [kotlin.time.Instant].
 */
public fun <O : Table> O.timestamp(fieldName: String): ColumnBuilder<O, Instant, Instant> =
    registerColumn(ColumnBuilder(fieldName, Instant::class, DataType.TIMESTAMP))

/**
 * 声明一个定点小数列（后端支持时使用 `NUMERIC(18,6)`）。
 *
 * 金额会被精确存储 —— 绝不用 `Double`。
 *
 * Declares a fixed-point decimal column (`NUMERIC(18,6)` where the backend has one).
 *
 * Amounts are stored exactly — never as a `Double`.
 */
public fun <O : Table> O.decimal(fieldName: String): ColumnBuilder<O, Decimal, Decimal> =
    registerColumn(ColumnBuilder(fieldName, Decimal::class, DataType.DECIMAL))

/**
 * 声明一个 UUID 列。
 *
 * SQLite 存储规范文本形式；PostgreSQL 使用原生的 `UUID` 类型。
 *
 * Declares a UUID column.
 *
 * SQLite stores the canonical text form; PostgreSQL uses its native `UUID` type.
 */
public fun <O : Table> O.uuid(fieldName: String): ColumnBuilder<O, Uuid, Uuid> =
    registerColumn(ColumnBuilder(fieldName, Uuid::class, DataType.UUID))

/**
 * 声明一个 JSON 列，值是以 `String` 表示的 JSON 文档。
 *
 * SQLite 以 `TEXT` 存储；拥有原生 JSON 类型的后端（PostgreSQL `JSONB`）会使用该列类型，
 * Storm 也会相应地转换绑定的参数。
 *
 * Declares a JSON column. The value is a JSON document as `String`.
 *
 * SQLite stores it as `TEXT`; backends with a native JSON type (PostgreSQL `JSONB`)
 * get that column type, and Storm casts the bound parameter accordingly.
 */
public fun <O : Table> O.jsonb(fieldName: String): ColumnBuilder<O, String, String> =
    registerColumn(ColumnBuilder(fieldName, String::class, DataType.JSON))

/** 声明以格式化的 ISO `TEXT` 值存储的日期列。 Declares a date column stored as a formatted ISO `TEXT` value. */
public fun <O : Table> O.date(
    fieldName: String,
    format: DateTimeFormat<LocalDate> = LocalDate.Formats.ISO,
): ColumnBuilder<O, LocalDate, String> =
    varchar(fieldName).transform(
        save = { it.format(format) },
        restore = { LocalDate.parse(it, format) },
    )

/** 声明以格式化的 ISO `TEXT` 值存储的日期时间列。 Declares a datetime column stored as a formatted ISO `TEXT` value. */
public fun <O : Table> O.datetime(
    fieldName: String,
    format: DateTimeFormat<LocalDateTime> = LocalDateTime.Formats.ISO,
): ColumnBuilder<O, LocalDateTime, String> =
    varchar(fieldName).transform(
        save = { it.format(format) },
        restore = { LocalDateTime.parse(it, format) },
    )

/** 声明以常量名存储的 [E] 类型枚举列。 Declares an enum column of type [E], stored as its constant name. */
public inline fun <O : Table, reified E : Enum<E>> O.enum(
    fieldName: String,
    enumClass: kotlin.reflect.KClass<E>,
): ColumnBuilder<O, E, String> =
    enum(fieldName, { enumValueOf<E>(it) }, enumClass.simpleName ?: "Enum")

/**
 * 声明用 [restore] 解码值的 [E] 类型枚举列；[enumName] 只用于错误信息中的类型名。
 *
 * Declares an enum column of type [E] that decodes values with [restore]; [enumName] only
 * names the type in error messages.
 */
public fun <O : Table, E : Enum<E>> O.enum(
    fieldName: String,
    restore: (String) -> E,
    enumName: String,
): ColumnBuilder<O, E, String> =
    varchar(fieldName).transform(
        save = { it.name },
        restore = { raw ->
            try {
                restore(raw)
            } catch (iae: IllegalArgumentException) {
                throw IllegalArgumentException(
                    "Cannot restore enum column \"$fieldName\" on table " +
                            "\"$tableName\": database value \"$raw\" is not a valid " +
                            "$enumName constant.",
                    iae,
                )
            }
        },
    )
