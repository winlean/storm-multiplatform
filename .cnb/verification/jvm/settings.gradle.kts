rootProject.name = "storm-jvm-consumer"

pluginManagement {
    repositories {
        val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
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
    repositories {
        val isGitHubActions = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        exclusiveContent {
            forRepository {
                maven { url = uri("../../../build/staging") }
            }
            filter { includeGroup("com.zxhhyj") }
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

include(":client", ":server")
