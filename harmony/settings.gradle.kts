// Storm 鸿蒙（ohosArm64）构建。
//
// 为什么单独一个构建：ohosArm64 只存在于 CPF/Eazytec 的 Kotlin/Native fork 里，
// 官方 Kotlin 2.4.21 没有这个 target；fork 的依赖线（coroutines / datetime / androidx.sqlite）
// 与官方线不同，不能塞进同一个 Gradle 构建。这里复用同一份源码，产出 `-ohos` 坐标。
//
// Storm HarmonyOS (ohosArm64) build. The target only exists in the CPF/Eazytec
// Kotlin/Native fork, whose dependency line differs from the official build; the
// sources are shared, the published coordinates are `-ohos` variants.

pluginManagement {
    repositories {
        val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/") {
            content {
                includeVersionByRegex("org\\.jetbrains\\.kotlin(\\..+)?", ".*", ".+-\\d+\\.\\d+\\.\\d+-\\d+")
            }
        }
        if (!isGitHubActions) {
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        if (isGitHubActions) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-public/") {
            content {
                includeVersionByRegex("org\\.jetbrains\\.kotlin", ".*", ".+-\\d+\\.\\d+\\.\\d+-\\d+")
                includeVersionByRegex("org\\.jetbrains\\.kotlinx", ".*", ".+-\\d+\\.\\d+\\.\\d+-\\d+")
                includeVersionByRegex("androidx\\.sqlite", ".*", ".+-\\d+\\.\\d+\\.\\d+-\\d+")
                includeVersionByRegex("org\\.jetbrains\\.compose\\.annotation-internal", ".*", ".+-\\d+\\.\\d+\\.\\d+-\\d+")
            }
        }
        if (!isGitHubActions) {
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        if (isGitHubActions) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
    }
}

rootProject.name = "storm-ohos"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

// 镜像模块：core / driver 两个手工列出，client 与插件按主构建的模块清单自动派生。
// Mirrors: core and driver are explicit; the client and eligible plugins come from the main module list.
private fun readModules(path: File): List<String> = path.readLines()
    .map { it.substringBefore('#').trim() }
    .filter { it.isNotEmpty() }
    .map { it.split(Regex("\\s+")) }
    .filterNot { "--no-ohos" in it }
    .map { it.first() }

include(":storm-core-ohos")
include(":storm-driver-ohos")

readModules(file("../gradle/storm-modules.txt"))
    .filter { it == "storm-client" || it.startsWith("storm-plugin-") }
    .forEach { include(":$it-ohos") }
