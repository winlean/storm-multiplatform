package smoke

import com.zxhhyj.storm.database.SchemaManagement
import com.zxhhyj.storm.database.openReadWriteDatabase
import com.zxhhyj.storm.dialect.mysql.MySqlDialect
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.jdbc.JdbcDriver
import com.zxhhyj.storm.driver.sqlx4k.Sqlx4kDriver
import com.zxhhyj.storm.sql.DataType
import com.zxhhyj.storm.sql.SqliteDialect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.sqlite.SQLiteDataSource
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerSmokeTest {
    @Test
    fun publishedServerArtifactsResolveAndJdbcExecutes() = runBlocking {
        assertEquals("BIGINT", PostgreSqlDialect.columnType(DataType.INTEGER))
        assertEquals("DECIMAL(18,6)", MySqlDialect.columnType(DataType.DECIMAL))
        val sqlxType = Sqlx4kDriver::class
        assertEquals("Sqlx4kDriver", sqlxType.simpleName)
        val db = openReadWriteDatabase {
            driver = JdbcDriver(SQLiteDataSource().apply { url = "jdbc:sqlite::memory:" }, SqliteDialect)
            schemaManagement = SchemaManagement.EXTERNAL
        }
        try {
            db.transaction {
                assertEquals(1L, db.fetch("SELECT 1").first().value(0))
            }
        } finally {
            db.shutdown()
        }
    }
}
