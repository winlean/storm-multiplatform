package com.zxhhyj.storm.sql.renderer

import com.zxhhyj.storm.sql.AlterAction
import com.zxhhyj.storm.sql.ColumnDef
import com.zxhhyj.storm.sql.ForeignKey
import com.zxhhyj.storm.sql.GeneratedColumnDef
import com.zxhhyj.storm.sql.IndexedColumn
import com.zxhhyj.storm.sql.RenderEngine
import com.zxhhyj.storm.sql.ReferentialAction
import com.zxhhyj.storm.sql.SqlFeature
import com.zxhhyj.storm.sql.SqlFragment
import com.zxhhyj.storm.sql.SqlNode
import com.zxhhyj.storm.sql.SqliteRenderer
import com.zxhhyj.storm.sql.Statement
import com.zxhhyj.storm.sql.TriggerEvent

internal fun SqliteRenderer.renderCreateTableTo(
    t: Statement.CreateTableStmt,
    out: SqlFragment.Builder
) {
    require(!t.withoutRowid || dialect.supports(SqlFeature.WithoutRowId)) {
        "Dialect '${dialect.name}' does not support WITHOUT ROWID tables."
    }
    require(!t.strict || dialect.supports(SqlFeature.Strict)) {
        "Dialect '${dialect.name}' does not support STRICT tables."
    }
    out.append("CREATE TABLE ")
    if (t.ifNotExists) out.append("IF NOT EXISTS ")
    out.append(quoteIdent(t.name)).append(" (")
    var first = true
    val tableForeignKeys = t.foreignKeys.toMutableList()
    for (c in t.columns) {
        if (!first) out.append(", ")
        if (c.references != null && !dialect.supports(SqlFeature.InlineForeignKeys)) {
            tableForeignKeys += c.references.copy(localColumns = listOf(c.name))
            renderColumnDefTo(c.copy(references = null), out)
        } else {
            renderColumnDefTo(c, out)
        }
        first = false
    }
    if (t.primaryKeys.isNotEmpty()) {
        if (!first) out.append(", ")
        out.append("PRIMARY KEY (")
        joinTo(t.primaryKeys, ", ", out) { renderExprTo(it, RenderEngine.Precedence.OR, out) }
        out.append(')')
        first = false
    }
    for (uk in t.uniqueKeys) {
        if (!first) out.append(", ")
        out.append("UNIQUE (")
        joinTo(uk, ", ", out) { renderExprTo(it, RenderEngine.Precedence.OR, out) }
        out.append(')')
        first = false
    }
    for (ck in t.checkConstraints) {
        if (!first) out.append(", ")
        out.append("CHECK (")
        renderExprTo(ck, RenderEngine.Precedence.OR, out)
        out.append(')')
        first = false
    }
    for (fk in tableForeignKeys) {
        if (!first) out.append(", ")
        renderForeignKeyInlineTo(fk, out)
        first = false
    }
    out.append(')')
    if (t.withoutRowid) out.append(" WITHOUT ROWID")
    if (t.strict) out.append(if (t.withoutRowid) ", STRICT" else " STRICT")
}

internal fun SqliteRenderer.renderColumnDefTo(c: ColumnDef, out: SqlFragment.Builder) {
    out.append(quoteIdent(c.name))
    if (c.type != null) out.append(" ").append(dialect.columnType(c.type))
    if (c.generated != null) {
        require(c.generated.stored || dialect.supports(SqlFeature.VirtualGeneratedColumns)) {
            "Dialect '${dialect.name}' does not support virtual generated columns."
        }
        out.append(" ")
        renderGeneratedColumnInlineTo(c.generated, out)
    }
    if (c.primaryKey) out.append(" PRIMARY KEY")
    if (c.autoincrement) out.append(dialect.autoincrementClause())
    if (c.unique) out.append(" UNIQUE")
    if (c.collate != null) out.append(" COLLATE ").append(quoteIdent(c.collate))
    if (c.references != null) {
        require(dialect.supports(SqlFeature.InlineForeignKeys) && c.references.localColumns.isEmpty()) {
            "Inline REFERENCES is unsupported here; declare a table-level foreign key."
        }
        out.append(' ')
        renderForeignKeyInlineTo(c.references, out)
    }
    if (c.defaultExpr != null) {
        out.append(" DEFAULT (")
        renderExprTo(c.defaultExpr, RenderEngine.Precedence.OR, out)
        out.append(')')
    }
    if (c.check != null) {
        out.append(" CHECK (")
        renderExprTo(c.check, RenderEngine.Precedence.OR, out)
        out.append(')')
    }
    if (!c.nullable) out.append(" NOT NULL")
}

internal fun SqliteRenderer.renderForeignKeyInlineTo(f: ForeignKey, out: SqlFragment.Builder) {
    require(dialect.supports(SqlFeature.ForeignKeySetDefault) ||
            f.onDelete != ReferentialAction.SET_DEFAULT && f.onUpdate != ReferentialAction.SET_DEFAULT) {
        "Dialect '${dialect.name}' does not support SET DEFAULT foreign key actions."
    }
    if (f.localColumns.isNotEmpty()) {
        out.append("FOREIGN KEY (")
        for ((i, c) in f.localColumns.withIndex()) {
            if (i > 0) out.append(", ")
            out.append(quoteIdent(c))
        }
        out.append(") ")
    }
    out.append("REFERENCES ").append(quoteIdent(f.foreignTable))
    if (f.foreignColumns.isNotEmpty()) {
        out.append(" (")
        for ((i, c) in f.foreignColumns.withIndex()) {
            if (i > 0) out.append(", ")
            out.append(quoteIdent(c))
        }
        out.append(')')
    }
    if (f.onDelete != null) out.append(" ON DELETE ").append(renderRefAction(f.onDelete))
    if (f.onUpdate != null) out.append(" ON UPDATE ").append(renderRefAction(f.onUpdate))
    if (f.match != null) out.append(" MATCH ").append(f.match)
    if (f.deferrable) out.append(" DEFERRABLE")
    if (f.notDeferrable) out.append(" NOT DEFERRABLE")
}

private fun SqliteRenderer.renderGeneratedColumnInlineTo(
    g: GeneratedColumnDef,
    out: SqlFragment.Builder,
) {
    out.append("GENERATED ALWAYS AS (")
    renderExprTo(g.expr, RenderEngine.Precedence.OR, out)
    out.append(") ").append(if (g.stored) "STORED" else "VIRTUAL")
}

internal fun SqliteRenderer.renderAlterTableTo(
    a: Statement.AlterTableStmt,
    out: SqlFragment.Builder
) {
    out.append("ALTER TABLE ").append(quoteIdent(a.table))
    when (val act = a.action) {
        is AlterAction.RenameTo -> out.append(" RENAME TO ").append(quoteIdent(act.newName))
        is AlterAction.RenameColumn -> {
            out.append(" RENAME COLUMN ").append(quoteIdent(act.oldName))
                .append(" TO ").append(quoteIdent(act.newName))
        }

        is AlterAction.AddColumn -> {
            out.append(" ADD COLUMN ")
            renderColumnDefTo(act.column, out)
        }

        is AlterAction.DropColumn -> out.append(" DROP COLUMN ").append(quoteIdent(act.name))
    }
}

internal fun SqliteRenderer.renderCreateIndexTo(
    c: Statement.CreateIndexStmt,
    out: SqlFragment.Builder
) {
    require(!c.ifNotExists || dialect.supports(SqlFeature.CreateIndexIfNotExists)) {
        "Dialect '${dialect.name}' does not support CREATE INDEX IF NOT EXISTS."
    }
    require(c.whereExpr == null || dialect.supports(SqlFeature.PartialIndex)) {
        "Dialect '${dialect.name}' does not support partial indexes."
    }
    out.append("CREATE ")
    if (c.unique) out.append("UNIQUE ")
    out.append("INDEX ")
    if (c.ifNotExists) out.append("IF NOT EXISTS ")
    out.append(quoteIdent(c.name)).append(" ON ").append(quoteIdent(c.table)).append(" (")
    for ((i, ic) in c.columns.withIndex()) {
        if (i > 0) out.append(", ")
        renderIndexedColumnTo(ic, out)
    }
    out.append(')')
    if (c.whereExpr != null) {
        out.append(" WHERE ")
        renderExprTo(c.whereExpr, RenderEngine.Precedence.OR, out)
    }
}

internal fun SqliteRenderer.renderIndexedColumnTo(c: IndexedColumn, out: SqlFragment.Builder) {
    renderExprTo(c.expr, RenderEngine.Precedence.OR, out)
    if (c.collate != null) out.append(" COLLATE ").append(quoteIdent(c.collate))
    if (c.direction != SqlNode.SortDirection.ASC) out.append(" DESC")
}

internal fun SqliteRenderer.renderCreateViewTo(
    v: Statement.CreateViewStmt,
    out: SqlFragment.Builder
) {
    out.append("CREATE ")
    if (v.temporary) out.append("TEMP ")
    out.append("VIEW ")
    if (v.ifNotExists) out.append("IF NOT EXISTS ")
    out.append(quoteIdent(v.name))
    if (v.columns.isNotEmpty()) {
        out.append(" (")
        for ((i, col) in v.columns.withIndex()) {
            if (i > 0) out.append(", ")
            out.append(quoteIdent(col))
        }
        out.append(')')
    }
    out.append(" AS ")
    renderSelectTo(v.select, out)
    if (v.checkOption != null) out.append(" WITH ").append(v.checkOption.name)
        .append(" CHECK OPTION")
}

internal fun SqliteRenderer.renderCreateTriggerTo(
    t: Statement.CreateTriggerStmt,
    out: SqlFragment.Builder
) {
    out.append("CREATE ")
    if (t.temporary) out.append("TEMP ")
    out.append("TRIGGER ")
    if (t.ifNotExists) out.append("IF NOT EXISTS ")
    out.append(quoteIdent(t.name)).append(' ').append(t.timing.name.replace('_', ' ')).append(' ')
    when (val ev = t.event) {
        TriggerEvent.Insert -> out.append("INSERT")
        TriggerEvent.Delete -> out.append("DELETE")
        is TriggerEvent.Update -> {
            if (ev.columns.isEmpty()) {
                out.append("UPDATE")
            } else {
                out.append("UPDATE OF ")
                for ((i, col) in ev.columns.withIndex()) {
                    if (i > 0) out.append(", ")
                    out.append(quoteIdent(col))
                }
            }
        }
    }
    out.append(" ON ").append(quoteIdent(t.onTable))
    if (t.forEachRow) out.append(" FOR EACH ROW")
    if (t.whenExpr != null) {
        out.append(" WHEN ")
        renderExprTo(t.whenExpr, RenderEngine.Precedence.OR, out)
    }
    out.append(" BEGIN\n")
    for ((i, body) in t.body.withIndex()) {
        if (i > 0) out.append(";\n")
        renderStatementTo(body, out)
    }
    out.append("\nEND")
}

internal fun SqliteRenderer.renderCreateVirtualTableTo(
    stmt: Statement.CreateVirtualTableStmt,
    out: SqlFragment.Builder,
) {
    out.append("CREATE VIRTUAL TABLE ")
    if (stmt.ifNotExists) out.append("IF NOT EXISTS ")
    out.append(quoteIdent(stmt.name)).append(" USING ").append(stmt.module).append('(')
    out.appendAll(stmt.arguments, ", ", engine = this)
    out.append(')')
}
