@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm

import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.error.ForeignKeyViolation
import com.zxhhyj.storm.error.NotNullViolation
import com.zxhhyj.storm.error.UniqueConstraintViolation
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

/**
 * Android 平台驱动上报失败的方式与内置驱动不同
 * （是 `… (code 2067 SQLITE_CONSTRAINT_UNIQUE)` 而不是 `Error code: 2067, …`），
 * 因此可移植的分类器也要针对这种格式做校验。
 *
 * The Android platform driver reports failures differently from the bundled one
 * (`… (code 2067 SQLITE_CONSTRAINT_UNIQUE)` instead of `Error code: 2067, …`), so
 * the portable classifier is checked against this format too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidErrorClassificationTest {

    @Test
    fun constraintFailuresAreClassifiedOnThePlatformDriver() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = context.getDatabasePath("robolectric-errors.db")
        file.delete()
        val db = ReadWriteDatabase(
            connection = openConnection(file.absolutePath),
            version = 1,
            onDatabaseCreate = {
                execSQL(
                    "CREATE TABLE t_err (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "email TEXT NOT NULL UNIQUE);"
                )
                execSQL(
                    "CREATE TABLE t_err_child (id INTEGER PRIMARY KEY, " +
                        "parent_id INTEGER NOT NULL REFERENCES t_err(id));"
                )
            },
            onCreate = {},
            onClose = {},
        )

        try {
            db.execSQL("INSERT INTO t_err (email) VALUES ('taken');")

            assertFailsWith<UniqueConstraintViolation> {
                db.execSQL("INSERT INTO t_err (email) VALUES ('taken');")
            }
            assertFailsWith<NotNullViolation> {
                db.execSQL("INSERT INTO t_err (email) VALUES (NULL);")
            }
            assertFailsWith<ForeignKeyViolation> {
                db.execSQL("INSERT INTO t_err_child (id, parent_id) VALUES (1, 999);")
            }
            Unit
        } finally {
            db.close()
            file.delete()
        }
    }
}
