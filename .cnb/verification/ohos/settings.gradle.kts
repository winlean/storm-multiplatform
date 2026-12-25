// Storm 鸿蒙发布消费方：一个独立 Gradle 构建，只从本地 staging 解析 -ohos 制品。
// 用来验证「发布出去的坐标能被真实消费方拿到并编译」，不参与 storm 自身的构建。
//
// Storm HarmonyOS published-artifact consumer: a separate build that resolves the
// `-ohos` coordinates from the local staging repository only.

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
        // 被测制品：先看 staging（-PstagingRepository 可覆盖）。
        val staging = providers.gradleProperty("stagingRepository").orNull
            ?.let { file(it) }
            ?: file("../../../harmony/build/staging-ohos")
        exclusiveContent {
            forRepository {
                maven {
                    name = "stormStaging"
                    url = uri(staging)
                }
            }
            filter { includeGroup("com.zxhhyj") }
        }
        // 制品声明的 fork 依赖仍然来自 CPF 仓库。
        // Fork dependencies are still resolved from the CPF repository.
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

rootProject.name = "storm-ohos-consumer"
