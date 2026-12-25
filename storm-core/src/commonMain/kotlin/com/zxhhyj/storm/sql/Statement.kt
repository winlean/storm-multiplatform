package com.zxhhyj.storm.sql

/**
 * 语句树的根节点；每个节点都渲染为一条完整的 SQL 语句。
 *
 * Root of the statement tree; every node renders to one complete SQL statement.
 */
public sealed interface Statement {

    /** 把 [stmt] 命名为 [name] 的 `WITH` 公共表表达式。 A `WITH` common table expression that names [stmt] as [name]. */
    public data class Cte(
        val name: String,
        val columns: List<String> = emptyList(),
        val recursive: Boolean = false,
        val materialised: Materialize? = null,
        val stmt: SelectStmt,
    ) : Statement

    /** 公共表表达式是否标注 `MATERIALIZED`。 Whether a common table expression is marked `MATERIALIZED`. */
    public enum class Materialize { MATERIALIZED, NOT_MATERIALIZED }

    /**
     * 一条 `SELECT` 语句，含 `WITH`、`ORDER BY`、`LIMIT` 与 `FOR UPDATE` 部分。
     *
     * A `SELECT` statement with its `WITH`, `ORDER BY`, `LIMIT` and `FOR UPDATE` parts.
     */
    public data class SelectStmt(
        val distinct: Boolean = false,
        val columns: List<SelectItem> = emptyList(),
        val from: FromClause? = null,
        val where: SqlNode? = null,
        val groupBy: List<SqlNode> = emptyList(),
        val having: SqlNode? = null,
        val orderBy: List<SqlNode.OrderByItem> = emptyList(),
        val limit: SqlNode? = null,
        val offset: SqlNode? = null,
        val withClauses: List<Cte> = emptyList(),
        val compound: CompoundSelect? = null,
        val forUpdate: ForUpdateClause? = null,
    ) : Statement

    /**
     * 追加到 `SELECT` 之后的行锁子句（`FOR UPDATE [OF …] [NOWAIT|SKIP LOCKED]`）。
     *
     * Row-locking clause appended to a `SELECT` (`FOR UPDATE [OF …] [NOWAIT|SKIP LOCKED]`).
     */
    public data class ForUpdateClause(
        val columns: List<SqlNode> = emptyList(),
        val nowait: Boolean = false,
        val skipLocked: Boolean = false,
    )

    /** `INSERT` 语句；[source] 提供要插入的行。 An `INSERT` statement; [source] supplies the rows to insert. */
    public data class InsertStmt(
        val table: SqlNode,
        val columns: List<SqlNode> = emptyList(),
        val source: InsertSource = InsertSource.Empty,
        val onConflict: OnConflictClause? = null,
        val returning: List<SqlNode>? = null,
        val conflictResolution: ConflictResolution? = null,
    ) : Statement

    /** `INSERT` 的 `OR REPLACE` 风格冲突处理策略。 The `OR REPLACE`-style conflict policy of an `INSERT`. */
    public enum class ConflictResolution { ROLLBACK, ABORT, FAIL, IGNORE, REPLACE }

    /** `INSERT` 的数据来源。 Where an `INSERT` takes its rows from. */
    public sealed interface InsertSource {
        /** 显式的 `VALUES (…), (…)` 行列表。 An explicit `VALUES (…), (…)` row list. */
        public data class Values(val rows: List<List<SqlNode>>) : InsertSource
        /** 由 `SELECT` 产出的行。 Rows produced by a `SELECT`. */
        public data class Select(val select: SelectStmt) : InsertSource
        /** `DEFAULT VALUES` 形式。 The `DEFAULT VALUES` form. */
        public data object DefaultValues : InsertSource
        /** 尚未设置数据来源的插入。 An insert whose source has not been set yet. */
        public data object Empty : InsertSource
    }

    /**
     * `UPDATE` 语句，含 `SET` 及可选的 `FROM`、`ORDER BY`、`LIMIT`。
     *
     * An `UPDATE` statement with `SET`, optional `FROM`, `ORDER BY` and `LIMIT`.
     */
    public data class UpdateStmt(
        val table: SqlNode,
        val sets: List<Pair<SqlNode, SqlNode>>,
        val where: SqlNode? = null,
        val from: List<JoinClause> = emptyList(),
        val orderBy: List<SqlNode.OrderByItem> = emptyList(),
        val limit: SqlNode? = null,
        val returning: List<SqlNode>? = null,
        val with: List<Cte> = emptyList(),
    ) : Statement

    /**
     * `DELETE` 语句，含可选的 `USING`、`ORDER BY`、`LIMIT`。
     *
     * A `DELETE` statement with optional `USING`, `ORDER BY` and `LIMIT`.
     */
    public data class DeleteStmt(
        val table: SqlNode,
        val where: SqlNode? = null,
        val using: List<JoinClause> = emptyList(),
        val orderBy: List<SqlNode.OrderByItem> = emptyList(),
        val limit: SqlNode? = null,
        val returning: List<SqlNode>? = null,
        val with: List<Cte> = emptyList(),
    ) : Statement

    /** 合并两个 `SELECT` 的集合运算符。 The set operator that combines two `SELECT`s. */
    public enum class SetOp { UNION, INTERSECT, EXCEPT }

    /** 通过 [op] 附加到前一条 `SELECT` 之后的第二条 `SELECT`。 A second `SELECT` attached to the first through [op]. */
    public data class CompoundSelect(
        val op: SetOp,
        val all: Boolean = false,
        val select: SelectStmt,
    )

    /** 选择列表中的一个表达式，可带别名。 One expression of the select list, optionally aliased. */
    public data class SelectItem(
        val expr: SqlNode,
        val alias: String? = null,
    )

    /** `FROM` 子句：表、其别名以及作用于其上的连接。 The `FROM` clause: a table, its alias and the joins applied to it. */
    public data class FromClause(
        val table: SqlNode,
        val tableAlias: String? = null,
        val joins: List<JoinClause> = emptyList(),
        val lateral: Boolean = false,
    )

    /**
     * 一条 `JOIN`，含其种类、表、别名与 `ON`/`USING` 条件。
     *
     * A single `JOIN` with its kind, table, alias and `ON`/`USING` condition.
     */
    public data class JoinClause(
        val kind: JoinKind,
        val table: SqlNode,
        val tableAlias: String? = null,
        val on: SqlNode? = null,
        val using: List<SqlNode> = emptyList(),
        val natural: Boolean = false,
        val lateral: Boolean = false,
    )

    /** 连接的种类。 The kind of a join. */
    public enum class JoinKind {
        INNER, LEFT, RIGHT, FULL, CROSS, NATURAL_INNER, NATURAL_LEFT, NATURAL_RIGHT
    }

    /**
     * `CREATE TABLE` 语句，含列定义与表级约束。
     *
     * A `CREATE TABLE` statement with its columns and table-level constraints.
     */
    public data class CreateTableStmt(
        val name: String,
        val ifNotExists: Boolean = false,
        val columns: List<ColumnDef> = emptyList(),
        val primaryKeys: List<SqlNode> = emptyList(),
        val uniqueKeys: List<List<SqlNode>> = emptyList(),
        val checkConstraints: List<SqlNode> = emptyList(),
        val foreignKeys: List<ForeignKey> = emptyList(),
        val withoutRowid: Boolean = false,
        val strict: Boolean = false,
    ) : Statement

    /** `DROP TABLE` 语句。 A `DROP TABLE` statement. */
    public data class DropTableStmt(
        val name: String,
        val ifExists: Boolean = false,
    ) : Statement

    /** 执行单个 [action] 的 `ALTER TABLE` 语句。 An `ALTER TABLE` statement performing a single [action]. */
    public data class AlterTableStmt(
        val table: String,
        val action: AlterAction,
    ) : Statement

    /** `CREATE INDEX` 语句，可为唯一索引或部分索引。 A `CREATE INDEX` statement, optionally unique or partial. */
    public data class CreateIndexStmt(
        val name: String,
        val table: String,
        val columns: List<IndexedColumn> = emptyList(),
        val unique: Boolean = false,
        val ifNotExists: Boolean = false,
        val whereExpr: SqlNode? = null,
    ) : Statement

    /** `DROP INDEX` 语句。 A `DROP INDEX` statement. */
    public data class DropIndexStmt(
        val name: String,
        val ifExists: Boolean = false,
    ) : Statement

    /** 基于 [select] 的 `CREATE VIEW` 语句。 A `CREATE VIEW` statement over [select]. */
    public data class CreateViewStmt(
        val name: String,
        val columns: List<String> = emptyList(),
        val select: SelectStmt,
        val temporary: Boolean = false,
        val ifNotExists: Boolean = false,
        val checkOption: CheckOptionScope? = null,
    ) : Statement

    /** 视图 `WITH CHECK OPTION` 的作用范围。 The scope of a view's `WITH CHECK OPTION`. */
    public enum class CheckOptionScope { CASCADED, LOCAL }

    /** `DROP VIEW` 语句。 A `DROP VIEW` statement. */
    public data class DropViewStmt(
        val name: String,
        val ifExists: Boolean = false,
    ) : Statement

    /** 开启事务的 `BEGIN` 语句。 A `BEGIN` statement that opens a transaction. */
    public data class BeginStmt(
        val mode: BeginMode = BeginMode.DEFERRED,
    ) : Statement

    /** `BEGIN` 的加锁模式。 The locking mode of a `BEGIN`. */
    public enum class BeginMode { DEFERRED, IMMEDIATE, EXCLUSIVE }

    /** `COMMIT`（或 `END`）语句。 A `COMMIT` (or `END`) statement. */
    public data class CommitStmt(
        val end: Boolean = false,
    ) : Statement

    /** `ROLLBACK` 语句，可回滚到某个保存点。 A `ROLLBACK` statement, optionally back to a savepoint. */
    public data class RollbackStmt(
        val toSavepoint: String? = null,
    ) : Statement

    /**
     * `SAVEPOINT` 语句；[release] 为真时渲染 `RELEASE`。
     *
     * A `SAVEPOINT` statement, or `RELEASE` when [release] is set.
     */
    public data class SavepointStmt(
        val name: String,
        val release: Boolean = false,
    ) : Statement

    /** `RELEASE SAVEPOINT` 语句。 A `RELEASE SAVEPOINT` statement. */
    public data class ReleaseSavepointStmt(
        val name: String,
    ) : Statement

    /**
     * `CREATE TRIGGER` 语句，含触发时机、事件、条件与 [body]。
     *
     * A `CREATE TRIGGER` statement with its timing, event, condition and [body].
     */
    public data class CreateTriggerStmt(
        val name: String,
        val timing: TriggerTiming,
        val event: TriggerEvent,
        val onTable: String,
        val forEachRow: Boolean = false,
        val whenExpr: SqlNode? = null,
        val body: List<Statement>,
        val temporary: Boolean = false,
        val ifNotExists: Boolean = false,
    ) : Statement

    /** 触发器相对于触发语句的执行时机。 When a trigger fires relative to the triggering statement. */
    public enum class TriggerTiming { BEFORE, AFTER, INSTEAD_OF }

    /** `DROP TRIGGER` 语句。 A `DROP TRIGGER` statement. */
    public data class DropTriggerStmt(
        val name: String,
        val ifExists: Boolean = false,
    ) : Statement

    /**
     * `CREATE VIRTUAL TABLE` 语句，指定 [module] 及其参数。
     *
     * A `CREATE VIRTUAL TABLE` statement naming [module] and its arguments.
     */
    public data class CreateVirtualTableStmt(
        val name: String,
        val module: String,
        val arguments: List<SqlNode> = emptyList(),
        val ifNotExists: Boolean = false,
    ) : Statement

    /**
     * 把 [database] 绑定到 [name] 的 `ATTACH DATABASE` 语句。
     *
     * An `ATTACH DATABASE` statement that binds [database] to [name].
     */
    public data class AttachStmt(
        val database: SqlNode,
        val name: String,
    ) : Statement

    /** `DETACH DATABASE` 语句。 A `DETACH DATABASE` statement. */
    public data class DetachStmt(
        val name: String,
    ) : Statement

    /** `PRAGMA` 语句，可为赋值形式或调用形式。 A `PRAGMA` statement taken either as an assignment or as a call. */
    public data class PragmaStmt(
        val name: String,
        val value: SqlNode? = null,
        val asCall: Boolean = false,
    ) : Statement

    /** 包裹 [inner] 的 `EXPLAIN [QUERY PLAN]` 语句。 An `EXPLAIN [QUERY PLAN]` wrapper around [inner]. */
    public data class ExplainStmt(
        val inner: Statement,
        val queryPlan: Boolean = false,
    ) : Statement

    /** `VACUUM` 语句，可输出到文件。 A `VACUUM` statement, optionally into a file. */
    public data class VacuumStmt(
        val schema: String? = null,
        val intoFile: SqlNode? = null,
    ) : Statement

    /** `REINDEX` 语句，可只针对单个目标。 A `REINDEX` statement, optionally for a single target. */
    public data class ReindexStmt(
        val target: String? = null,
    ) : Statement

    /** `ANALYZE` 语句，可只针对单个目标。 An `ANALYZE` statement, optionally for a single target. */
    public data class AnalyzeStmt(
        val target: String? = null,
    ) : Statement
}

/** `INSERT` 的 `ON CONFLICT` 子句。 The `ON CONFLICT` clause of an `INSERT`. */
public sealed interface OnConflictClause {
    /** 冲突目标列；为空表示任意约束都可触发。 Conflict target columns; empty means any constraint may match. */
    public val target: List<SqlNode>

    /** `DO NOTHING` 形式。 The `DO NOTHING` form. */
    public data class DoNothing(override val target: List<SqlNode>) : OnConflictClause
    /** `DO UPDATE SET …` 形式，可带 [where] 作为条件。 The `DO UPDATE SET …` form, optionally guarded by [where]. */
    public data class DoUpdate(
        override val target: List<SqlNode>,
        val sets: List<Pair<SqlNode, SqlNode>>,
        val where: SqlNode? = null,
    ) : OnConflictClause
}

/** `CREATE TABLE` 中的一列定义。 One column definition inside `CREATE TABLE`. */
public data class ColumnDef(
    val name: String,
    val type: DataType? = null,
    val generated: GeneratedColumnDef? = null,
    val primaryKey: Boolean = false,
    val autoincrement: Boolean = false,
    val unique: Boolean = false,
    val collate: String? = null,
    val references: ForeignKey? = null,
    val defaultExpr: SqlNode? = null,
    val check: SqlNode? = null,
    val nullable: Boolean = true,
)

/** `GENERATED ALWAYS AS (…)` 生成列表达式。 A `GENERATED ALWAYS AS (…)` column expression. */
public data class GeneratedColumnDef(
    val expr: SqlNode,
    val stored: Boolean = false,
)

/** 从本地列指向另一张表的外键引用。 A foreign-key reference from local columns to another table. */
public data class ForeignKey(
    val localColumns: List<String> = emptyList(),
    val foreignTable: String,
    val foreignColumns: List<String> = emptyList(),
    val onDelete: ReferentialAction? = null,
    val onUpdate: ReferentialAction? = null,
    val match: String? = null,
    val deferrable: Boolean = false,
    val notDeferrable: Boolean = false,
)

/** 被引用行被删除或更新时采取的动作。 The action taken when a referenced row is deleted or updated. */
public enum class ReferentialAction { SET_NULL, SET_DEFAULT, CASCADE, RESTRICT, NO_ACTION }

/** `ALTER TABLE` 语句的一个动作。 One action of an `ALTER TABLE` statement. */
public sealed interface AlterAction {
    /** `RENAME TO <newName>` 动作。 The `RENAME TO <newName>` action. */
    public data class RenameTo(val newName: String) : AlterAction
    /** `RENAME COLUMN <oldName> TO <newName>` 动作。 The `RENAME COLUMN <oldName> TO <newName>` action. */
    public data class RenameColumn(val oldName: String, val newName: String) : AlterAction
    /** `ADD COLUMN <column>` 动作。 The `ADD COLUMN <column>` action. */
    public data class AddColumn(val column: ColumnDef) : AlterAction
    /** `DROP COLUMN <name>` 动作。 The `DROP COLUMN <name>` action. */
    public data class DropColumn(val name: String) : AlterAction
}

/** `CREATE INDEX` 列列表中的一列。 One column of a `CREATE INDEX` column list. */
public data class IndexedColumn(
    val expr: SqlNode,
    val direction: SqlNode.SortDirection = SqlNode.SortDirection.ASC,
    val collate: String? = null,
)

/** 触发触发器的语句。 The statement that fires a trigger. */
public sealed interface TriggerEvent {
    /** 在 `INSERT` 时触发。 Fires on `INSERT`. */
    public data object Insert : TriggerEvent
    /** 在 `DELETE` 时触发。 Fires on `DELETE`. */
    public data object Delete : TriggerEvent
    /** 在 `UPDATE` 时触发，可限定到 [columns]。 Fires on `UPDATE`, optionally restricted to [columns]. */
    public data class Update(val columns: List<String> = emptyList()) : TriggerEvent
}

/** `Statement.Cte` 的顶层别名。 Top-level alias for [Statement.Cte]. */
public typealias Cte = Statement.Cte
/** `Statement.Materialize` 的顶层别名。 Top-level alias for [Statement.Materialize]. */
public typealias Materialize = Statement.Materialize
/** `Statement.SelectStmt` 的顶层别名。 Top-level alias for [Statement.SelectStmt]. */
public typealias SelectStmt = Statement.SelectStmt
/** `Statement.InsertStmt` 的顶层别名。 Top-level alias for [Statement.InsertStmt]. */
public typealias InsertStmt = Statement.InsertStmt
/** `Statement.ConflictResolution` 的顶层别名。 Top-level alias for [Statement.ConflictResolution]. */
public typealias ConflictResolution = Statement.ConflictResolution
/** `Statement.InsertSource` 的顶层别名。 Top-level alias for [Statement.InsertSource]. */
public typealias InsertSource = Statement.InsertSource
/** `Statement.UpdateStmt` 的顶层别名。 Top-level alias for [Statement.UpdateStmt]. */
public typealias UpdateStmt = Statement.UpdateStmt
/** `Statement.DeleteStmt` 的顶层别名。 Top-level alias for [Statement.DeleteStmt]. */
public typealias DeleteStmt = Statement.DeleteStmt
/** `Statement.SetOp` 的顶层别名。 Top-level alias for [Statement.SetOp]. */
public typealias SetOp = Statement.SetOp
/** `Statement.CompoundSelect` 的顶层别名。 Top-level alias for [Statement.CompoundSelect]. */
public typealias CompoundSelect = Statement.CompoundSelect
/** `Statement.SelectItem` 的顶层别名。 Top-level alias for [Statement.SelectItem]. */
public typealias SelectItem = Statement.SelectItem
/** `Statement.FromClause` 的顶层别名。 Top-level alias for [Statement.FromClause]. */
public typealias FromClause = Statement.FromClause
/** `Statement.JoinClause` 的顶层别名。 Top-level alias for [Statement.JoinClause]. */
public typealias JoinClause = Statement.JoinClause
/** `Statement.JoinKind` 的顶层别名。 Top-level alias for [Statement.JoinKind]. */
public typealias JoinKind = Statement.JoinKind
/** `Statement.CreateTableStmt` 的顶层别名。 Top-level alias for [Statement.CreateTableStmt]. */
public typealias CreateTableStmt = Statement.CreateTableStmt
/** `Statement.DropTableStmt` 的顶层别名。 Top-level alias for [Statement.DropTableStmt]. */
public typealias DropTableStmt = Statement.DropTableStmt
/** `Statement.AlterTableStmt` 的顶层别名。 Top-level alias for [Statement.AlterTableStmt]. */
public typealias AlterTableStmt = Statement.AlterTableStmt
/** `Statement.CreateIndexStmt` 的顶层别名。 Top-level alias for [Statement.CreateIndexStmt]. */
public typealias CreateIndexStmt = Statement.CreateIndexStmt
/** `Statement.DropIndexStmt` 的顶层别名。 Top-level alias for [Statement.DropIndexStmt]. */
public typealias DropIndexStmt = Statement.DropIndexStmt
/** `Statement.CreateViewStmt` 的顶层别名。 Top-level alias for [Statement.CreateViewStmt]. */
public typealias CreateViewStmt = Statement.CreateViewStmt
/** `Statement.CheckOptionScope` 的顶层别名。 Top-level alias for [Statement.CheckOptionScope]. */
public typealias CheckOptionScope = Statement.CheckOptionScope
/** `Statement.DropViewStmt` 的顶层别名。 Top-level alias for [Statement.DropViewStmt]. */
public typealias DropViewStmt = Statement.DropViewStmt
/** `Statement.BeginStmt` 的顶层别名。 Top-level alias for [Statement.BeginStmt]. */
public typealias BeginStmt = Statement.BeginStmt
/** `Statement.BeginMode` 的顶层别名。 Top-level alias for [Statement.BeginMode]. */
public typealias BeginMode = Statement.BeginMode
/** `Statement.CommitStmt` 的顶层别名。 Top-level alias for [Statement.CommitStmt]. */
public typealias CommitStmt = Statement.CommitStmt
/** `Statement.RollbackStmt` 的顶层别名。 Top-level alias for [Statement.RollbackStmt]. */
public typealias RollbackStmt = Statement.RollbackStmt
/** `Statement.SavepointStmt` 的顶层别名。 Top-level alias for [Statement.SavepointStmt]. */
public typealias SavepointStmt = Statement.SavepointStmt
/** `Statement.ReleaseSavepointStmt` 的顶层别名。 Top-level alias for [Statement.ReleaseSavepointStmt]. */
public typealias ReleaseSavepointStmt = Statement.ReleaseSavepointStmt
/** `Statement.CreateTriggerStmt` 的顶层别名。 Top-level alias for [Statement.CreateTriggerStmt]. */
public typealias CreateTriggerStmt = Statement.CreateTriggerStmt
/** `Statement.TriggerTiming` 的顶层别名。 Top-level alias for [Statement.TriggerTiming]. */
public typealias TriggerTiming = Statement.TriggerTiming
/** `Statement.DropTriggerStmt` 的顶层别名。 Top-level alias for [Statement.DropTriggerStmt]. */
public typealias DropTriggerStmt = Statement.DropTriggerStmt
/** `Statement.CreateVirtualTableStmt` 的顶层别名。 Top-level alias for [Statement.CreateVirtualTableStmt]. */
public typealias CreateVirtualTableStmt = Statement.CreateVirtualTableStmt
/** `Statement.AttachStmt` 的顶层别名。 Top-level alias for [Statement.AttachStmt]. */
public typealias AttachStmt = Statement.AttachStmt
/** `Statement.DetachStmt` 的顶层别名。 Top-level alias for [Statement.DetachStmt]. */
public typealias DetachStmt = Statement.DetachStmt
/** `Statement.PragmaStmt` 的顶层别名。 Top-level alias for [Statement.PragmaStmt]. */
public typealias PragmaStmt = Statement.PragmaStmt
/** `Statement.ExplainStmt` 的顶层别名。 Top-level alias for [Statement.ExplainStmt]. */
public typealias ExplainStmt = Statement.ExplainStmt
/** `Statement.VacuumStmt` 的顶层别名。 Top-level alias for [Statement.VacuumStmt]. */
public typealias VacuumStmt = Statement.VacuumStmt
/** `Statement.ReindexStmt` 的顶层别名。 Top-level alias for [Statement.ReindexStmt]. */
public typealias ReindexStmt = Statement.ReindexStmt
/** `Statement.AnalyzeStmt` 的顶层别名。 Top-level alias for [Statement.AnalyzeStmt]. */
public typealias AnalyzeStmt = Statement.AnalyzeStmt
