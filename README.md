# Storm

基于 Kotlin Multiplatform 的类型安全 SQL 库：无需反射或代码生成，用 Kotlin `object` 声明表与列对象，同一套查询与事务运行在 SQLite（Android / JVM / wasmJs / OpenHarmony）、PostgreSQL（JVM / Native）与 MySQL / MariaDB（JVM）之上；JVM / Android 支持可选接口实体。

## 示例

```kotlin
object Notes : Table("notes") {
    val id = long("id").primaryKey().autoincrement()
    val title = varchar("title")
}

suspend fun main() {
    val connection = AndroidXSQLiteConnection(BundledSQLiteDriver().open(":memory:"))

    StormClient(SQLiteDriver(connection)) {
        install(Migrations) {
            onFirstCreate { createTable(Notes) }
        }
    }.use { client ->
        val db = client.open()
        val noteId = db.transaction {
            val key = checkNotNull(insert(Notes) { this[Notes.title] = "Draft" })
            update(Notes).set { this[Notes.title] = "Published" }.where { id eq key }.execute()
            key
        }
        val note = db.form(Notes).selectAll().where { id eq noteId }.first()
        println(note[Notes.title])
        db.delete(Notes).where { id eq noteId }.execute()
    }
}
```

升级表结构与 JVM / Android 接口实体（完整 DSL、联表与响应式查询见 [ReadmeVerifyTest.kt](storm-tests/src/commonTest/kotlin/com/zxhhyj/storm/ReadmeVerifyTest.kt) 与 [ClientPluginTest.kt](storm-tests/src/commonTest/kotlin/com/zxhhyj/storm/plugin/ClientPluginTest.kt)）：

```kotlin
// 数据库迁移
install(Migrations) {
    version = 2
    onFirstCreate { createTable(Notes) }
    migrate(1, 2) { addColumn(Notes, Notes.body) }
}

// 接口实体（需挂载 storm-plugin-entity 并 install(Entities)）
interface User : Entity<User> {
    companion object : Entity.Factory<User>()
    val id: Long
    var name: String
}

object Users : EntityTable<User>("users") {
    val id = long("id").primaryKey().autoincrement().bindTo(User::id)
    val name = varchar("display_name").bindTo(User::name)
}
```

## 接入

快照版本从 https://winlean.github.io/maven-repo 获取，正式版本见 [Releases](https://github.com/winlean/storm-multiplatform/releases)：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://winlean.github.io/maven-repo")
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts
val stormVersion = "0.1.0-SNAPSHOT"

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("com.zxhhyj:storm-client:$stormVersion")
            implementation("com.zxhhyj:storm-driver-androidx-sqlite:$stormVersion")
            implementation("com.zxhhyj:storm-plugin-migrations:$stormVersion")
        }
    }
}
```

> [!TIP]
> - 切换传输与方言只需替换驱动坐标：JVM 服务端用 `storm-driver-jdbc` + `storm-dialect-postgresql` / `storm-dialect-mysql`；Native 用 `storm-driver-sqlx4k`；浏览器（`wasmJs`）用 `storm-driver-sqljs`；OpenHarmony `ohosArm64` 使用 `-ohos` 后缀坐标（如 `storm-core-ohos`、`storm-driver-ohos`）。
> - 列默认非空，允许 SQL `NULL` 需加 `.nullable()`；未安装插件时调用对应扩展会立即抛出 `IllegalStateException`。

## 驱动与插件

| 制品坐标（`com.zxhhyj:*`） | 用途 |
| :--- | :--- |
| `storm-client` / `storm-core` | 客户端装配、核心 DSL、表定义、会话与事务 |
| `storm-driver-androidx-sqlite` / `storm-driver-android-sqlite` | `androidx.sqlite`（Android / JVM / wasmJs）与 Android 系统 SQLite |
| `storm-driver-jdbc` / `storm-driver-sqlx4k` / `storm-driver-sqljs` | JDBC、Native `sqlx4k`（jvm / linuxX64 / mingwX64）与浏览器 `sql.js` |
| `storm-dialect-postgresql` / `storm-dialect-mysql` | PostgreSQL / MySQL & MariaDB SQL 方言 |
| `storm-plugin-migrations` / `storm-plugin-entity` | 建表与版本迁移 / JVM & Android 接口实体（`flushChanges`） |
| `storm-plugin-observe` / `storm-plugin-cache` | 响应式查询订阅（`Flow`） / 查询缓存（事务内自动跳过） |
| `storm-plugin-logging` / `storm-plugin-metrics` / `storm-plugin-retry` / `storm-plugin-pragmas` | SQL 日志、指标计数、瞬时失败重试与 SQLite 连接参数 |

自定义插件可实现 [`StormPlugin`](storm-client/src/commonMain/kotlin/com/zxhhyj/storm/client/StormClient.kt)，更多示例见 [RealWorldUsageTest.kt](storm-tests/src/commonTest/kotlin/com/zxhhyj/storm/RealWorldUsageTest.kt) 与 [ReactiveQueryTest.kt](storm-tests/src/commonTest/kotlin/com/zxhhyj/storm/ReactiveQueryTest.kt)。

## 许可证

基于 [MIT License](LICENSE) 开源。
