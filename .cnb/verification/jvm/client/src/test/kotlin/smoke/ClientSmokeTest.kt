package smoke

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.zxhhyj.storm.AndroidXSQLiteConnection
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.connection
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ClientSmokeTest {
    private object Item : Table("item") {
        val id = long("id").primaryKey().autoincrement()
        val name = varchar("name").notNull()
    }

    @Test
    fun publishedSqliteArtifactsWorkWithoutServerModules() = runBlocking {
        val db = openReadWriteDatabase {
            connection = AndroidXSQLiteConnection(BundledSQLiteDriver().open(":memory:"))
            onDatabaseCreate { createTable(Item) }
        }
        try {
            db.transaction {
                insert(Item) { this[Item.name] = "client" }
            }
            assertEquals("client", db.form(Item).selectAll().first()[Item.name])
        } finally {
            db.shutdown()
        }
    }
}
