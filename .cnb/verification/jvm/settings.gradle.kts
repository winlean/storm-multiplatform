rootProject.name = "storm-jvm-consumer"

pluginManagement {
    repositories {
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull != "true") {
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven { url = uri("../../../build/staging") }
            }
            filter { includeGroup("com.zxhhyj") }
        }
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull != "true") {
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        mavenCentral()
    }
}

include(":client", ":server")
