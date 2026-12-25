package com.zxhhyj.storm.sql

/** Storm 针对 SQLite 的参考 [Dialect]。 Storm's reference [Dialect] for SQLite. */
public object SqliteDialect : Dialect {

    override val name: String = "sqlite"

    override fun allowsForwardCteReferences(recursive: Boolean): Boolean = true
    override val cteNamesAreCaseSensitive: Boolean = false

    /**
     * SQLite 写入时锁住整个数据库，也没有 `FOR UPDATE`；它用标准的 `ON CONFLICT` 解决冲突，
     * 而不是 MySQL 的语法。
     *
     * SQLite locks the whole database on write and has no `FOR UPDATE`; it resolves
     * conflicts with the standard `ON CONFLICT`, never MySQL's syntax.
     */
    override fun supports(feature: SqlFeature): Boolean =
        feature != SqlFeature.SelectForUpdate && feature != SqlFeature.UpsertOnDuplicateKey &&
                feature != SqlFeature.DropIndexRequiresTable

    override fun matchesColumnType(type: DataType, actualType: String): Boolean =
        affinity(columnType(type)) == affinity(actualType)

    private fun affinity(declaredType: String): String {
        val upper = declaredType.trim().uppercase()
        return when {
            "INT" in upper -> "INTEGER"
            "CHAR" in upper || "CLOB" in upper || "TEXT" in upper -> "TEXT"
            "BLOB" in upper || upper.isEmpty() -> "BLOB"
            "REAL" in upper || "FLOA" in upper || "DOUB" in upper -> "REAL"
            else -> "NUMERIC"
        }
    }
}
