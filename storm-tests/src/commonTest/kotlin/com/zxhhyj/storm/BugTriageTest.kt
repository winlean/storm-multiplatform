@file:OptIn(ExperimentalStormApi::class)

@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insertInto
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.crud.upsert
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.driver.deleteDbFile
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import com.zxhhyj.storm.observe.observe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(ExperimentalStormApi::class)
class BugTriageTest : MultiDriverTest() {

    private object TTable : Table("t_triage") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val score = int("score")
    }

    private fun TestDriver.openTriageDb() = openDb(version = 1, onDatabaseCreate = {
        execSQL(TTable createTable IfNotExists)
    })

    @Test
    fun bug4_legacyMetaTableIsIgnored() = runOnEachDriver { driver ->
        val path = "build/storm-legacy-meta.db"
        deleteDbFile(path)
        val conn = driver.openConnection(path)
        conn.executeAsync("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);")
        val stmt = conn.prepareAsync("INSERT INTO meta (key, value) VALUES (?, ?);")
        try {
            stmt.bindText(1, "schema_version")
            stmt.bindText(2, "999")
            stmt.stepAsync()
        } finally {
            stmt.close()
        }
        conn.close()

        val db = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE user_table (id INTEGER PRIMARY KEY);")
            }
        )
        val tables = db.prepare(
            "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name;"
        ).use { s ->
            buildSet { while (s.step()) add(s.getText(0)) }
        }
        assertTrue("storm_meta" in tables, "storm_meta must exist as the canonical store")
        assertTrue("meta" in tables, "legacy `meta` is left untouched �?Storm does not touch it")

        val persisted = db.prepare(
            "SELECT value FROM storm_meta WHERE key = ?;",
            listOf<Any?>("schema_version")
        ).use {
            assertTrue(it.step())
            it.getLong(0)
        }

        assertEquals(
            1L, persisted, "storm_meta.version must NOT inherit the legacy 999; " +
                    "the dropped `meta` migration path must stay dropped"
        )

        db.close()
        deleteDbFile(path)
    }

    @Test
    fun bug8_constructorFailureReleasesConnection() = runOnEachDriver { driver ->
        val path = "build/storm-ctor-fail.db"
        deleteDbFile(path)
        driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL(TTable createTable IfNotExists)
            }
        ).close()

        assertFailsWith<IllegalStateException> {
            driver.openFileDb(
                path,
                version = 3,
                onDatabaseCreate = { error("create must NOT be called �?should hit migration path") }
            )
        }

        val db = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL(TTable createTable IfNotExists)
            }
        )
        val count = db.prepare("SELECT COUNT(*) FROM ${TTable.tableName};").use {
            assertTrue(it.step())
            it.getLong(0)
        }
        assertEquals(0L, count, "table should be empty after fresh open")
        db.close()
        deleteDbFile(path)
    }

    @Test
    fun bug3_observesQueryUsingItsReferencedTables() = runOnEachObservedDatabase(TTable) { db ->
        db.transaction {
            insert(TTable) { this[TTable.name] = "x"; this[TTable.score] = 1 }
        }

        val query = db.form(TTable).selectAll().where { TTable.name eq "x" }
        assertEquals(setOf(TTable.tableName), query.referencedTableNames)
        val rows = withTimeout(1_000) { query.observe().first() }
        assertEquals(listOf("x"), rows.map { it[TTable.name] })
    }

    @Test
    fun bug11a_updateBuilderSetCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.update(TTable)
                .set { this[TTable.name] = "first" }
                .set { this[TTable.score] = 1 }
                .where { TTable.id eq 1L }
                .execute()
            fail("BUG #11(a): second set { ... } call must throw but completed normally")
        } catch (_: IllegalStateException) {

        } catch (t: Throwable) {
            fail("BUG #11(a): wrong exception type ${t::class.simpleName}: ${t.message}")
        } finally {
            db.close()
        }
    }

    @Test
    fun bug11b_upsertBuilderSetCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.upsert(TTable)
                .set { this[TTable.name] = "first" }
                .set { this[TTable.score] = 1 }
                .execute()
            fail("BUG #11(b): second set { ... } call on UpsertBuilder must throw")
        } catch (_: IllegalStateException) {

        } catch (t: Throwable) {
            fail("BUG #11(b): wrong exception type ${t::class.simpleName}: ${t.message}")
        } finally {
            db.close()
        }
    }

    /**
     * Bug #11 (c)——在**同一个** `set { … }` 块里把同一列写两次是允许的（RowBuilder 静默覆盖，
     * 后一次赋值生效）。这固定住选定的契约：只约束外层 builder 上的第二次 `.set { … }` 调用，
     * 不约束块内重复。理由：API 要防的唯一「静默出错」场景是「两个块写同一列」
     * （那会产生 `SET a=1, a=2`）。单块内的覆盖是有意的「最后写入获胜」，而且在调用处已经一目了然。
     *
     * Bug #11 (c) �?same column written twice inside a SINGLE `set { �?}`
     * block is allowed (RowBuilder overwrites silently, last assignment wins).
     * This pins the chosen contract: only the second `.set { �?}` call on the
     * outer builder is enforced, not intra-block duplicates.
     *
     * Rationale: the only silent-wrong scenario the API guards against is
     * the "two blocks, same column" case (which would produce `SET a=1, a=2`).
     * The single-block overwrite is a deliberate last-write-wins and is
     * already obvious at the call site.
     */
    @Test
    fun bug11c_setBlockDuplicateColumnLastWriteWins() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()

        // (i) 同一行内把同一列写两次——保留最后的值。
        // (i) Same column written twice on the same line �?last value survives.
        db.transaction {
            insert(TTable) {
                this[TTable.id] = 100L
                this[TTable.name] = "first"
                this[TTable.name] = "second"
                this[TTable.score] = 1
            }
        }
        val name1 = db.transaction {
            db.form(TTable).selectAll().where { TTable.id eq 100L }.firstOrNull()
        }
        assertTrue(name1 != null, "row should have been inserted")
        assertEquals("second", name1[TTable.name], "last write should win")

        // (ii) 多行覆盖，中间夹着另一列——规则相同。
        // (ii) Multi-line overwrite with another column in between �?same rule.
        db.transaction {
            insert(TTable) {
                this[TTable.id] = 101L
                this[TTable.name] = "early"
                this[TTable.score] = 7
                this[TTable.name] = "final"
            }
        }
        val row2 = db.transaction {
            db.form(TTable).selectAll().where { TTable.id eq 101L }.firstOrNull()
        }
        assertTrue(row2 != null, "row should have been inserted")
        assertEquals("final", row2[TTable.name], "last write should win across multi lines")
        assertEquals(7, row2[TTable.score], "non-overwritten column should still be set")

        db.close()
    }

    /**
     * Bug #11 (d)——`insert { … }` 与 `set { … }` 共用 RowBuilder，因此适用同样的单块覆盖语义。
     * 在 insert 块里把同一列写两次会保留最后的值，不抛异常。
     *
     * Bug #11 (d) �?`insert { �?}` shares RowBuilder with `set { �?}`, so the
     * same single-block overwrite semantics apply. Writing the same column
     * twice in an insert block keeps the last value, no exception.
     */
    @Test
    fun bug11d_insertBlockDuplicateColumnLastWriteWins() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        db.transaction {
            insert(TTable) {
                this[TTable.id] = 200L
                this[TTable.name] = "first"
                this[TTable.name] = "second"
                this[TTable.score] = 2
            }
        }
        val row = db.transaction {
            db.form(TTable).selectAll().where { TTable.id eq 200L }.firstOrNull()
        }
        assertTrue(row != null, "row should have been inserted")
        assertEquals("second", row[TTable.name])
        db.close()
    }

    @Test
    fun bug12a_queryBuilderWhereCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.form(TTable).selectAll()
                .where { TTable.name eq "first" }
                .where { TTable.score eq 1 }
                .toList()
            fail("BUG #12(a): second where { ... } on QueryBuilder must throw")
        } catch (_: IllegalStateException) {

        } finally {
            db.close()
        }
    }

    @Test
    fun bug12b_updateBuilderWhereCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.update(TTable)
                .set { this[TTable.score] = 1 }
                .where { TTable.name eq "x" }
                .where { TTable.id eq 1L }
                .execute()
            fail("BUG #12(b): second where { ... } on UpdateBuilder must throw")
        } catch (_: IllegalStateException) {

        } finally {
            db.close()
        }
    }

    @Test
    fun bug12c_deleteBuilderWhereCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.delete(TTable)
                .where { TTable.name eq "x" }
                .where { TTable.id eq 1L }
                .execute()
            fail("BUG #12(c): second where { ... } on DeleteBuilder must throw")
        } catch (_: IllegalStateException) {

        } finally {
            db.close()
        }
    }

    @Test
    fun bug12d_queryBuilderHavingCalledTwiceThrows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            db.form(TTable).selectAll()
                .having { TTable.score eq 1 }
                .having { TTable.score eq 2 }
            fail("BUG #12(d): second having { ... } on QueryBuilder must throw")
        } catch (_: IllegalStateException) {

        } catch (t: Throwable) {
            fail(
                "BUG #12(d): expected IllegalStateException, got " +
                        "${t::class.simpleName}: ${t.message}"
            )
        } finally {
            db.close()
        }
    }

    /**
     * Bug #10——`UpsertBuilder.executeReturning()` 之前返回 `Long`（lastInsertRowId），
     * 而不是 `List<QueryBuilder.ResultSet>`，与 InsertBuilder、UpdateBuilder、DeleteBuilder 不一致。
     * 这里验证修复之后它确实会去读取 RETURNING 的结果行。
     *
     * Bug #10 �?`UpsertBuilder.executeReturning()` previously returned `Long`
     * (lastInsertRowId) instead of `List<QueryBuilder.ResultSet>`, inconsistent
     * with InsertBuilder, UpdateBuilder and DeleteBuilder.
     *
     * Verifies that after the fix it actually reads RETURNING result rows.
     */
    @Test
    fun returningRequiresAnExplicitReturningExecutionMethod() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()
        try {
            fun insert() = db.insertInto(TTable).values {
                this[TTable.id] = 1L
                this[TTable.name] = "name"
                this[TTable.score] = 2
            }.returning(TTable.id)
            assertFailsWith<IllegalStateException> { insert().execute() }
            assertFailsWith<IllegalStateException> { insert().executeRowCount() }
            assertEquals(0L, db.form(TTable).selectAll().count())
            assertEquals(1L, insert().executeReturningFirst()!![TTable.id])
            assertFailsWith<IllegalStateException> {
                db.update(TTable).set { this[TTable.score] = 99 }.returning(TTable.id).execute()
            }
            assertFailsWith<IllegalStateException> {
                db.delete(TTable).returning(TTable.id).execute()
            }
            assertFailsWith<IllegalStateException> {
                db.upsert(TTable).set {
                    this[TTable.id] = 1L
                    this[TTable.name] = "changed"
                    this[TTable.score] = 99
                }.onConflict(TTable.id).returning(TTable.id).execute()
            }
            assertEquals(2, db.form(TTable).selectAll().first()[TTable.score])
        } finally {
            db.shutdown()
        }
    }

    @Test
    fun bug10_upsertBuilderExecuteReturningReturnsRows() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()

        db.transaction {
            insert(TTable) {
                this[TTable.id] = 1L
                this[TTable.name] = "original"
                this[TTable.score] = 0
            }
        }

        val rows = db.transaction {
            db.upsert(TTable)
                .set {
                    this[TTable.id] = 1L
                    this[TTable.name] = "upserted"
                    this[TTable.score] = 99
                }
                .onConflict(TTable.id)
                .returning(TTable.id, TTable.name, TTable.score)
                .executeReturning()
        }

        assertEquals(1, rows.size, "RETURNING should produce exactly one row")
        val row = rows.first()
        assertEquals(1L, row[TTable.id], "id should match the conflicted row")
        assertEquals("upserted", row[TTable.name], "name should reflect DO UPDATE SET")
        assertEquals(99, row[TTable.score], "score should reflect DO UPDATE SET")

        db.close()
    }

    @Test
    fun bug10_upsertBuilderExecuteReturningFirst() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()

        db.transaction {
            insert(TTable) {
                this[TTable.id] = 1L
                this[TTable.name] = "original"
                this[TTable.score] = 0
            }
        }

        val row = db.transaction {
            db.upsert(TTable)
                .set {
                    this[TTable.id] = 1L
                    this[TTable.name] = "upserted"
                    this[TTable.score] = 55
                }
                .onConflict(TTable.id)
                .returning(TTable.id, TTable.name)
                .executeReturningFirst()
        }

        assertTrue(row != null, "executeReturningFirst() should return a row")
        assertEquals(1L, row[TTable.id])
        assertEquals("upserted", row[TTable.name])

        db.close()
    }

    @Test
    fun bug10_upsertBuilderExecuteReturningEmptyWhenNoReturningClause() =
        runOnEachDriver { driver ->
            val db = driver.openTriageDb()

            db.transaction {
                insert(TTable) {
                    this[TTable.id] = 1L
                    this[TTable.name] = "original"
                    this[TTable.score] = 0
                }
            }

            val rows = db.transaction {
                db.upsert(TTable)
                    .set {
                        this[TTable.id] = 1L
                        this[TTable.name] = "upserted"
                        this[TTable.score] = 10
                    }
                    .onConflict(TTable.id)
                    .executeReturning()
            }

            assertTrue(rows.isEmpty(), "executeReturning() without .returning() should be empty")

            db.close()
        }

    @Test
    fun bug10_upsertBuilderExecuteReturningInsertBranch() = runOnEachDriver { driver ->
        val db = driver.openTriageDb()

        val rows = db.transaction {
            db.upsert(TTable)
                .set {
                    this[TTable.id] = 99L
                    this[TTable.name] = "new-row"
                    this[TTable.score] = 77
                }
                .onConflict(TTable.id)
                .returning(TTable.id, TTable.name, TTable.score)
                .executeReturning()
        }

        assertEquals(1, rows.size, "INSERT branch should also produce RETURNING rows")
        val row = rows.first()
        assertEquals(99L, row[TTable.id])
        assertEquals("new-row", row[TTable.name])
        assertEquals(77, row[TTable.score])

        db.close()
    }

    /**
     * Bug #14——`readSchemaVersion()` 之前用 `getLong(0).toInt()`，会把任何超过 `Int.MAX_VALUE`
     * 的值静默截断。外部脚本写入被污染的 `storm_meta.schema_version` 会因此得到一个毫无意义的
     * Int（例如 5_000_000_000L → 705_032_704），`doInitialize()` 就会按错误的目标版本执行迁移。
     * 这里验证新的范围检查会拒绝打开存储的 schema_version 装不进 Int 的数据库，
     * 并指引用户定位到具体的损坏行。
     *
     * Bug #14 �?`readSchemaVersion()` previously used `getLong(0).toInt()`,
     * which silently truncated any value above `Int.MAX_VALUE`. A poisoned
     * `storm_meta.schema_version` written by an external script would thus
     * get a meaningless Int (e.g. 5_000_000_000L �?705_032_704) and
     * `doInitialize()` would migrate against the wrong target version.
     *
     * Verifies that the new range check refuses to open a database whose
     * stored schema_version does not fit in an Int, and points the user
     * at the exact corrupt row.
     */
    @Test
    fun bug14_readSchemaVersionRejectsOverflow() = runOnEachDriver { driver ->
        val path = "build/storm-version-overflow.db"
        deleteDbFile(path)

        // 首次打开：建立一个 version=1 的正常数据库。
        // First open: establish a normal database with version=1.
        driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL(TTable createTable IfNotExists)
            }
        ).close()

        // 用超出 Int 范围的值污染 storm_meta。
        // Corrupt storm_meta with a value that does NOT fit in Int.
        val conn = driver.openConnection(path)
        val stmt = conn.prepareAsync(
            "UPDATE storm_meta SET value = ? WHERE key = ?;"
        )
        try {
            stmt.bindLong(1, 5_000_000_000L)
            stmt.bindText(2, "schema_version")
            stmt.stepAsync()
        } finally {
            stmt.close()
        }
        conn.close()

        // 重新打开——readSchemaVersion 会在 doInitialize() 中被调用，必须抛出异常。
        // Reopen �?readSchemaVersion is called from doInitialize() and must throw.
        val ex = assertFailsWith<IllegalStateException> {
            driver.openFileDb(path, version = 2, onDatabaseCreate = {
                error("create must NOT be called when version is poisoned")
            })
        }
        assertTrue(
            "5000000000" in ex.message!!,
            "error message must echo the actual stored value to help diagnosis, " +
                    "got: ${ex.message}",
        )
        assertTrue(
            "Int" in ex.message!!,
            "error message must mention the Int range constraint, " +
                    "got: ${ex.message}",
        )
        deleteDbFile(path)
    }

    /**
     * Bug #14——负值同样非法（按 SQLite `PRAGMA user_version` 的约定，schema_version 非负），
     * 修复也必须拦住它们。没有这项检查时，负的原始值经 `toInt()` 会回绕成正数，
     * 并静默破坏迁移路由。
     *
     * Bug #14 �?negative values are equally invalid (schema_version is
     * non-negative by SQLite `PRAGMA user_version` convention), and the
     * fix must catch them too. Without the check, a negative raw value
     * would `toInt()` wrap into a positive int and silently corrupt
     * migration routing.
     */
    @Test
    fun bug14_readSchemaVersionRejectsNegative() = runOnEachDriver { driver ->
        val path = "build/storm-version-negative.db"
        deleteDbFile(path)

        driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL(TTable createTable IfNotExists)
            }
        ).close()

        val conn = driver.openConnection(path)
        val stmt = conn.prepareAsync(
            "UPDATE storm_meta SET value = ? WHERE key = ?;"
        )
        try {
            stmt.bindLong(1, -1L)
            stmt.bindText(2, "schema_version")
            stmt.stepAsync()
        } finally {
            stmt.close()
        }
        conn.close()

        val ex = assertFailsWith<IllegalStateException> {
            driver.openFileDb(path, version = 2, onDatabaseCreate = {
                error("create must NOT be called when version is poisoned")
            })
        }
        assertTrue(
            "-1" in ex.message!!,
            "error message must echo the actual stored value, got: ${ex.message}",
        )
        deleteDbFile(path)
    }

    /**
     * Bug #14——边界：恰好等于 `Int.MAX_VALUE.toLong()` 的值必须被接受
     * （修复不得过度拒绝）。这用于防止上界比较出现差一错误。
     *
     * Bug #14 �?boundary: a value of exactly `Int.MAX_VALUE.toLong()` must
     * be accepted (the fix must not over-reject). This guards against
     * off-by-one errors in the upper bound comparison.
     */
    @Test
    fun bug14_readSchemaVersionAcceptsIntMaxValue() = runOnEachDriver { driver ->
        val path = "build/storm-version-intmax.db"
        deleteDbFile(path)

        // 把一个全新的库初始化为 Int.MAX_VALUE。
        // Seed a brand-new db at Int.MAX_VALUE.
        driver.openFileDb(
            path,
            onDatabaseCreate = {
                execSQL(TTable createTable IfNotExists)
            }
        ).close()

        // 重新打开——应当是空操作的迁移。
        // Reopen �?should be a no-op migration.
        val db = driver.openFileDb(
            path,
            onDatabaseCreate = { error("create must NOT be called �?version is unchanged") }
        )
        db.close()
        deleteDbFile(path)
    }
}
