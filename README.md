# Storm

Storm 是 Kotlin Multiplatform 的类型安全 SQL 库：用 Kotlin `object` 声明表、用列对象读写数据，同一套查询交给 SQLite、PostgreSQL 或 MySQL/MariaDB 驱动执行。核心不需要反射或代码生成，JVM / Android 可按需启用接口实体。

## 平台支持

| 平台 | SQLite | PostgreSQL | MySQL / MariaDB |
| --- | --- | --- | --- |
| Android | 支持 | 不支持 | 部分支持 |
| JVM | 支持 | 支持 | 支持 |
| wasmJs | 支持 | 不支持 | 不支持 |
| Kotlin/Native | 不支持 | 支持（Windows 仅链接） | 不支持 |
| OpenHarmony arm64 | 支持 | 不支持 | 不支持 |

### 后端选择

| 后端 | 适用场景 |
| --- | --- |
| SQLite | 单机、嵌入式、本地缓存；Android / JVM / wasmJs / OpenHarmony |
| PostgreSQL | 服务端、多用户、并发事务与复杂查询；JVM / Kotlin/Native |
| MySQL / MariaDB | 已有 MySQL 基础设施的 JVM 服务端；Android 仅编译 |

## 导入

### 模块与坐标

groupId 固定为 `com.zxhhyj`，artifactId 与模块名一致（`build.gradle.kts` 用 `coordinates(group, project.name, version)` 发布）：

| 模块 | artifactId | 用途 |
|---|---|---|
| `storm-core` | `storm-core` | DSL、表定义、会话与事务、`openReadWriteDatabase` 等核心 API |
| `storm-client` | `storm-client` | `StormClient`、插件装配与连接生命周期 |
| `storm-plugin-migrations` | `storm-plugin-migrations` | 首次建表、版本迁移、打开时校验结构 |
| `storm-plugin-entity` | `storm-plugin-entity` | JVM / Android 的接口实体查询与写入 |
| `storm-plugin-observe` | `storm-plugin-observe` | 查询订阅，返回 `Flow` |
| `storm-plugin-cache` | `storm-plugin-cache` | 查询结果缓存 |
| `storm-plugin-logging` | `storm-plugin-logging` | SQL 日志 |
| `storm-plugin-metrics` / `storm-plugin-retry` | 同名 | 指标计数 / 可安全重放的瞬时失败重试 |
| `storm-plugin-pragmas` | `storm-plugin-pragmas` | 打开 SQLite 时设置 WAL、忙等待等参数 |
| `storm-driver-sqlite` | `storm-driver-sqlite` | 嵌入式 SQLite 传输与 `SQLiteDriver` |
| `storm-driver-androidx-sqlite` | `storm-driver-androidx-sqlite` | androidx.sqlite 连接实现（Android / JVM / wasmJs） |
| `storm-driver-android-sqlite` | `storm-driver-android-sqlite` | Android 系统 SQLite 连接（`openConnection(path)`） |
| `storm-driver-sqljs` | `storm-driver-sqljs` | 浏览器上的 sql.js 传输（wasmJs） |
| `storm-driver-jdbc` | `storm-driver-jdbc` | JVM 的 JDBC 传输 |
| `storm-driver-sqlx4k` | `storm-driver-sqlx4k` | sqlx4k 传输，目标集合与 sqlx4k 一致：jvm、linux、mingw |
| `storm-dialect-postgresql` / `storm-dialect-mysql` | 同名 | PostgreSQL / MySQL、MariaDB 方言 |
| `harmony/*` | 加 `-ohos` 后缀，例如 `storm-core-ohos`、`storm-driver-ohos` | 鸿蒙 arm64 镜像产物 |

`storm-tests*` 系列（`--no-publish`）只用于测试，不发布。

### Gradle（Kotlin DSL）

制品发布在静态 Maven 仓库，先在 `settings.gradle.kts` 里声明仓库：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://winlean.github.io/maven-repo")
        mavenCentral()
    }
}
```

版本统一用 `stormVersion` 变量，写在 `gradle.properties` 里：

```properties
# gradle.properties
stormVersion=<version>
```

```kotlin
// build.gradle.kts
val stormVersion: String by project

dependencies {
    implementation("com.zxhhyj:storm-client:$stormVersion")
    implementation("com.zxhhyj:storm-driver-androidx-sqlite:$stormVersion")
    implementation("com.zxhhyj:storm-plugin-migrations:$stormVersion")
}
```

**版本来源：** 正式版取自 `v*` tag（开发快照为 `0.1.0-SNAPSHOT`），本地构建回退 `0.0.0`；消费者用下面的 `stormVersion` 变量。所有 Storm 制品（包括 `-ohos` 镜像）使用同一版本号。可用版本见 [winlean/maven-repo](https://winlean.github.io/maven-repo) 与 [releases 页面](https://github.com/winlean/storm-multiplatform/releases)。

## 快速开始

### SQLite 示例

完整的 JVM 示例：创建内存库，在一个事务里插入并更新笔记，读回标题后删除。Android / JVM / Native / Wasm 项目可在支持这些依赖的源集中复用同样的表和查询。

```kotlin
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.zxhhyj.storm.AndroidXSQLiteConnection
import com.zxhhyj.storm.client.StormClient
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.createTable
import com.zxhhyj.storm.driver.sqlite.SQLiteDriver
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.plugin.migrations.Migrations
import com.zxhhyj.storm.schema.*

object Notes : Table("notes") {
    val id = long("id").primaryKey().autoincrement()
    val title = varchar("title")
}

suspend fun main() {
    val connection = AndroidXSQLiteConnection(BundledSQLiteDriver().open(":memory:"))
    StormClient(SQLiteDriver(connection)) {
        install(Migrations) { onFirstCreate { createTable(Notes) } }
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

输出 `Published`。把 `:memory:` 换成可写文件路径即可保留数据。一个 `StormClient` 只 `open()` 一次：应用可在启动时打开并复用数据库，退出时关闭客户端，或像上面这样用 `use`。

### 表定义、查询与事务

- 列默认非空，允许 SQL `NULL` 时加 `.nullable()`。`form()` 只构建查询，调用 `firstOrNull()`、`toList()`、`count()` 或收集 `rows()` 才执行；联表、分页、聚合继续在同一查询上用 `innerJoin`、`orderBy` / `limit`、`groupBy`。
- 查询接受只读的 `Database`；写入需要 `ReadWriteDatabase` 或它的事务作用域。`insert` 返回 `Long?`：`null` 表示没有整数键可返回，不是写入失败；需要区分时用 `db.insertResult(...)` 取 `rowsAffected`。嵌套事务使用保存点。

### 插件

默认不安装任何插件，每个插件都是独立依赖。例如订阅查询需要 `storm-plugin-observe`，打开库前 `install(Observe)`，并在调用处导入 `com.zxhhyj.storm.observe.observe`；之后 `db.form(Notes).selectAll().observe()` 返回 `Flow`，先给当前结果，相关表的写入提交后再查询。原生 SQL 写入需显式指定 `affectedTables` 才会通知订阅者。

| 插件 | 何时使用 |
|---|---|
| `Migrations` | 首次建表、升级数据库，或在打开时仅校验结构与版本 |
| `Observe` / `Cache` | 订阅查询变化 / 缓存查询结果。事务内的读取不走共享缓存 |
| `Logging` / `Metrics` / `Retry` | 记录 SQL、用 `db.metricsSnapshot()` 读指标，或重试可安全重放的瞬时失败 |
| `Pragmas` | 打开 SQLite 时设置 WAL、忙等待等连接参数 |
| `Entities` | 在 JVM / Android 上用接口实体查询和写入 |

插件扩展遵循同一规则：缺少制品或导入时不能编译；当前库未安装该插件时调用立即抛 `IllegalStateException`，不会等到收集 `Flow` 才报错。自己写插件可实现 [`StormPlugin`](storm-client/src/commonMain/kotlin/com/zxhhyj/storm/client/StormClient.kt)：用 `requires` 声明须先安装的依赖，在自己的扩展入口调用 `requireInstalled(db)`，需要拦截 SQL 时再实现 `interceptor`。

**给已有数据库加列：** 在 `Notes` 中声明 `val body = varchar("body").nullable()`，然后把快速示例里的 `install(Migrations)` 换成下面的配置。新库按最新表定义直接创建，已有的 v1 库只执行 `migrate(1, 2)`。

```kotlin
import com.zxhhyj.storm.database.addColumn

install(Migrations) {
    version = 2
    onFirstCreate { createTable(Notes) }
    migrate(1, 2) { addColumn(Notes, Notes.body) }
}
```

### 接口实体

只在 JVM 或 Android 源集中添加 `com.zxhhyj:storm-plugin-entity`（与其他 Storm 模块同版本）。在上面的客户端里 `install(Entities)`，建表时调用 `createTable(Users)`。工厂负责创建对象，列在声明处显式绑定属性：数据库列 `display_name` 对应 Kotlin 的 `name`，无需同名或另行注册映射。

```kotlin
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.plugin.entity.*
import com.zxhhyj.storm.schema.*

interface User : Entity<User> {
    companion object : Entity.Factory<User>()
    val id: Long
    var name: String
}

object Users : EntityTable<User>("users") {
    val id = long("id").primaryKey().autoincrement().bindTo(User::id)
    val name = varchar("display_name").bindTo(User::name)
}

suspend fun entityExample(db: ReadWriteDatabase) {
    val draft = User { name = "Ada" }
    db.insert(Users, draft)
    val user: User = db.entities(Users).where { id eq draft.id }.first()
    user.name = "Ada Lovelace"
    db.flushChanges(user)
    db.delete(user)
}
```

插入会回填生成的整数主键；`flushChanges` 只更新改过的列。更新和删除要求实体来自当前库且原主键未变。Android 启用 R8 时，如果绑定的属性声明在不继承 `Entity` 的父接口中，还需为该接口加 keep 规则。

### 其他平台接入

| 目标 | 接入方式 |
|---|---|
| Android 系统 SQLite | 用 `sqlite-framework` 的 `AndroidSQLiteDriver` 替换 `BundledSQLiteDriver`；也可用 `storm-driver-android-sqlite` 的 `openConnection(path)` 直接得到 Storm 连接 |
| JVM 服务端 | 添加 `storm-driver-jdbc`、对应的 `storm-dialect-postgresql` 或 `storm-dialect-mysql` 和数据库厂商的 JDBC 驱动。把示例里的驱动换成 `JdbcDriver(dataSource, PostgreSqlDialect)` 或 `JdbcDriver(dataSource, MySqlDialect)`，复用已有连接池 |
| Kotlin/Native 服务端 | `storm-driver-sqlx4k` 配合对应的 sqlx4k 后端与 Storm 方言；建表、查询、事务写法不变，SQL 特性以目标数据库为准 |
| 浏览器（wasmJs） | `storm-driver-sqljs` 提供 `openSqlJsConnection("notes")`，配合核心的 `openReadWriteDatabase { connection = sqlite }`；`storm-client` 不提供 wasmJs 目标 |
| HarmonyOS | 使用 CPF 工具链与 `-ohos` 坐标。从仓库根目录运行 `./gradlew -p harmony checkOhos` 可编译；[独立消费示例](.cnb/verification/ohos/build.gradle.kts)演示如何依赖本地 staging 制品 |

## 构建与测试

CI 按平台拆成几条流水线，本地可直接跑同样的脚本（需要对应的 JDK、Android SDK 与 Kotlin/Native 环境）：

```bash
# JVM、Android 宿主测试、Wasm 编译，外加只读 API 约束与发布坐标消费方冒烟
bash .cnb/scripts/ci/build.sh jvm

# PostgreSQL 与 MariaDB 真库集成测试
bash .cnb/scripts/ci/build.sh database

# Linux x64 Native 测试与 linuxArm64 交叉链接
bash .cnb/scripts/ci/build.sh native

# MinGW / Windows x64 交叉编译与链接
bash .cnb/scripts/ci/windows.sh

# HarmonyOS KLIB 与发布坐标消费方
bash .cnb/scripts/ci/ohos.sh
```

单个 Gradle 任务：

```bash
./gradlew checkAll            # 逐模块跑 gradle/storm-modules.txt 里的 checkModule
./gradlew :storm-tests:jvmTest
./gradlew :storm-tests:linuxX64Test
./gradlew :storm-tests-postgres:test :storm-tests-mysql:test
./gradlew checkDocLinks       # 校验 Markdown 相对链接
```

推送到 `main` 会自动验证并更新 `0.1.0-SNAPSHOT`；打 `v*` 标签或手动触发发布工作流会在全平台验证通过后将制品合入 `winlean/maven-repo`。

## 许可证

本项目基于 [MIT 许可证](LICENSE)。
