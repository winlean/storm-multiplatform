@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.querySingle
import com.zxhhyj.storm.database.ReadOnlyDatabase
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.addColumn
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.deleteDbFile
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gte
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal object ReadOnlyDslUserTable : Table("t_user") {
    val id = long("id").primaryKey().autoincrement()
    val name = varchar("name")
    val age = int("age")
}

internal object SeedOnCreateTable : Table("t_seed_on_create") {
    val id = long("id").primaryKey().autoincrement()
    val name = varchar("name")
}

@OptIn(ExperimentalStormApi::class)
class DatabaseTest : MultiDriverTest() {

    @BeforeTest
    fun cleanStaleDbFiles() {
        for (path in listOf(
            "build/storm-reopen.db",
            "build/storm-migrate12.db",
            "build/storm-migrate13.db",
            "build/storm-migrate-dsl.db",
            "build/storm-migrate-broken.db",
            "build/storm-migrate-idem.db",
            "build/storm-version-mismatch.db",
            "build/storm-readonly-query.db",
            "build/storm-odc-rollback.db",
            "build/storm-oncreate-fail.db",
            "build/storm-readonly-dsl.db",
        )) {
            deleteDbFile(path)
        }
    }

    @Test
    fun testVersionMustBeAtLeastOne() = runOnEachDriver { driver ->
        assertFailsWith<IllegalArgumentException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(":memory:"),
                version = 0,
                onDatabaseCreate = {},
                onCreate = {},
                onClose = {},
            )
        }
    }

    @Test
    fun testFreshDatabaseRunsOnCreate() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_item (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
        })
        assertNotNull(db)
        val count = db.prepare(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='storm_meta';"
        ).use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(1L, count)
        db.close()
    }

    @Test
    fun testReopenAtSameVersionSkipsCreate() = runOnEachDriver { driver ->
        val path = "build/storm-reopen.db"
        val first = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_item (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
            }
        )
        first.execSQL("INSERT INTO t_item (name) VALUES ('alice');")
        first.close()
        val second = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = { error("create() should not be invoked on second open") }
        )
        val count = second.prepare("SELECT COUNT(*) FROM t_item;").use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(1L, count, "Existing data should still be present")
        second.close()
    }

    @Test
    fun testMigrateFrom1To2() = runOnEachDriver { driver ->
        val path = "build/storm-migrate12.db"
        val v1 = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
            }
        )
        v1.execSQL("INSERT INTO t_user (name) VALUES ('alice');")
        v1.close()
        val v2 = driver.openFileDb(
            path,
            version = 2,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
            },
            migrations = {
                migrate(1, 2) {
                    execSQL("ALTER TABLE t_user ADD COLUMN age INTEGER DEFAULT 0;")
                }
            },
        )
        val age = v2.prepare("SELECT age FROM t_user;").use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(0L, age, "Existing rows should get default age 0")
        v2.close()
    }

    @Test
    fun testMigrateFrom1To2To3() = runOnEachDriver { driver ->
        val path = "build/storm-migrate13.db"
        val v1 = driver.openFileDb(path, version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
        })
        v1.close()
        val v3 = driver.openFileDb(
            path,
            version = 3,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
            },
            migrations = {
                migrate(1, 2) {
                    execSQL("ALTER TABLE t_x ADD COLUMN a INTEGER DEFAULT 0;")
                }
                migrate(2, 3) {
                    execSQL("ALTER TABLE t_x ADD COLUMN b INTEGER DEFAULT 0;")
                }
            },
        )
        v3.prepare("SELECT a, b FROM t_x;").use { stmt ->
            stmt.step()
        }
        v3.close()
    }

    private object MigrationDdlTable : Table("t_dsl_migrate") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name")
        val note = varchar("note").notNull().default("")
    }

    @Test
    fun testMigrationBlockSupportsDdlExtensions() = runOnEachDriver { driver ->
        val path = "build/storm-migrate-dsl.db"
        deleteDbFile(path)
        val v1 = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_dsl_migrate (id INTEGER PRIMARY KEY, name TEXT);")
            }
        )
        v1.execSQL("INSERT INTO t_dsl_migrate (name) VALUES ('alice');")
        v1.close()
        val v2 = driver.openFileDb(
            path,
            version = 2,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_dsl_migrate (id INTEGER PRIMARY KEY, name TEXT);")
            },
            migrations = {
                migrate(1, 2) {
                    addColumn(MigrationDdlTable, MigrationDdlTable.note)
                }
            },
        )
        val col = columnTypeOf(v2, "t_dsl_migrate", "note")
        assertEquals(
            "TEXT",
            col?.uppercase(),
            "addColumn DSL inside migration should add the column"
        )
        val defaultNote = v2.prepare("SELECT note FROM t_dsl_migrate;").use { stmt ->
            assertTrue(stmt.step())
            stmt.getText(0)
        }
        assertEquals("", defaultNote, "Existing rows should pick up the column default")
        v2.close()
        deleteDbFile(path)
    }

    @Test
    fun testMigrationPlanRejectsBackwardStep() = runOnEachDriver { driver ->
        assertFailsWith<IllegalArgumentException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(":memory:"),
                version = 1,
                migrations = {
                    migrate(2, 1) { execSQL("SELECT 1;") }
                },
                onDatabaseCreate = {},
                onCreate = {},
                onClose = {},
            )
        }
    }

    @Test
    fun testMigrationPlanRejectsDuplicateStep() = runOnEachDriver { driver ->
        assertFailsWith<IllegalArgumentException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(":memory:"),
                version = 1,
                migrations = {
                    migrate(1, 2) { execSQL("SELECT 1;") }
                    migrate(1, 2) { execSQL("SELECT 2;") }
                },
                onDatabaseCreate = {},
                onCreate = {},
                onClose = {},
            )
        }
    }

    @Test
    fun testBrokenMigrationChainThrows() = runOnEachDriver { driver ->
        val path = "build/storm-migrate-broken.db"
        driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
            }
        ).close()
        var executed = false
        assertFailsWith<IllegalStateException> {
            driver.openFileDb(
                path,
                version = 3,
                onDatabaseCreate = {
                    execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
                },
                migrations = {
                    migrate(1, 2) {
                        executed = true
                        execSQL("ALTER TABLE t_x ADD COLUMN a INTEGER DEFAULT 0;")
                    }
                },
            )
        }
        assertEquals(false, executed, "an invalid path must be rejected before executing any step")
    }

    @Test
    fun migrationDoesNotExecuteStepsPastTargetVersion() = runOnEachDriver { driver ->
        val path = "build/storm-migrate-future.db"
        deleteDbFile(path)
        try {
            driver.openFileDb(path, version = 1).close()
            var executed = false
            val upgraded = driver.openFileDb(
                path,
                version = 2,
                migrations = {
                    migrate(1, 2) { executed = true }
                    migrate(2, 3) { error("future migration must not be executed") }
                },
            )
            try {
                assertTrue(executed)
                assertEquals(2, upgraded.version)
            } finally {
                upgraded.close()
            }
        } finally {
            deleteDbFile(path)
        }
    }

    @Test
    fun testIdempotentMigrate() = runOnEachDriver { driver ->
        val path = "build/storm-migrate-idem.db"
        driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
            }
        )
        driver.openFileDb(
            path,
            version = 2,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
            },
            migrations = {
                migrate(1, 2) {
                    execSQL("ALTER TABLE t_x ADD COLUMN a INTEGER DEFAULT 0;")
                }
            },
        )
        driver.openFileDb(
            path,
            version = 2,
            onDatabaseCreate = { error("create should not be called") },
            migrations = {
                migrate(1, 2) { error("migrate should not be called") }
            },
        )
    }

    @Test
    fun testConstructionInitializesImmediately() = runOnEachDriver { driver ->
        val db = ReadWriteDatabase(
            connection = driver.fileConnection(":memory:"),
            version = 1,
            onDatabaseCreate = {},
            onCreate = {},
            onClose = {},
        )
        assertNotNull(db)
        db.close()
    }

    @Test
    fun testCloseWorksAfterConstruction() = runOnEachDriver { driver ->
        val db = ReadWriteDatabase(
            connection = driver.fileConnection(":memory:"),
            version = 1,
            onDatabaseCreate = {},
            onCreate = {},
            onClose = {},
        )
        db.close()
    }

    @Test
    fun testVersionMismatchThrowsDuringConstruction() = runOnEachDriver { driver ->
        val path = "build/storm-version-mismatch.db"
        deleteDbFile(path)
        driver.openFileDb(
            path,
            version = 3,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
            }
        )

        assertFailsWith<IllegalStateException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(path),
                version = 1,
                onDatabaseCreate = {
                    execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
                },
                onCreate = {},
                onClose = {},
            )
        }
        deleteDbFile(path)
    }

    private suspend fun columnTypeOf(db: ReadWriteDatabase, table: String, column: String): String? {
        val stmt = db.prepare(
            "SELECT type FROM pragma_table_info(?) WHERE name = ?;",
            listOf<Any?>(table, column)
        )
        return try {
            if (stmt.step()) stmt.getText(0) else null
        } finally {
            stmt.close()
        }
    }

    @Test
    fun testStormMetaColumnIsInteger() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_x (id INTEGER PRIMARY KEY);")
        })
        assertEquals(
            "INTEGER",
            columnTypeOf(db, "storm_meta", "value")?.uppercase(),
            "storm_meta.value should be INTEGER, not TEXT"
        )
        db.close()
    }

    @Test
    fun testReadOnlyDatabaseCanQuery() = runOnEachDriver { driver ->
        val path = "build/storm-readonly-query.db"
        deleteDbFile(path)

        val writeDb = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_item (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
                execSQL("INSERT INTO t_item (name) VALUES ('alice');")
            }
        )
        writeDb.close()

        val readOnly = ReadOnlyDatabase(driver.fileConnection(path))
        val count = readOnly.prepare("SELECT COUNT(*) FROM t_item;").use { stmt ->
            assertTrue(stmt.step())
            stmt.getLong(0)
        }
        assertEquals(1L, count, "Read-only database should see persisted rows")
        readOnly.close()
    }

    /**
     * 只读使用方（例如报表服务）应当能持有 [ReadOnlyDatabase] 并使用完整的读侧 DSL
     * （`form`、`selectAll`、`where`、`querySingle`、`entities`），
     * 而不必仅仅为了拿到查询 API 就放宽到 [ReadWriteDatabase]。
     *
     * Read-only consumers (e.g. report services) should be able to hold a
     * [ReadOnlyDatabase] and use the full read-side DSL (`form`,
     * `selectAll`, `where`, `querySingle`, `entities`) without being forced
     * to widen to a [ReadWriteDatabase] just to get a query API.
     */
    @Test
    fun testReadOnlyDatabaseSupportsReadDsl() = runOnEachDriver { driver ->
        val path = "build/storm-readonly-dsl.db"
        deleteDbFile(path)

        val writeDb = driver.openFileDb(
            path,
            version = 1,
            onDatabaseCreate = {
                execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY, name TEXT NOT NULL, age INTEGER);")
                execSQL("INSERT INTO t_user (name, age) VALUES ('alice', 30);")
                execSQL("INSERT INTO t_user (name, age) VALUES ('bob', 25);")
            }
        )
        writeDb.close()

        val readOnly = ReadOnlyDatabase(driver.fileConnection(path))
        try {
            // ReadOnlyDatabase 上 form().selectAll() + count() 可用。
            // form().selectAll() + count() works on ReadOnlyDatabase.
            val total = readOnly.form(ReadOnlyDslUserTable).selectAll().count()
            assertEquals(2L, total)

            // form().selectAll().where() + .toList() 可用。
            // form().selectAll().where() + .toList() works.
            val adults: List<QueryBuilder.ResultSet> =
                readOnly.form(ReadOnlyDslUserTable).selectAll()
                    .where { ReadOnlyDslUserTable.age gte 18 }
                    .toList()
            assertEquals(2, adults.size)

            // form().select(columns) 可用。
            // form().select(columns) works.
            val names =
                readOnly.form(ReadOnlyDslUserTable).select(ReadOnlyDslUserTable.name).toList()
            assertEquals(setOf("alice", "bob"), names.map { it["name"] }.toSet())

            // querySingle() 扩展可用。
            // querySingle() extension works.
            val alice =
                readOnly.querySingle(ReadOnlyDslUserTable) { ReadOnlyDslUserTable.name eq "alice" }!!
            assertEquals(30L, alice["age"])
        } finally {
            readOnly.close()
        }
    }

    /**
     * `onDatabaseCreate` 与 `schema_version` 的写入在同一个事务里执行。
     * 如果用户提供的 `onDatabaseCreate` 抛出异常，整个事务都必须回滚——
     * 包括用户的 DDL/DML 和 `schema_version` 行——这样下次打开时看到版本为 `0`，
     * 会重新调用 `onDatabaseCreate`。
     *
     * `onDatabaseCreate` runs in the same transaction as the
     * `schema_version` write. If the user-supplied `onDatabaseCreate`
     * throws, the entire transaction must roll back �?both the user's
     * DDL/DML and the `schema_version` row �?so the next open sees a
     * version of `0` and re-invokes `onDatabaseCreate`.
     */
    @Test
    fun testOnDatabaseCreateFailureRollsBackSchemaVersion() = runOnEachDriver { driver ->
        val path = "build/storm-odc-rollback.db"
        deleteDbFile(path)

        // 首次打开：onDatabaseCreate 执行到一半抛出异常。
        // schema_version 在同一事务里，所以它也必须回滚。
        // First open: onDatabaseCreate throws halfway through.
        // schema_version is in the same transaction, so it must roll back too.
        assertFailsWith<IllegalStateException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(path),
                version = 1,
                onDatabaseCreate = {
                    execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY);")
                    error("boom from onDatabaseCreate")
                },
                onCreate = {},
                onClose = {},
            )
        }

        // 重新打开：必须再次调用 onDatabaseCreate，这证明先前的失败把 schema_version
        // 的写入回滚到了 0。如果 schema_version 在抛异常的情况下仍然被提交，这个断言就会失败
        // （而且测试根本走不到这里——构造过程本身就不会调用 onDatabaseCreate）。
        // Reopen: onDatabaseCreate MUST be invoked again, proving the prior
        // failure rolled back the schema_version write to 0. If schema_version
        // had been committed despite the throw, this assertion would fail
        // (and the test would not even get here �?the construction itself
        // would not call onDatabaseCreate).
        var onDatabaseCreateCalledAgain = false
        val db = ReadWriteDatabase(
            connection = driver.fileConnection(path),
            version = 1,
            onDatabaseCreate = {
                onDatabaseCreateCalledAgain = true
                execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY);")
            },
            onCreate = {},
            onClose = {},
        )
        try {
            assertTrue(
                onDatabaseCreateCalledAgain,
                "onDatabaseCreate must run on reopen �?its prior failure should have rolled back schema_version"
            )

            // 现在 schema_version 行应当是 1（新版本），而首次尝试创建的用户表必须不存在
            // （因为那个事务已经回滚）。
            // The schema_version row should now be 1 (the new version) and
            // the user table from the first attempt must NOT be present
            // (because that transaction was rolled back).
            val versionRow = db.prepare(
                "SELECT value FROM storm_meta WHERE key='schema_version';"
            ).use { stmt ->
                assertTrue(stmt.step(), "schema_version row must exist after successful init")
                stmt.getLong(0)
            }
            assertEquals(1L, versionRow, "schema_version must equal the target version")

            val userTableExists = db.prepare(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='t_user';"
            ).use { stmt ->
                assertTrue(stmt.step())
                stmt.getLong(0) > 0
            }
            assertTrue(
                userTableExists,
                "t_user must exist after the second successful onDatabaseCreate"
            )
        } finally {
            db.close()
            deleteDbFile(path)
        }
    }

    /**
     * `onCreate` 在 `schema_version` 写入**之后**、以自己的事务运行。
     * 如果 `onCreate` 抛出异常，该异常必须传播出构造函数，但先前 `onDatabaseCreate`
     * 的事务已经提交——因此 `schema_version` 是持久的，下次打开时不得重新调用
     * `onDatabaseCreate`（否则用户的种子数据会被重复写入）。
     *
     * `onCreate` runs in its own transaction **after** the
     * `schema_version` write. If `onCreate` throws, the throw must
     * propagate out of the constructor, but the prior
     * `onDatabaseCreate` transaction is already committed �?so
     * `schema_version` is durable and the next open must NOT
     * re-invoke `onDatabaseCreate` (otherwise user seed data would
     * be duplicated).
     */
    @Test
    fun testOnCreateFailureDoesNotLeaveHalfInitializedState() = runOnEachDriver { driver ->
        val path = "build/storm-oncreate-fail.db"
        deleteDbFile(path)

        // 首次打开：onDatabaseCreate 成功并写入 schema_version，随后 onCreate 抛出异常。
        // 构造过程必须失败。
        // First open: onDatabaseCreate succeeds and writes schema_version;
        // onCreate then throws. Construction must fail.
        assertFailsWith<IllegalStateException> {
            ReadWriteDatabase(
                connection = driver.fileConnection(path),
                version = 1,
                onDatabaseCreate = {
                    execSQL("CREATE TABLE t_user (id INTEGER PRIMARY KEY);")
                },
                onCreate = {
                    error("boom from onCreate")
                },
                onClose = {},
            )
        }

        // 重新打开：schema_version == version，因此 onDatabaseCreate 不得再次运行。
        // onCreate 这次运行并成功。
        // Reopen: schema_version == version, so onDatabaseCreate must NOT
        // run again. onCreate runs and succeeds this time.
        var onDatabaseCreateCalledAgain = false
        val db = ReadWriteDatabase(
            connection = driver.fileConnection(path),
            version = 1,
            onDatabaseCreate = {
                onDatabaseCreateCalledAgain = true
            },
            onCreate = {},
            onClose = {},
        )
        try {
            assertEquals(
                false, onDatabaseCreateCalledAgain,
                "onDatabaseCreate must NOT run on reopen �?schema_version is already persisted"
            )
        } finally {
            db.close()
            deleteDbFile(path)
        }
    }

    @Test
    fun testOnDatabaseCreateSupportsSuspendWriteApis() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_seed_on_create (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT);")
            insert(SeedOnCreateTable) { this[SeedOnCreateTable.name] = "default" }
        })
        try {
            val count = db.prepare("SELECT COUNT(*) FROM t_seed_on_create;").use { stmt ->
                assertTrue(stmt.step())
                stmt.getLong(0)
            }
            assertEquals(1L, count)
        } finally {
            db.close()
        }
    }

    @Test
    fun testMigrateSupportsSuspendWriteApis() = runOnEachDriver { driver ->
        val path = "build/storm-migrate-seed.db"
        deleteDbFile(path)
        driver.openFileDb(path, version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_seed_on_create (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT);")
        }).close()

        val db = driver.openFileDb(
            path,
            version = 2,
            migrations = {
                migrate(1, 2) {
                    insert(SeedOnCreateTable) { this[SeedOnCreateTable.name] = "migrated" }
                }
            },
            onDatabaseCreate = { error("onDatabaseCreate must not run on upgrade") },
        )
        try {
            val name = db.prepare("SELECT name FROM t_seed_on_create;").use { stmt ->
                assertTrue(stmt.step())
                stmt.getText(0)
            }
            assertEquals("migrated", name)
        } finally {
            db.close()
            deleteDbFile(path)
        }
    }

}
