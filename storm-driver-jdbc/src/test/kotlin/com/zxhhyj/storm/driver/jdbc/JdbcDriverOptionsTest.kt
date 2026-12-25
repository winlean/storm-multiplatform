package com.zxhhyj.storm.driver.jdbc

import com.zxhhyj.storm.database.TransactionIsolation
import com.zxhhyj.storm.database.TransactionOptions
import com.zxhhyj.storm.driver.InsertResult
import com.zxhhyj.storm.error.LockTimeout
import com.zxhhyj.storm.error.TransactionCommittedException
import com.zxhhyj.storm.error.UniqueConstraintViolation
import com.zxhhyj.storm.sql.Dialect
import com.zxhhyj.storm.sql.MigrationSessionLock
import com.zxhhyj.storm.sql.SqliteDialect
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.Savepoint
import java.sql.Statement
import javax.sql.DataSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.sqlite.SQLiteDataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JdbcDriverOptionsTest {
    @Test
    fun serverOptionsAreAppliedBeforeStatementsAndRestoredOnReturn() = runBlocking {
        for ((name, initialAutoCommit) in listOf("postgresql" to true, "mysql" to false)) {
            val source = RecordingDataSource(initialAutoCommit)
            val driver = JdbcDriver(source, dialect(name))
            val options = TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE, readOnly = true)
            driver.transaction(options) {
                assertEquals(Connection.TRANSACTION_SERIALIZABLE, source.isolation)
                assertFalse(source.autocommit)
                driver.execute("body")
            }
            val readOnly = if (name == "postgresql") "SET TRANSACTION READ ONLY" else "START TRANSACTION READ ONLY"
            val expected = buildList {
                add("borrow")
                if (!initialAutoCommit) add("autocommit:true")
                addAll(listOf("isolation:8", "autocommit:false", "execute:$readOnly", "execute:body", "commit", "autocommit:true", "isolation:2"))
                if (!initialAutoCommit) add("autocommit:false")
                add("close")
            }
            assertEquals(expected, source.events)
            assertEquals(initialAutoCommit, source.autocommit)
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, source.isolation)
            source.events.clear()
            driver.transaction { driver.execute("default") }
            assertTrue(source.events.none { it.startsWith("isolation:") || it.contains("READ ONLY") })
            driver.close()
        }
    }

    @Test
    fun failedSqliteForeignKeySetupRestoresAndReturnsTheLeaseBeforeUserSql() = runBlocking {
        val source = RecordingDataSource(initialAutoCommit = false)
        val failure = IllegalStateException("foreign key setup failed")
        source.onQuery = { throw failure }
        val driver = JdbcDriver(source, SqliteDialect)
        try {
            val actual = assertFailsWith<IllegalStateException> { driver.execute("user statement") }
            assertTrue(actual.contains(failure))
            assertEquals(listOf("borrow", "autocommit:true", "execute:PRAGMA foreign_keys = ON", "query:PRAGMA foreign_keys", "autocommit:false", "close"), source.events)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun unsupportedExplicitOptionsAreRejectedBeforeBorrowing() = runBlocking {
        val source = RecordingDataSource()
        val driver = JdbcDriver(source, SqliteDialect)
        assertFailsWith<IllegalArgumentException> {
            driver.transaction(TransactionOptions(readOnly = true)) { error("not allowed") }
        }
        assertFailsWith<IllegalArgumentException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) { error("not allowed") }
        }
        assertTrue(source.events.isEmpty())
    }

    @Test
    fun queryTimeoutAppliesToExecuteReturningAndFetch() = runBlocking {
        val source = RecordingDataSource()
        val driver = JdbcDriver(source, dialect("mysql"), queryTimeoutSeconds = 3, fetchSize = 25)
        driver.execute("update")
        assertEquals(InsertResult(1L, 123L), driver.executeInsert("insert"))
        assertEquals(5L, driver.fetch("select").first().value(0))
        assertEquals(listOf("timeout:update:3", "timeout:insert:3", "timeout:select:3"), source.events.filter { it.startsWith("timeout:") })
        assertEquals(listOf("fetchSize:select:25"), source.events.filter { it.startsWith("fetchSize:") })
        assertFailsWith<IllegalArgumentException> { JdbcDriver(source, dialect("mysql"), queryTimeoutSeconds = -1) }
        assertFailsWith<IllegalArgumentException> { JdbcDriver(source, dialect("mysql"), fetchSize = -1) }
        Unit
    }

    @Test
    fun nativeInsertDistinguishesZeroAndMissingKeysAndSkipsKeysWhenNoRowsChanged() = runBlocking {
        val source = RecordingDataSource()
        val driver = JdbcDriver(source, dialect("mysql"))
        try {
            source.generatedId = null
            assertEquals(InsertResult(1L, null), driver.executeInsert("SQL NULL key"))
            source.generatedId = 0L
            assertEquals(InsertResult(1L, 0L), driver.executeInsert("zero key"))
            source.hasGeneratedKeyRow = false
            assertEquals(InsertResult(1L, null), driver.executeInsert("empty key result"))
            source.hasGeneratedKeyRow = true
            source.generatedId = 99L
            source.insertCount = 2
            assertEquals(InsertResult(2L, null), driver.executeInsert("two affected rows"))
            source.insertCount = 0
            assertEquals(InsertResult(0L, null), driver.executeInsert("ignored"))
            assertEquals(listOf("keys:SQL NULL key", "keys:zero key", "keys:empty key result"), source.events.filter { it.startsWith("keys:") })
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun unsupportedGeneratedKeysNeverPreventOrReplayTheInsert() = runBlocking {
        val source = RecordingDataSource()
        val driver = JdbcDriver(source, dialect("postgresql"))
        try {
            source.supportsGeneratedKeys = false
            assertEquals(InsertResult(1L, null), driver.executeInsert("plain"))
            assertEquals(listOf("borrow", "execute:plain", "close"), source.events)

            source.events.clear()
            source.supportsGeneratedKeys = true
            source.prepareKeysFailure = SQLFeatureNotSupportedException("no key flag")
            assertEquals(InsertResult(1L, null), driver.executeInsert("prepare fallback"))
            assertEquals(listOf("borrow", "prepare-keys:prepare fallback", "execute:prepare fallback", "close"), source.events)

            source.events.clear()
            source.prepareKeysFailure = null
            source.readKeysFailure = SQLFeatureNotSupportedException("no key cursor")
            driver.transaction {
                assertEquals(InsertResult(1L, null), driver.executeInsert("no cursor"))
                driver.execute("after insert")
            }
            assertEquals(listOf("borrow", "autocommit:false", "prepare-keys:no cursor", "execute:no cursor", "keys:no cursor", "execute:after insert", "commit", "autocommit:true", "close"), source.events)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun errorsReadingGeneratedKeysAreStillClassifiedAndInvalidateThePostgresFrame() = runBlocking {
        val keyFailure = SQLException("lost key cursor", "55P03")
        val source = RecordingDataSource().apply { readKeysFailure = keyFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        try {
            val failure = assertFailsWith<IllegalStateException> {
                driver.transaction {
                    val lock = assertFailsWith<LockTimeout> { driver.executeInsert("write") }
                    assertTrue(lock.contains(keyFailure))
                }
            }
            assertTrue(failure.contains(keyFailure))
            assertEquals(listOf("borrow", "autocommit:false", "prepare-keys:write", "execute:write", "keys:write", "rollback", "autocommit:true", "close"), source.events)
        } finally {
            driver.closeAsync()
        }
    }

    @Test
    fun partiallyAppliedIsolationIsRestoredWhenSetupFails() = runBlocking {
        val source = RecordingDataSource()
        val bodyFailure = IllegalStateException("setup failure")
        source.onIsolation = { level -> if (level == Connection.TRANSACTION_SERIALIZABLE) throw bodyFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val failure = assertFailsWith<IllegalStateException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) { error("not reached") }
        }
        assertTrue(failure.contains(bodyFailure))
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, source.isolation)
        assertEquals(listOf("borrow", "isolation:8", "isolation:2", "close"), source.events)
    }

    @Test
    fun failedServerReadOnlySetupRollsBackAndRestoresConnection() = runBlocking {
        val source = RecordingDataSource()
        val setupFailure = IllegalStateException("read only setup failure")
        source.onExecute = { sql -> if (sql == "SET TRANSACTION READ ONLY") throw setupFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val actual = assertFailsWith<IllegalStateException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE, readOnly = true)) {
                error("not reached")
            }
        }
        assertTrue(actual.contains(setupFailure))
        assertEquals(listOf("borrow", "isolation:8", "autocommit:false", "execute:SET TRANSACTION READ ONLY", "rollback", "autocommit:true", "isolation:2", "close"), source.events)
    }

    @Test
    fun failedSettingResetDiscardsConnectionAndPreservesBodyError() = runBlocking {
        val source = RecordingDataSource()
        val resetFailure = IllegalStateException("reset failure")
        source.onIsolation = { level -> if (level == Connection.TRANSACTION_READ_COMMITTED) throw resetFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val bodyFailure = IllegalArgumentException("body failure")
        val failure = assertFailsWith<IllegalArgumentException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) { throw bodyFailure }
        }
        assertTrue(failure.contains(bodyFailure))
        assertTrue(failure.contains(resetFailure))
        assertEquals(listOf("borrow", "isolation:8", "autocommit:false", "rollback", "autocommit:true", "isolation:2", "abort", "close"), source.events)
    }

    @Test
    fun migrationLockOutlivesCommitOrRollbackAndUsesTheSameLease() = runBlocking {
        for (succeed in listOf(true, false)) {
            val source = RecordingDataSource(initialAutoCommit = false)
            val driver = JdbcDriver(source, dialect("mysql", migration = true), queryTimeoutSeconds = 2)
            val bodyFailure = IllegalArgumentException("migration body failed")
            if (succeed) {
                driver.migrationTransaction { driver.execute("schema") }
            } else {
                val actual = assertFailsWith<IllegalArgumentException> {
                    driver.migrationTransaction {
                        driver.execute("schema")
                        throw bodyFailure
                    }
                }
                assertTrue(actual.contains(bodyFailure))
            }
            assertEquals(
                listOf("borrow", "autocommit:true", "timeout:$ACQUIRE:2", "query:$ACQUIRE", "autocommit:false", "timeout:schema:2", "execute:schema", if (succeed) "commit" else "rollback", "autocommit:true", "timeout:$RELEASE:2", "query:$RELEASE", "autocommit:false", "close"),
                source.events,
            )
        }
    }

    @Test
    fun explicitMigrationLockTimeoutDoesNotReleaseOrAbortAnUnownedLock() = runBlocking {
        val source = RecordingDataSource().apply { acquisitionResult = 0 }
        val driver = JdbcDriver(source, dialect("mysql", migration = true))
        assertFailsWith<LockTimeout> { driver.migrationTransaction { error("not reached") } }
        assertEquals(listOf("borrow", "query:$ACQUIRE", "close"), source.events)
    }

    @Test
    fun uncertainLockAcquisitionAbortsBeforeReturningTheConnection() = runBlocking {
        val source = RecordingDataSource().apply { acquisitionResult = null }
        val driver = JdbcDriver(source, dialect("mysql", migration = true))
        assertFailsWith<IllegalStateException> { driver.migrationTransaction { error("not reached") } }
        assertEquals(listOf("borrow", "query:$ACQUIRE", "abort", "close"), source.events)
    }

    @Test
    fun migrationAcquisitionQueryFailureIsTreatedAsUncertain() = runBlocking {
        val transportFailure = IllegalStateException("acquisition response lost")
        val source = RecordingDataSource().apply { acquisitionFailure = transportFailure }
        val driver = JdbcDriver(source, dialect("mysql", migration = true))
        val actual = assertFailsWith<IllegalStateException> { driver.migrationTransaction { error("not reached") } }
        assertTrue(actual.contains(transportFailure))
        assertEquals(listOf("borrow", "query:$ACQUIRE", "abort", "close"), source.events)
    }

    @Test
    fun failedReleaseAfterCommitDiscardsConnection() = runBlocking {
        val source = RecordingDataSource().apply { releaseResult = 0 }
        val driver = JdbcDriver(source, dialect("mysql", migration = true))
        val failure = assertFailsWith<TransactionCommittedException> { driver.migrationTransaction {} }
        assertTrue(failure.driver === driver)
        assertEquals("Migration session lock was not released.", failure.cause?.message)
        assertEquals(listOf("borrow", "query:$ACQUIRE", "autocommit:false", "commit", "autocommit:true", "query:$RELEASE", "abort", "close"), source.events)
    }

    @Test
    fun uncertainLockAndFailedAbortQuarantineLeaseAndCloseOwningPool() = runBlocking {
        val abortFailure = IllegalStateException("abort failed")
        val source = RecordingDataSource().apply {
            releaseResult = 0
            this.abortFailure = abortFailure
        }
        val driver = JdbcDriver(source, dialect("mysql", migration = true))
        val primary = IllegalArgumentException("migration body failed")
        val actual = assertFailsWith<IllegalArgumentException> {
            driver.migrationTransaction { throw primary }
        }
        assertTrue(actual.contains(primary))
        assertTrue(actual.contains(abortFailure))
        assertTrue(actual.suppressedExceptions.any { it.message == "Migration session lock was not released." })
        assertEquals(listOf("borrow", "query:$ACQUIRE", "autocommit:false", "rollback", "autocommit:true", "query:$RELEASE", "abort", "pool-close"), source.events)
        assertFailsWith<IllegalStateException> { driver.execute("new lease") }
        driver.closeAsync()
    }

    @Test
    fun acknowledgedCommitWithFailedSettingsResetReportsCommittedMarker() = runBlocking {
        val source = RecordingDataSource()
        val resetFailure = IllegalStateException("reset failure")
        source.onIsolation = { level -> if (level == Connection.TRANSACTION_READ_COMMITTED) throw resetFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val failure = assertFailsWith<TransactionCommittedException> {
            driver.transaction(TransactionOptions(isolation = TransactionIsolation.SERIALIZABLE)) { driver.execute("body") }
        }
        assertTrue(failure.driver === driver)
        assertTrue(failure.contains(resetFailure))
        assertEquals(listOf("borrow", "isolation:8", "autocommit:false", "execute:body", "commit", "autocommit:true", "isolation:2", "abort", "close"), source.events)
    }

    @Test
    fun caughtPostgresStatementFailureForcesOnlyItsFrameToRollBack() = runBlocking {
        val source = RecordingDataSource()
        val backendFailure = SQLException("duplicate key", "23505")
        source.onExecute = { sql -> if (sql == "bad") throw backendFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val outer = assertFailsWith<IllegalStateException> {
            driver.transaction {
                assertFailsWith<UniqueConstraintViolation> { driver.execute("bad") }
                assertFailsWith<IllegalStateException> { driver.execute("must not execute") }
            }
        }
        assertTrue(outer.contains(backendFailure))
        assertEquals(listOf("borrow", "autocommit:false", "execute:bad", "rollback", "autocommit:true", "close"), source.events)
        source.events.clear()
        driver.transaction {
            val nested = assertFailsWith<IllegalStateException> {
                driver.savepoint("inner") {
                    assertFailsWith<UniqueConstraintViolation> { driver.execute("bad") }
                }
            }
            assertTrue(nested.contains(backendFailure))
            driver.execute("after savepoint")
        }
        assertEquals(listOf("borrow", "autocommit:false", "savepoint:inner", "execute:bad", "rollbackTo:inner", "release:inner", "execute:after savepoint", "commit", "autocommit:true", "close"), source.events)
    }

    @Test
    fun postgresFetchFailurePoisonsFrameButCollectorAndBindingErrorsDoNot() = runBlocking {
        val source = RecordingDataSource()
        val backendFailure = SQLException("duplicate key", "23505")
        source.onQuery = { sql -> if (sql == "bad query") throw backendFailure }
        val driver = JdbcDriver(source, dialect("postgresql"))
        val outer = assertFailsWith<IllegalStateException> {
            driver.transaction {
                assertFailsWith<UniqueConstraintViolation> { driver.fetch("bad query").first() }
            }
        }
        assertTrue(outer.contains(backendFailure))
        source.events.clear()
        val bindingFailure = SQLException("invalid local binding")
        source.onBind = { throw bindingFailure }
        driver.transaction {
            val binding = assertFailsWith<SQLException> { driver.execute("bad bind", listOf(1)) }
            assertTrue(binding.contains(bindingFailure))
            val collectorFailure = SQLException("collector error")
            val collector = assertFailsWith<SQLException> {
                driver.fetch("query").collect { throw collectorFailure }
            }
            assertTrue(collector.contains(collectorFailure))
            assertEquals(5L, driver.fetch("early first").first().value(0))
            driver.execute("after collector")
        }
        assertTrue(source.events.contains("commit"))
        assertFalse(source.events.contains("rollback"))
    }

    private fun Throwable.contains(expected: Throwable): Boolean =
        this === expected || cause?.contains(expected) == true || suppressedExceptions.any { it.contains(expected) }

    private fun dialect(dialectName: String, migration: Boolean = false): Dialect = object : Dialect {
        override val name = dialectName
        override fun migrationSessionLock(): MigrationSessionLock? =
            if (migration) MigrationSessionLock(ACQUIRE, RELEASE) else null
    }

    private class RecordingDataSource(initialAutoCommit: Boolean = true) : DataSource by SQLiteDataSource(), AutoCloseable {
        val events = mutableListOf<String>()
        var autocommit = initialAutoCommit
        var isolation = Connection.TRANSACTION_READ_COMMITTED
        var onIsolation: (Int) -> Unit = {}
        var onExecute: (String) -> Unit = {}
        var onQuery: (String) -> Unit = {}
        var onBind: () -> Unit = {}
        var insertCount = 1
        var generatedId: Long? = 123L
        var hasGeneratedKeyRow = true
        var supportsGeneratedKeys = true
        var prepareKeysFailure: SQLException? = null
        var readKeysFailure: SQLException? = null
        var acquisitionResult: Int? = 1
        var acquisitionFailure: Throwable? = null
        var releaseResult: Int? = 1
        var abortFailure: Throwable? = null

        override fun getConnection(): Connection {
            events += "borrow"
            return proxy { method, args ->
                when (method) {
                    "getAutoCommit" -> autocommit
                    "setAutoCommit" -> {
                        autocommit = args[0] as Boolean
                        events += "autocommit:$autocommit"
                        null
                    }
                    "getTransactionIsolation" -> isolation
                    "setTransactionIsolation" -> {
                        isolation = args[0] as Int
                        events += "isolation:$isolation"
                        onIsolation(isolation)
                        null
                    }
                    "getMetaData" -> proxy<DatabaseMetaData> { name, _ ->
                        if (name == "supportsGetGeneratedKeys") supportsGeneratedKeys else error("Unexpected metadata method: $name")
                    }
                    "prepareStatement" -> {
                        val sql = args[0] as String
                        if (args.getOrNull(1) == Statement.RETURN_GENERATED_KEYS) {
                            events += "prepare-keys:$sql"
                            prepareKeysFailure?.let { throw it }
                        }
                        prepared(sql)
                    }
                    "setSavepoint" -> {
                        val name = args[0] as String
                        events += "savepoint:$name"
                        proxy<Savepoint> { method, _ ->
                            if (method == "getSavepointName") name else error("Unexpected savepoint method: $method")
                        }
                    }
                    "rollback" -> {
                        events += if (args.isEmpty()) "rollback" else "rollbackTo:${(args[0] as Savepoint).savepointName}"
                        null
                    }
                    "releaseSavepoint" -> { events += "release:${(args[0] as Savepoint).savepointName}"; null }
                    "commit", "close" -> { events += method; null }
                    "abort" -> {
                        events += "abort"
                        abortFailure?.let { throw it }
                        null
                    }
                    else -> error("Unexpected connection method: $method")
                }
            }
        }

        override fun close() {
            events += "pool-close"
        }

        private fun prepared(sql: String): PreparedStatement = proxy { method, args ->
            when (method) {
                "setQueryTimeout" -> { events += "timeout:$sql:${args[0]}"; null }
                "setFetchSize" -> { events += "fetchSize:$sql:${args[0]}"; null }
                "setObject" -> { onBind(); null }
                "execute" -> { events += "execute:$sql"; onExecute(sql); false }
                "getUpdateCount" -> 1
                "executeUpdate" -> { events += "execute:$sql"; insertCount }
                "executeQuery" -> {
                    events += "query:$sql"
                    onQuery(sql)
                    result(when (sql) {
                        ACQUIRE -> {
                            acquisitionFailure?.let { throw it }
                            acquisitionResult
                        }
                        RELEASE -> releaseResult
                        else -> 5L
                    })
                }
                "getGeneratedKeys" -> {
                    events += "keys:$sql"
                    readKeysFailure?.let { throw it }
                    result(generatedId, hasGeneratedKeyRow)
                }
                "close" -> null
                else -> error("Unexpected prepared statement method: $method")
            }
        }

        private fun result(value: Number?, hasRow: Boolean = true): ResultSet {
            var consumed = false
            return proxy { method, _ ->
                when (method) {
                    "next" -> (hasRow && !consumed).also { consumed = true }
                    "getInt" -> value?.toInt() ?: 0
                    "getLong" -> value?.toLong() ?: 0L
                    "getObject" -> value
                    "wasNull" -> value == null
                    "getMetaData" -> proxy<ResultSetMetaData> { name, _ ->
                        when (name) {
                            "getColumnCount" -> 1
                            "getColumnLabel" -> "value"
                            else -> error("Unexpected metadata method: $name")
                        }
                    }
                    "close" -> null
                    else -> error("Unexpected result set method: $method")
                }
            }
        }
    }

    companion object {
        private const val ACQUIRE = "SELECT GET_LOCK('storm-test', 30)"
        private const val RELEASE = "SELECT RELEASE_LOCK('storm-test')"

        private inline fun <reified T : Any> proxy(crossinline handler: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                handler(method.name, args.orEmpty())
            } as T
    }
}
