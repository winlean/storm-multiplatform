package smoke

import com.zxhhyj.storm.AndroidXSQLiteConnection
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.connection
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.schema.*

/**
 * 能编译就说明：schema DSL 在 ohosArm64 上可用、驱动类型可见、依赖图完整。
 *
 * Compiling this proves the DSL, the driver type and the whole dependency graph
 * are resolvable for ohosArm64 from the published coordinates.
 */
object SmokeTable : Table("t_smoke") {
    val id = int("id").primaryKey().autoincrement()
    val name = varchar("name").notNull()
}

internal suspend fun smoke(connection: AndroidXSQLiteConnection): Long {
    val db = openReadWriteDatabase {
        this.connection = connection
        onDatabaseCreate { createTable(SmokeTable) }
    }
    try {
        db.transaction {
            check(db.isInTransaction())
            insert(SmokeTable) { this[SmokeTable.name] = "smoke" }
        }
        return db.form(SmokeTable).selectAll().count()
    } finally {
        db.shutdown()
    }
}
