@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.querySingle
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.crud.updateAll
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.dropIndex
import com.zxhhyj.storm.database.dropTableIfExists
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.deleteDbFile
import com.zxhhyj.storm.driver.sqlite.disableCaseSensitiveLike
import com.zxhhyj.storm.driver.sqlite.enableCaseSensitiveLike
import com.zxhhyj.storm.driver.sqlite.foreignKeysEnabled
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.between
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.gte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.`in`
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNotNull
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNull
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.like
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lt
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.neqDistinct
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notBetween
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.notIn
import com.zxhhyj.storm.dsl.QueryBuilder
import com.zxhhyj.storm.dsl.SortOrder
import com.zxhhyj.storm.observe.observe
import com.zxhhyj.storm.schema.Collation
import com.zxhhyj.storm.schema.ForeignKeyAction
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.date
import com.zxhhyj.storm.schema.datetime
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.addColumn
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.schema.ddl.createTableAndIndex
import com.zxhhyj.storm.schema.ddl.dropTable
import com.zxhhyj.storm.schema.defaultCurrentTimestamp
import com.zxhhyj.storm.schema.enum
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.real
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import com.zxhhyj.storm.crud.upsert as upsertRow

private enum class Status { ACTIVE, BANNED }

private object UserInfoTable : Table("t_user_info") {
    val id = int("id").primaryKey().autoincrement()
    val name = varchar("name").nullable()
    val info = varchar("info").nullable()
    val email = varchar("email").unique()
    val age = int("age")
}

private object UserFkTable : Table("t_user_fk") {
    val id = int("id").primaryKey().autoincrement()
    val userInfoId = int("user_info_id")
        .references(UserInfoTable, onDelete = ForeignKeyAction.CASCADE)
}

private object UserJoinVerifyTable : Table("t_user_join") {
    val id = int("id").primaryKey().autoincrement()
    val userInfoId = int("user_info_id")
        .references(UserInfoTable, onDelete = ForeignKeyAction.CASCADE)
    val score = int("score")
    val label = varchar("label").nullable()
}

private object AllTypesTable : Table("t_all_types") {
    val id = long("id").primaryKey().autoincrement()
    val title = varchar("title").notNull().unique()
    val rating = real("rating").nullable()
    val published = boolean("published").notNull()
    val createdAt = datetime("created_at").notNull().defaultCurrentTimestamp()
    val birth = date("birth").nullable()
    val status = enum("status", Status::class).notNull()
    val wordCount = long("word_count").notNull().default(0L)
    val token = varchar("token").notNull().check { neq("") }
    val locale = varchar("locale").notNull().collate(Collation.NOCASE)
    val tags = varchar("tags").transform(
        save = { list: List<String> -> list.joinToString(",") },
        restore = { csv: String -> csv.split(",").filter(String::isNotEmpty) },
    )
}

private object ScoresTable : Table("t_scores") {
    val id = long("id").primaryKey().autoincrement()
    val age = int("age").notNull()
    val name = varchar("name").notNull()
}

private object JoinLeftTable : Table("t_join_left") {
    val id = int("id").primaryKey().autoincrement()
    val name = varchar("name").notNull()
}

private object JoinRightTable : Table("t_join_right") {
    val id = int("id").primaryKey().autoincrement()
    val leftId = int("left_id").references(JoinLeftTable, onDelete = ForeignKeyAction.CASCADE)
    val label = varchar("label").nullable()
}

private object AddColumnTable : Table("t_add_column") {
    val id = int("id").primaryKey().autoincrement()
}

private object MigrationTable : Table("t_user_migration") {
    val id = int("id").primaryKey().autoincrement()
    val name = varchar("name").notNull()
    val age = int("age").notNull().default(0)
}

@OptIn(ExperimentalStormApi::class)
class ReadmeVerifyTest : MultiDriverTest() {

    @Test
    fun verifyInstallationShape() = runOnEachDriver { driver ->
        val db = driver.openDb(version = 1, onDatabaseCreate = {
            createTable(UserInfoTable, ifNotExists = true)
        })
        db.close()
    }

    @Test
    fun verifyColumnDsl() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        assertEquals(true, UserInfoTable.id.isPrimaryKey)
        assertEquals(true, UserInfoTable.id.isAutoincrement)
        assertEquals(true, UserInfoTable.info.isNull)
        db.close()
    }

    @Test
    fun verifyColumnTypesAndModifiers() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(AllTypesTable, ifNotExists = true) })
        val birthDate = LocalDate(2020, 1, 1)
        val createdDateTime = LocalDateTime(2020, 1, 1, 12, 0, 0)
        db.transaction {
            insert(AllTypesTable) {
                this[AllTypesTable.title] = "hello"
                this[AllTypesTable.rating] = 4.5f
                this[AllTypesTable.published] = false
                this[AllTypesTable.birth] = birthDate
                this[AllTypesTable.createdAt] = createdDateTime
                this[AllTypesTable.status] = Status.ACTIVE
                this[AllTypesTable.token] = "abc"
                this[AllTypesTable.locale] = "EN-US"
                this[AllTypesTable.tags] = listOf("x", "y")
            }
        }
        runBlocking {
            val row = db.form(AllTypesTable).selectAll()
                .where { AllTypesTable.title eq "hello" }
                .firstOrNull()
            assertNotNull(row)
            assertEquals(4.5f, row[AllTypesTable.rating])
            assertEquals(false, row[AllTypesTable.published])
            assertEquals(birthDate, row[AllTypesTable.birth])
            assertEquals(createdDateTime, row[AllTypesTable.createdAt])
            assertEquals(Status.ACTIVE, row[AllTypesTable.status])
            assertEquals(0L, row[AllTypesTable.wordCount])
            assertEquals(listOf("x", "y"), row[AllTypesTable.tags])

            val byLocale = db.form(AllTypesTable).selectAll()
                .where { AllTypesTable.locale eq "en-us" }
                .toList()
            assertEquals(1, byLocale.size)
        }
        db.close()
    }

    @Test
    fun verifyForeignKeyOnColumn() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(UserInfoTable, ifNotExists = true)
            createTable(UserFkTable, ifNotExists = true)
        })
        assertEquals(true, db.foreignKeysEnabled())
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i1"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 10
            }
            insert(UserFkTable) { this[UserFkTable.userInfoId] = 1 }
            insert(UserFkTable) { this[UserFkTable.userInfoId] = 1 }
        }
        val before: Long = runBlocking {
            db.form(UserFkTable).selectAll().count()
        }
        assertEquals(2L, before)
        runBlocking { db.delete(UserInfoTable).where { UserInfoTable.id eq 1 }.execute() }
        val after: Long = runBlocking {
            db.form(UserFkTable).selectAll().count()
        }
        assertEquals(0L, after)
        db.close()
    }

    @Test
    fun verifyRowInsertAndDeleteAll() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i1"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 1
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i2"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 2
            }
            batchInsert(
                UserInfoTable, listOf(
                    mapOf("info" to "i3", "email" to "c@x", "age" to 3),
                    mapOf("info" to "i4", "email" to "d@x", "age" to 4),
                )
            ) { row ->
                this[UserInfoTable.info] = row["info"] as String
                this[UserInfoTable.email] = row["email"] as String
                this[UserInfoTable.age] = row["age"] as Int
            }
        }
        val count: Int = runBlocking { db.form(UserInfoTable).selectAll().toList().size }
        assertEquals(4, count)
        val removed: Long = db.transaction { deleteAll(UserInfoTable) }
        assertEquals(4L, removed)
        db.close()
    }

    @Test
    fun verifyDeleteWhere() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "x"
                this[UserInfoTable.email] = "x@x"
                this[UserInfoTable.age] = 10
            }
        }
        val removed: Long = runBlocking {
            db.delete(UserInfoTable).where { UserInfoTable.age eq 10 }.execute()
        }
        assertEquals(1L, removed)
        db.close()
    }

    @Test
    fun verifyRowUpdateAndUpdateAll() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i1"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 1
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i2"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 2
            }
        }
        runBlocking {
            val affected: Long = db.update(UserInfoTable).set {
                this[UserInfoTable.info] = "updated"
            }.where { UserInfoTable.age eq 1 }.execute()
            assertEquals(1L, affected)
        }
        val rows: List<QueryBuilder.ResultSet> = runBlocking {
            db.form(UserInfoTable).selectAll().orderBy(UserInfoTable.id, SortOrder.ASC).toList()
        }
        assertEquals(2, rows.size)
        assertEquals("updated", rows[0][UserInfoTable.info])
        assertEquals("i2", rows[1][UserInfoTable.info])
        val bulk: Long = runBlocking {
            db.updateAll(UserInfoTable) { this[UserInfoTable.info] = "bulk" }
        }
        assertEquals(2L, bulk)
        val rows2: List<QueryBuilder.ResultSet> = runBlocking {
            db.form(UserInfoTable).selectAll().orderBy(UserInfoTable.id, SortOrder.ASC).toList()
        }
        assertEquals("bulk", rows2[0][UserInfoTable.info])
        assertEquals("bulk", rows2[1][UserInfoTable.info])
        db.close()
    }

    @Test
    fun verifyConditionOperators() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "a"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 18
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "b"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 21
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = null
                this[UserInfoTable.email] = "c@x"
                this[UserInfoTable.age] = 30
            }
        }
        runBlocking {
            assertEquals(3, db.form(UserInfoTable).selectAll().toList().size)
            assertEquals(
                3, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age gte 18 }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age gt 25 }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age lte 25 }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age neq 18 }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.info.isNull() }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.info.isNotNull() }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age between (18..25) }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age notBetween (18..25) }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age eq 18 }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.info eqDistinct null }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.info neqDistinct null }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { (UserInfoTable.age gte 18) and (UserInfoTable.age lt 30) }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { (UserInfoTable.age eq 18) or (UserInfoTable.age eq 30) }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { (UserInfoTable.age eq 18).not() }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.email like "a%" }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age.`in`(listOf(18, 21)) }
                    .toList().size
            )
            assertEquals(
                1, db.form(UserInfoTable).selectAll()
                    .where { UserInfoTable.age.notIn(listOf(18, 21)) }
                    .toList().size
            )
            assertEquals(
                2, db.form(UserInfoTable).selectAll()
                    .where {
                        UserInfoTable.age `in` db.form(UserInfoTable)
                            .select(UserInfoTable.age)
                            .where { UserInfoTable.age gte 21 }
                    }
                    .toList().size
            )
        }
        db.close()
    }

    @Test
    fun verifyQuerySingleAndForm() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "终端"
                this[UserInfoTable.email] = "alice@example.com"
                this[UserInfoTable.age] = 18
            }
        }
        runBlocking {
            val rs: QueryBuilder.ResultSet? =
                db.querySingle(UserInfoTable) { UserInfoTable.email eq "alice@example.com" }
            assertNotNull(rs)
            assertEquals("终端", rs[UserInfoTable.info])

            val count: Long = db.form(UserInfoTable).selectAll().count()
            assertEquals(1L, count)
        }
        db.close()
    }

    @Test
    fun verifyGroupByHavingOrderLimit() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i1"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 18
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i2"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 30
            }
        }
        val grouped: List<QueryBuilder.ResultSet> = runBlocking {
            db.form(UserInfoTable)
                .select(UserInfoTable.age)
                .groupBy(UserInfoTable.age)
                .having { UserInfoTable.age gte 18 }
                .orderBy(UserInfoTable.age, SortOrder.DESC)
                .limit(10)
                .offset(0)
                .toList()
        }
        assertEquals(2, grouped.size)
        db.close()
    }

    @Test
    fun verifyJoins() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(UserInfoTable, ifNotExists = true)
            createTable(UserJoinVerifyTable, ifNotExists = true)
        })
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i1"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 10
            }
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "i2"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 20
            }
            insert(UserJoinVerifyTable) {
                this[UserJoinVerifyTable.userInfoId] = 1
                this[UserJoinVerifyTable.score] = 5
                this[UserJoinVerifyTable.label] = "x"
            }
        }
        val inner: List<QueryBuilder.ResultSet> = runBlocking {
            db.form(UserJoinVerifyTable)
                .select(UserInfoTable.info, UserJoinVerifyTable.score)
                .innerJoin(UserInfoTable) { UserJoinVerifyTable.userInfoId eq UserInfoTable.id }
                .where { UserJoinVerifyTable.score gte 5 }
                .orderBy(UserJoinVerifyTable.score, SortOrder.ASC)
                .toList()
        }
        assertEquals(1, inner.size)
        assertEquals("i1", inner[0][UserInfoTable.info])
        assertEquals(5, inner[0][UserJoinVerifyTable.score])
        val left: List<QueryBuilder.ResultSet> = runBlocking {
            db.form(UserInfoTable)
                .select(UserInfoTable.info, UserJoinVerifyTable.label)
                .leftJoin(UserJoinVerifyTable) { UserJoinVerifyTable.userInfoId eq UserInfoTable.id }
                .orderBy(UserInfoTable.id, SortOrder.ASC)
                .toList()
        }
        assertEquals(2, left.size)
        assertEquals("x", left[0][UserJoinVerifyTable.label])
        assertEquals(null, left[1][UserJoinVerifyTable.label])
        db.close()
    }

    @Test
    fun verifyRightAndCrossJoins() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = {
            createTable(JoinLeftTable, ifNotExists = true)
            createTable(JoinRightTable, ifNotExists = true)
        })
        db.transaction {
            insert(JoinLeftTable) { this[JoinLeftTable.name] = "L1" }
            insert(JoinLeftTable) { this[JoinLeftTable.name] = "L2" }
            insert(JoinRightTable) {
                this[JoinRightTable.leftId] = 1
                this[JoinRightTable.label] = "R1"
            }
            insert(JoinRightTable) {
                this[JoinRightTable.leftId] = 2
                this[JoinRightTable.label] = "R2"
            }
        }
        runBlocking {
            val right: List<QueryBuilder.ResultSet> = db.form(JoinLeftTable)
                .select(JoinLeftTable.name, JoinRightTable.label)
                .rightJoin(JoinRightTable) { JoinRightTable.leftId eq JoinLeftTable.id }
                .orderBy(JoinRightTable.id, SortOrder.ASC)
                .toList()
            assertEquals(2, right.size)
            assertEquals("L1", right[0][JoinLeftTable.name])
            assertEquals("R1", right[0][JoinRightTable.label])
            assertEquals("L2", right[1][JoinLeftTable.name])
            assertEquals("R2", right[1][JoinRightTable.label])

            val cross: List<QueryBuilder.ResultSet> = db.form(JoinLeftTable)
                .select(JoinLeftTable.name, JoinRightTable.label)
                .crossJoin(JoinRightTable)
                .toList()
            assertEquals(4, cross.size)
        }
        db.close()
    }

    @Test
    fun verifyAggregates() = runOnEachDriver { driver ->
        val db = driver.openDb(onDatabaseCreate = { createTable(ScoresTable, ifNotExists = true) })
        db.transaction {
            insert(ScoresTable) { this[ScoresTable.age] = 10; this[ScoresTable.name] = "a" }
            insert(ScoresTable) { this[ScoresTable.age] = 20; this[ScoresTable.name] = "b" }
            insert(ScoresTable) { this[ScoresTable.age] = 30; this[ScoresTable.name] = "c" }
        }
        runBlocking {
            assertEquals(3L, db.form(ScoresTable).selectAll().count())
            assertEquals(3L, db.form(ScoresTable).selectAll().countColumn(ScoresTable.age))
            assertEquals(60.0, db.form(ScoresTable).selectAll().sum(ScoresTable.age))
            assertEquals(20.0, db.form(ScoresTable).selectAll().avg(ScoresTable.age))
            assertEquals(10, db.form(ScoresTable).selectAll().min(ScoresTable.age))
            assertEquals(30, db.form(ScoresTable).selectAll().max(ScoresTable.age))
            assertEquals(
                "a, b, c",
                db.form(ScoresTable).selectAll().groupConcat(ScoresTable.name, ", ")
            )
        }
        db.close()
    }

    @Test
    fun verifyObserveQuery() = runOnEachObservedDatabase(UserInfoTable) { db ->
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "a"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 1
            }
        }
        val flow: Flow<List<QueryBuilder.ResultSet>> = db.form(UserInfoTable).selectAll().observe()
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "b"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 2
            }
        }
        assertEquals(2, flow.first().size)
    }

    @Test
    fun verifyObserveTable() = runOnEachObservedDatabase(UserInfoTable) { db ->
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "a"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 1
            }
        }
        val flow: Flow<List<QueryBuilder.ResultSet>> = db.observe(UserInfoTable) { reader: Database ->
            reader.form(UserInfoTable).selectAll().toList()
        }
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "b"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 2
            }
        }
        assertEquals(2, flow.first().size)
    }

    @Test
    fun verifyObserveQueryCount() = runOnEachObservedDatabase(UserInfoTable) { db ->
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "a"
                this[UserInfoTable.email] = "a@x"
                this[UserInfoTable.age] = 1
            }
        }
        val flow: Flow<Long> = db.form(UserInfoTable).selectAll().observe { it.count() }
        db.transaction {
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "b"
                this[UserInfoTable.email] = "b@x"
                this[UserInfoTable.age] = 2
            }
        }
        assertEquals(2L, flow.first())
    }

    @Test
    fun verifyDropTableAndDropIndex() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.dropTableIfExists(UserInfoTable)
        db.dropIndex("idx_user_info_email", ifExists = true)
        db.execSQL("VACUUM")
        db.close()
    }

    @Test
    fun verifyRowUpsertBuilder() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        runBlocking {
            db.upsertRow(UserInfoTable).set {
                this[UserInfoTable.info] = "x"
                this[UserInfoTable.email] = "x@x"
                this[UserInfoTable.age] = 10
            }.onConflict(UserInfoTable.email).execute()
        }
        db.close()
    }

    @Test
    fun verifyDdlDslOnTable() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        val createSql: String = UserInfoTable.createTable(ifNotExists = true)
        val dropSql: String = UserInfoTable.dropTable(ifExists = true)
        val stmts: List<String> = UserInfoTable createTableAndIndex IfNotExists
        assertEquals(true, createSql.contains("CREATE TABLE"))
        assertEquals(true, dropSql.contains("DROP TABLE"))
        assertEquals(true, stmts.isNotEmpty())
        db.close()
    }

    @Test
    fun verifyAddColumn() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(AddColumnTable, ifNotExists = true) })
        val badCol = AddColumnTable.varchar("password").notNull()
        assertFailsWith<IllegalStateException> {
            AddColumnTable addColumn badCol
        }
        val nicknameCol = AddColumnTable.varchar("nickname").nullable()
        val addSql = AddColumnTable addColumn nicknameCol
        assertEquals(true, addSql.contains("ALTER TABLE"))
        db.execSQL(addSql)
        db.transaction {
            insert(AddColumnTable) {
                this[nicknameCol] = "storm"
            }
        }
        runBlocking {
            val row = db.form(AddColumnTable).selectAll().firstOrNull()
            assertNotNull(row)
            assertEquals("storm", row[nicknameCol])
        }
        db.close()
    }

    @Test
    fun verifyMigration() = runOnEachDriver { driver ->
        val path = "build/storm-readme-migration.db"
        deleteDbFile(path)
        val v1 = driver.openFileDb(path, version = 1, onDatabaseCreate = {
            execSQL("CREATE TABLE t_user_migration (id INTEGER PRIMARY KEY, name TEXT NOT NULL);")
        })
        v1.transaction {
            v1.execSQL("INSERT INTO t_user_migration (id, name) VALUES (1, 'alice');")
        }
        v1.close()
        val v2 = driver.openFileDb(
            path,
            version = 2,
            migrations = {
                migrate(1, 2) {
                    @OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)
                    execSQL("ALTER TABLE t_user_migration ADD COLUMN age INTEGER NOT NULL DEFAULT 0;")
                }
            },
        )
        val rows: List<QueryBuilder.ResultSet> = runBlocking {
            v2.form(MigrationTable).selectAll().toList()
        }
        assertEquals(1, rows.size)
        assertEquals("alice", rows[0]["name"])
        assertEquals(0L, (rows[0]["age"] as Number).toLong())
        v2.close()
        deleteDbFile(path)
    }

    @Test
    fun verifyNestedTransactionAndSavepoint() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.transaction {
            assertEquals(0, depth)
            assertEquals("", savepointName)
            insert(UserInfoTable) {
                this[UserInfoTable.info] = "outer"
                this[UserInfoTable.email] = "outer@x"
                this[UserInfoTable.age] = 1
            }
            db.transaction {
                assertEquals(1, depth)
                assertEquals("storm_sp_1", savepointName)
                insert(UserInfoTable) {
                    this[UserInfoTable.info] = "inner"
                    this[UserInfoTable.email] = "inner@x"
                    this[UserInfoTable.age] = 2
                }
            }
        }
        runBlocking {
            assertEquals(2L, db.form(UserInfoTable).selectAll().count())
        }

        runBlocking {
            suspend fun nest(database: ReadWriteDatabase, remaining: Int) {
                if (remaining <= 0) return
                database.transaction {
                    nest(database, remaining - 1)
                }
            }
            nest(db, 200)
        }
        db.close()
    }

    @Test
    fun verifyEnableCaseSensitiveLike() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.enableCaseSensitiveLike()
        db.disableCaseSensitiveLike()
        assertEquals(true, db.foreignKeysEnabled())
        db.close()
    }

    @OptIn(ExperimentalStormApi::class)
    @Test
    fun verifyExecSql() = runOnEachDriver { driver ->
        val db =
            driver.openDb(onDatabaseCreate = { createTable(UserInfoTable, ifNotExists = true) })
        db.execSQL("VACUUM")
        db.close()
    }

}
