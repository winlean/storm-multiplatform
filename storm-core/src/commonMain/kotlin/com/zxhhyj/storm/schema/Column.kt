package com.zxhhyj.storm.schema

import com.zxhhyj.storm.StormDsl
import com.zxhhyj.storm.sql.DataType
import kotlin.jvm.JvmName
import kotlin.reflect.KClass

/**
 * SQLite `ON DELETE`/`ON UPDATE` 支持的外键引用动作。
 *
 * Foreign-key referential action supported by SQLite `ON DELETE`/`ON UPDATE`.
 */
public enum class ForeignKeyAction(public val sql: String) {
    NO_ACTION("NO ACTION"),
    RESTRICT("RESTRICT"),
    SET_NULL("SET NULL"),
    SET_DEFAULT("SET DEFAULT"),
    CASCADE("CASCADE"),
}

/** SQLite 文本排序规则。 SQLite text collation. */
public enum class Collation(public val sql: String) {
    BINARY("BINARY"),
    NOCASE("NOCASE"),
    RTRIM("RTRIM"),
}

/**
 * 用于 [ColumnBuilder.check] 内部构建 `CHECK` 约束的 DSL。
 *
 * DSL used inside [ColumnBuilder.check] to build a `CHECK` constraint.
 */
@StormDsl
public class CheckDsl(private val fieldName: String) {
    /** 检查列值大于 [value]。 Checks that the column is greater than [value]. */
    public infix fun gt(value: Number): CheckExpression = CheckExpression("$fieldName > $value")
    /** 检查列值大于或等于 [value]。 Checks that the column is greater than or equal to [value]. */
    public infix fun gte(value: Number): CheckExpression = CheckExpression("$fieldName >= $value")
    /** 检查列值小于 [value]。 Checks that the column is less than [value]. */
    public infix fun lt(value: Number): CheckExpression = CheckExpression("$fieldName < $value")
    /** 检查列值小于或等于 [value]。 Checks that the column is less than or equal to [value]. */
    public infix fun lte(value: Number): CheckExpression = CheckExpression("$fieldName <= $value")

    /**
     * 检查列值等于 [value]；[value] 为 `null` 时渲染为 `IS NULL`。
     *
     * Checks that the column equals [value]; a `null` value renders as `IS NULL`.
     */
    public infix fun eq(value: Any?): CheckExpression = checkLiteral("=", "IS NULL", value)

    /**
     * 检查列值不等于 [value]；[value] 为 `null` 时渲染为 `IS NOT NULL`。
     *
     * Checks that the column differs from [value]; a `null` value renders as `IS NOT NULL`.
     */
    public infix fun neq(value: Any?): CheckExpression = checkLiteral("<>", "IS NOT NULL", value)

    /** 检查列值用 SQL `LIKE` 匹配 [pattern]。 Checks that the column matches [pattern] with SQL `LIKE`. */
    public infix fun like(pattern: String): CheckExpression {
        val escaped = pattern.replace("'", "''")
        return CheckExpression("$fieldName LIKE '$escaped'")
    }

    /** 检查列值介于 [a] 与 [b] 之间（含端点）。 Checks that the column is between [a] and [b], inclusive. */
    public fun between(a: Number, b: Number): CheckExpression =
        CheckExpression("$fieldName BETWEEN $a AND $b")

    /** 检查列值为 `NULL`。 Checks that the column is `NULL`. */
    public fun isNull(): CheckExpression = CheckExpression("$fieldName IS NULL")
    /** 检查列值不为 `NULL`。 Checks that the column is not `NULL`. */
    public fun isNotNull(): CheckExpression = CheckExpression("$fieldName IS NOT NULL")

    private fun checkLiteral(eqOp: String, nullOp: String, value: Any?): CheckExpression {
        if (value == null) return CheckExpression("$fieldName $nullOp")
        val rendered = when (value) {
            is String -> "'${value.replace("'", "''")}'"
            is Boolean -> if (value) "1" else "0"
            is Number -> value.toString()
            else -> error(
                "CheckDsl only accepts String/Boolean/Number literals (got " +
                        "${value::class.simpleName}). CHECK constraints are DDL and cannot " +
                        "use parameter binding, so unknown types are rejected to keep the DDL safe."
            )
        }
        return CheckExpression("$fieldName $eqOp $rendered")
    }
}

/**
 * 渲染后的 `CHECK` 约束，可用 [and]、[or] 与 [not] 组合。
 *
 * A rendered `CHECK` constraint that can be combined with [and], [or] and [not].
 */
public class CheckExpression(private val sql: String) {
    /** 返回 `CHECK` 约束的最终 SQL 片段。 Returns the final SQL fragment for the `CHECK` constraint. */
    public fun build(): String = sql

    /** 用 SQL `AND` 把本表达式与 [other] 组合。 Combines this expression with [other] using SQL `AND`. */
    public infix fun and(other: CheckExpression): CheckExpression =
        CheckExpression("($sql AND ${other.sql})")

    /** 用 SQL `OR` 把本表达式与 [other] 组合。 Combines this expression with [other] using SQL `OR`. */
    public infix fun or(other: CheckExpression): CheckExpression =
        CheckExpression("($sql OR ${other.sql})")

    /** 用 SQL `NOT` 对表达式取反。 Negates this expression using SQL `NOT`. */
    public fun not(): CheckExpression = CheckExpression("(NOT $sql)")
}

/**
 * 在特定 [Table] 子类型 [E] 上声明的 [Column]。
 *
 * 单表写入 API（[com.zxhhyj.storm.crud.RowBuilder]、`returning`、`onConflict` 等）
 * 接受 [TableColumn]，这样调用方在编译期无法传入其他表的列。
 *
 * A [Column] declared on a specific [Table] subtype [E].
 *
 * Single-table write APIs ([com.zxhhyj.storm.crud.RowBuilder], `returning`,
 * `onConflict`, …) accept [TableColumn] so callers cannot pass columns from
 * another table at compile time.
 */
public interface TableColumn<E : Table, R, W> : Column<R, W>

/** 描述表列在 schema 层面的定义。 Describes the schema-level definition of a table column. */
public interface Column<R, W> {
    /** SQL 中的底层列名。 The underlying column name in SQL. */
    public val fieldName: String

    /** 所属表名；尚未挂载时为 `null`。 Owning table name, or `null` if not yet attached. */
    public val tableName: String?

    /** 调用方读写值时使用的 Kotlin 类型。 Kotlin type that callers use to read and write values. */
    public val kotlinType: KClass<*>

    /** 该列的 SQLite 存储类型。 SQLite storage type for this column. */
    public val dataType: DataType

    /** 该列是否为主键（或复合主键的一部分）。 Whether this column is the primary key (or part of a composite one). */
    public val isPrimaryKey: Boolean

    /** 该列是否启用 `AUTOINCREMENT`。 Whether `AUTOINCREMENT` is enabled for this column. */
    public val isAutoincrement: Boolean

    /** 该列是否允许 SQL `NULL`。 Whether SQL `NULL` is allowed in this column. */
    public val isNull: Boolean

    /** 该列是否声明了 `UNIQUE` 约束。 Whether a `UNIQUE` constraint is declared on this column. */
    public val isUnique: Boolean

    /** 在 DDL 阶段渲染 `DEFAULT` 表达式的提供者。 Provider that renders the `DEFAULT` expression at DDL time. */
    public val defaultProvider: (() -> String)?

    /** [defaultProvider] 是否已返回原始 SQL 表达式。 Whether [defaultProvider] already returns a raw SQL expression. */
    public val defaultIsRawSql: Boolean

    /** 把内存中的值转换成其 SQLite 存储表示。 Converts an in-memory value into its SQLite storage representation. */
    public val save: ((R) -> W)?

    /** 把 SQLite 存储值还原成内存中的表示。 Converts a SQLite storage value back into its in-memory representation. */
    public val restore: ((W) -> R)?

    /** 外键目标表；没有外键时为 `null`。 Foreign-key target table, or `null` if there is no FK. */
    public val referencedTable: String?

    /** 外键目标列，默认为 `id`。 Foreign-key target column, defaults to `id`. */
    public val referencedColumn: String?

    /** `ON DELETE` 引用动作。 `ON DELETE` referential action. */
    public val onDelete: ForeignKeyAction?

    /** `ON UPDATE` 引用动作。 `ON UPDATE` referential action. */
    public val onUpdate: ForeignKeyAction?

    /** 附加到该列的预渲染 `CHECK` 表达式（若有）。 Pre-rendered `CHECK` expression attached to this column, if any. */
    public val checkExpression: String?

    /** 该列可选的 `COLLATE` 子句。 Optional `COLLATE` clause for this column. */
    public val collate: Collation?

    /** `GENERATED ALWAYS AS` 使用的表达式。 Expression used for `GENERATED ALWAYS AS`. */
    public val generatedAsExpression: String?

    /** 生成列是存储列还是虚拟列。 Whether a generated column is stored rather than virtual. */
    public val isStoredGenerated: Boolean

    /** 投影时替代 [fieldName] 的可选别名。 Optional alias used in projections instead of [fieldName]. */
    public val alias: String?
}

/**
 * 用于在 [Table] 上声明列的可变构建器。
 *
 * schema 属性通过 [Column] 的公共读取器访问；修改只能经由每个属性上的
 * [internal set]，由流式构建器方法完成。
 *
 * Mutable builder for declaring a column on a [Table].
 *
 * Schema attributes use public read accessors from [Column]; mutation is limited
 * to fluent builder methods via an [internal set] on each property.
 */
@StormDsl
public class ColumnBuilder<T : Table, R, W>(
    public override val fieldName: String,
    public override val kotlinType: KClass<*>,
    public override val dataType: DataType,
) : Column<R, W>, TableColumn<T, R, W> {
    public override var tableName: String? = null
        internal set

    public override var isPrimaryKey: Boolean = false
        internal set

    public override var isAutoincrement: Boolean = false
        internal set

    public override var isNull: Boolean = false
        internal set

    public override var isUnique: Boolean = false
        internal set

    public override var defaultProvider: (() -> String)? = null
        internal set

    public override var defaultIsRawSql: Boolean = false
        internal set

    public override var save: ((R) -> W)? = null
        internal set

    public override var restore: ((W) -> R)? = null
        internal set

    public override var referencedTable: String? = null
        internal set

    public override var referencedColumn: String? = null
        internal set

    public override var onDelete: ForeignKeyAction? = null
        internal set

    public override var onUpdate: ForeignKeyAction? = null
        internal set

    public override var checkExpression: String? = null
        internal set

    public override var collate: Collation? = null
        internal set

    public override var generatedAsExpression: String? = null
        internal set

    public override var isStoredGenerated: Boolean = false
        internal set

    public override var alias: String? = null
        internal set

    /** 返回以 [name] 为别名、用于投影的列副本。 Returns a copy of this column aliased as [name] for use in projections. */
    public fun `as`(name: String): ColumnBuilder<T, R, W> {
        val copy = ColumnBuilder<T, R, W>(fieldName, kotlinType, dataType)
        copy.tableName = tableName
        copy.isPrimaryKey = isPrimaryKey
        copy.isAutoincrement = isAutoincrement
        copy.isNull = isNull
        copy.isUnique = isUnique
        copy.defaultProvider = defaultProvider
        copy.defaultIsRawSql = defaultIsRawSql
        copy.save = save
        copy.restore = restore
        copy.referencedTable = referencedTable
        copy.referencedColumn = referencedColumn
        copy.onDelete = onDelete
        copy.onUpdate = onUpdate
        copy.checkExpression = checkExpression
        copy.collate = collate
        copy.generatedAsExpression = generatedAsExpression
        copy.isStoredGenerated = isStoredGenerated
        copy.alias = name
        return copy
    }

    /** 把该列标记为主键。 Marks this column as the primary key. */
    public fun primaryKey(): ColumnBuilder<T, R, W> {
        isPrimaryKey = true
        return this
    }

    /** 把该列标记为可空，并把 Kotlin 类型提升为 `T?`。 Marks this column as nullable and lifts its Kotlin type to `T?`. */
    @Suppress("UNCHECKED_CAST")
    public fun nullable(): ColumnBuilder<T, R?, W> {
        isNull = true
        val originalSave = save
        if (originalSave != null) {
            save = ({ value: R? -> if (value == null) null as W else originalSave(value) })
                    as ((R) -> W)
        }
        return this as ColumnBuilder<T, R?, W>
    }

    /** 把该列标记为非空。 Marks this column as non-nullable. */
    public fun notNull(): ColumnBuilder<T, R, W> {
        isNull = false
        return this
    }

    /** 把该列标记为 `UNIQUE`。 Marks this column as `UNIQUE`. */
    public fun unique(): ColumnBuilder<T, R, W> {
        isUnique = true
        return this
    }

    /** 为该列设置字面量 SQL 默认值。 Sets a literal SQL default value for this column. */
    public fun default(value: W): ColumnBuilder<T, R?, W> {
        defaultProvider = { value.toString() }
        @Suppress("UNCHECKED_CAST")
        return this as ColumnBuilder<T, R?, W>
    }

    /** 用 [block] 惰性计算该列的 SQL 默认值。 Sets a SQL default value computed lazily by [block]. */
    @Suppress("UNCHECKED_CAST")
    public fun default(block: () -> W): ColumnBuilder<T, R?, W> {
        defaultProvider = { block().toString() }
        return this as ColumnBuilder<T, R?, W>
    }

    /**
     * 设置原始 SQL `DEFAULT` 表达式，原样使用，不加引号也不转义。
     *
     * Sets a raw SQL `DEFAULT` expression, used verbatim and never quoted or escaped.
     */
    public fun defaultRaw(sql: String): ColumnBuilder<T, R, W> {
        defaultProvider = { sql }
        defaultIsRawSql = true
        return this
    }

    /** 为该列安装自定义的 [save]/[restore] 转换器。 Installs custom [save]/[restore] converters for this column's value. */
    @Suppress("UNCHECKED_CAST")
    public fun <R2> transform(save: (R2) -> W, restore: (W) -> R2): ColumnBuilder<T, R2, W> {
        this.save = save as ((R) -> W)
        this.restore = restore as ((W) -> R)
        return this as ColumnBuilder<T, R2, W>
    }

    /**
     * 声明指向 [referencedTable].[referencedColumn] 的外键引用。
     *
     * Declares a foreign-key reference to [referencedTable].[referencedColumn].
     */
    public fun references(
        referencedTable: Table,
        referencedColumn: String = "id",
        onDelete: ForeignKeyAction? = null,
        onUpdate: ForeignKeyAction? = null,
    ): ColumnBuilder<T, R, W> {
        this.referencedTable = referencedTable.tableName
        this.referencedColumn = referencedColumn
        this.onDelete = onDelete
        this.onUpdate = onUpdate
        return this
    }

    /** 通过 [block] 为该列添加 `CHECK` 约束。 Adds a `CHECK` constraint to this column via [block]. */
    public fun check(block: CheckDsl.() -> CheckExpression): ColumnBuilder<T, R, W> {
        checkExpression = CheckDsl(fieldName).block().build()
        return this
    }

    /** 设置该列的 SQLite 排序规则。 Sets the SQLite collation for this column. */
    public fun collate(collation: Collation): ColumnBuilder<T, R, W> {
        collate = collation
        return this
    }

    /**
     * 把该列声明为 `GENERATED ALWAYS AS (表达式)`。
     *
     * Declares this column as `GENERATED ALWAYS AS (expression)`.
     */
    public fun generatedAs(
        expression: String,
        stored: Boolean = false
    ): ColumnBuilder<T, R, W> {
        generatedAsExpression = expression
        isStoredGenerated = stored
        return this
    }

    public companion object {
        /**
         * 构建 [dataType] 类型的列，值类型为 [R]，存储类型为 [W]。
         *
         * Builds a column of [dataType] holding values of type [R] stored as [W].
         */
        public inline operator fun <T : Table, reified R, reified W> invoke(
            fieldName: String,
            dataType: DataType
        ): ColumnBuilder<T, R, W> {
            return ColumnBuilder(fieldName = fieldName, kotlinType = R::class, dataType = dataType)
        }
    }
}

/** 把列默认值设为 `CURRENT_TIMESTAMP`。 Sets the column default to `CURRENT_TIMESTAMP`. */
public fun <T : Table, R> ColumnBuilder<T, R, String>.defaultCurrentTimestamp(): ColumnBuilder<T, R, String> {
    defaultProvider = { "CURRENT_TIMESTAMP" }
    defaultIsRawSql = true
    return this
}

/** 把列默认值设为 `CURRENT_TIME`。 Sets the column default to `CURRENT_TIME`. */
public fun <T : Table, R> ColumnBuilder<T, R, String>.defaultCurrentTime(): ColumnBuilder<T, R, String> {
    defaultProvider = { "CURRENT_TIME" }
    defaultIsRawSql = true
    return this
}

/** 把列默认值设为 `CURRENT_DATE`。 Sets the column default to `CURRENT_DATE`. */
public fun <T : Table, R> ColumnBuilder<T, R, String>.defaultCurrentDate(): ColumnBuilder<T, R, String> {
    defaultProvider = { "CURRENT_DATE" }
    defaultIsRawSql = true
    return this
}

internal fun <T : Table, R, W> ColumnBuilder<T, R, W>.autoincrementImpl(): ColumnBuilder<T, R, W> {
    check(dataType == DataType.INTEGER) {
        "AUTOINCREMENT is only allowed on an INTEGER PRIMARY KEY column " +
                "('$fieldName' is $dataType). See https://sqlite.org/autoinc.html"
    }
    check(isPrimaryKey) {
        "AUTOINCREMENT requires the column to be a PRIMARY KEY " +
                "(call primaryKey() before autoincrement() on '$fieldName')."
    }
    isAutoincrement = true
    return this
}

/** 把该 `Long` 列标记为 `AUTOINCREMENT`。 Marks this `Long` column as `AUTOINCREMENT`. */
@JvmName("autoincrementLong")
public fun <T : Table, C : ColumnBuilder<T, Long, Long>> C.autoincrement(): C =
    autoincrementImpl() as C

/** 把该 `Int` 列标记为 `AUTOINCREMENT`。 Marks this `Int` column as `AUTOINCREMENT`. */
@JvmName("autoincrementInt")
public fun <T : Table, C : ColumnBuilder<T, Int, Int>> C.autoincrement(): C =
    autoincrementImpl() as C
