// 消费方：只用发布坐标，不依赖 storm 源码。
// Consumer build: published coordinates only, no source dependency.
plugins {
    id("org.jetbrains.kotlin.multiplatform") version "2.4.21-0.2.0-01"
}

val stormVersion = providers.gradleProperty("stormVersion").orNull
    ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
        ?.takeIf { providers.environmentVariable("GITHUB_REF_TYPE").orNull == "tag" && it.startsWith("v") }
        ?.removePrefix("v")
    ?: providers.environmentVariable("CNB_BRANCH").orNull
        ?.takeIf { providers.environmentVariable("CNB_IS_TAG").orNull == "true" && it.startsWith("v") }
        ?.removePrefix("v")
    ?: "0.0.0"

kotlin {
    ohosArm64()

    sourceSets {
        val ohosArm64Main by getting {
            dependencies {
                implementation("com.zxhhyj:storm-core-ohos:$stormVersion")
                implementation("com.zxhhyj:storm-driver-ohos:$stormVersion")
            }
        }
    }
}
