import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPom
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
}

// ─── 镜像模块装配 ─────────────────────────────────────────────────────────────
//
// 每个 `-ohos` 模块都是「主构建里某个模块的源码 + ohosArm64 target」，差异只有源码目录和依赖，
// 所以它们不各自维护构建脚本：加一个插件镜像只需要主构建的 storm-modules.txt 里多一行
// storm-plugin-*。core / driver 的依赖特殊，写在下面的 when 里。
//
// Each `-ohos` module is "sources of a module from the main build + the ohosArm64 target";
// they differ only in source dir and dependencies, so they are configured here.

private val ohosSourceModules: Map<String, String> = buildMap {
    put("storm-core-ohos", "storm-core")
    // 合并后连接抽象在 storm-driver-sqlite，实现（androidx）在 storm-driver-androidx-sqlite，
    // 鸿蒙侧仍产出单个 storm-driver-ohos：两个模块的源码合起来编。
    put("storm-driver-ohos", "storm-driver-sqlite,storm-driver-androidx-sqlite")
    for (module in subprojects) {
        if (module.name !in this) put(module.name, module.name.removeSuffix("-ohos"))
    }
}

subprojects {
    // The child project accessor extensions are not registered during root configuration.
    val projects = rootProject.projects
    val libs = rootProject.libs
    val sources: List<String> = ohosSourceModules[name]?.split(',') ?: return@subprojects
    val primary = sources.last()

    apply(plugin = "org.jetbrains.kotlin.multiplatform")

    configure<KotlinMultiplatformExtension> {
        explicitApi()
        ohosArm64()

        sourceSets {
            val commonMain by getting {
                sources.forEach { kotlin.srcDir("../../$it/src/commonMain/kotlin") }
                dependencies {
                    when (primary) {
                        "storm-core" -> {
                            api(libs.kotlinx.coroutines.core)
                            api(libs.kotlinx.datetime)
                        }

                        "storm-driver-androidx-sqlite" -> {
                            api(projects.stormCoreOhos)
                            api(libs.androidx.sqlite.sqlite)
                        }

                        "storm-driver-sqlite" -> {
                            api(projects.stormCoreOhos)
                        }

                        "storm-client" -> {
                            api(projects.stormCoreOhos)
                            api(libs.kotlinx.coroutines.core)
                        }

                        else -> {
                            // storm-plugin-*：依赖 client。
                            api(projects.stormClientOhos)
                            api(libs.kotlinx.coroutines.core)
                        }
                    }
                }
            }

            if (primary == "storm-driver-androidx-sqlite") {
                getByName("ohosArm64Main").kotlin.srcDir("../../$primary/src/nonWebMain/kotlin")
            }

            // 有 nativeMain 的模块要把各自的 actual 一并带上。
            val nativeSources = sources.filter {
                java.io.File(rootProject.projectDir, "../$it/src/nativeMain/kotlin").exists()
            }
            // 任何带 nativeMain 的源模块（core、driver）都要把 actual 带上。
            if (nativeSources.isNotEmpty()) {
                val nativeMain = sourceSets.maybeCreate("nativeMain").apply {
                    dependsOn(commonMain)
                    nativeSources.forEach { kotlin.srcDir("../../$it/src/nativeMain/kotlin") }
                }
                getByName("ohosArm64Main").dependsOn(nativeMain)
            }
        }

        sourceSets.all {
            languageSettings.optIn("com.zxhhyj.storm.ExperimentalStormApi")
        }
    }

    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions.freeCompilerArgs.addAll("-Xexpect-actual-classes")
    }
}

// 聚合入口：CI 只调这几个任务。
tasks.register("checkOhos") {
    group = "verification"
    description = "Compiles every -ohos module for ohosArm64."
    dependsOn(subprojects.map { "${it.path}:compileKotlinOhosArm64" })
}

tasks.register("stageOhos") {
    group = "publishing"
    description = "Publishes every -ohos module to the local staging repository."
    dependsOn(subprojects.map { "${it.path}:publishAllPublicationsToStagingRepository" })
}

tasks.register("publishAllOhos") {
    group = "publishing"
    description = "Publishes every -ohos module to the remote repository."
    dependsOn(subprojects.map { "${it.path}:publishAllPublicationsToRemoteRepository" })
}

// 坐标与版本从根仓库的 gradle.properties 读取，保持两条线同版本。
// Reads group/version from the root build so both lines stay in lockstep.
val sharedProperties = java.util.Properties().apply {
    file("../gradle.properties").inputStream().use { load(it) }
}
val stormGroup = sharedProperties.getProperty("group")
val stormVersion = providers.gradleProperty("releaseVersion").orNull
    ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
        ?.takeIf { providers.environmentVariable("GITHUB_REF_TYPE").orNull == "tag" && it.startsWith("v") }
        ?.removePrefix("v")
    ?: providers.environmentVariable("CNB_BRANCH").orNull
        ?.takeIf { providers.environmentVariable("CNB_IS_TAG").orNull == "true" && it.startsWith("v") }
        ?.removePrefix("v")
    ?: "0.0.0"

// 默认只准备 staging 目录，不往任何远端发布：
//   -PstagingRepository=build/staging-ohos  -> 生成可被消费方 -PlocalMavenRepo 解析的本地仓库
//   -PpublishRepoUrl/User/Pass              -> 显式给出时才添加远端仓库（本轮未验证）
// Publishing defaults to a local staging directory; a remote repository is only
// attached when publishRepoUrl is explicitly provided.
val stagingRepository = providers.gradleProperty("stagingRepository").orNull?.let(::file)
val publishRepoUrl: String? = providers.gradleProperty("publishRepoUrl").orNull
val publishRepoUser: String? = providers.gradleProperty("publishRepoUser").orNull
val publishRepoPass: String? = providers.gradleProperty("publishRepoPass").orNull
val skipSigning = providers.gradleProperty("skipSigning")
    .map(String::toBooleanStrict)
    .getOrElse(false)

fun MavenPom.configureOhosPom(artifactId: String) {
    name.set(artifactId)
    description.set(
        "Storm HarmonyOS (ohosArm64) build. Type-safe Kotlin Multiplatform SQLite ORM " +
            "with strongly-typed SQL DSL, reactive queries, and migrations. " +
            "Requires the CPF-KMP-CMP Kotlin/Native fork toolchain.",
    )
    inceptionYear.set("2024")
    url.set("https://github.com/winlean/storm-multiplatform")
    licenses {
        license {
            name.set("MIT License")
            url.set("https://opensource.org/licenses/MIT")
        }
    }
    organization {
        name.set("zxhhyj")
    }
    developers {
        developer {
            id.set("zxhhyj")
            name.set("zxhhyj")
            organization.set("zxhhyj")
        }
    }
    scm {
        url.set("https://github.com/winlean/storm-multiplatform")
        connection.set("scm:git:https://github.com/winlean/storm-multiplatform.git")
        developerConnection.set("scm:git:ssh://git@github.com/winlean/storm-multiplatform.git")
    }
    issueManagement {
        system.set("GitHub")
        url.set("https://github.com/winlean/storm-multiplatform/issues")
    }
}

allprojects {
    group = stormGroup
    version = stormVersion
}

subprojects {
    if (!name.endsWith("-ohos")) return@subprojects

    apply(plugin = "maven-publish")
    apply(plugin = "signing")

    extensions.configure<PublishingExtension> {
        publications.withType<MavenPublication>().configureEach {
            val artifactId = name
            pom { configureOhosPom(artifactId) }
        }

        if (stagingRepository != null) {
            repositories {
                maven {
                    name = "staging"
                    url = uri(stagingRepository)
                }
            }
        }

        if (publishRepoUrl != null) {
            repositories {
                maven {
                    name = "remote"
                    url = uri(publishRepoUrl)
                    isAllowInsecureProtocol = publishRepoUrl.startsWith("http://")
                    credentials {
                        username = publishRepoUser
                        password = publishRepoPass
                    }
                }
            }
        }
    }

    // KMP 插件在自己的 afterEvaluate 里会把 pom.name 重置成发布名
    // （例如 "kotlinMultiplatform"），这里等它配置完再写回真实 artifactId。
    // The KMP plugin overwrites pom.name in its own afterEvaluate; write the real
    // artifactId afterwards so the published POM stays meaningful.
    afterEvaluate {
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                pom.name.set(artifactId)
            }
        }
    }

    extensions.configure<SigningExtension> {
        // 只在显式提供密钥时签名；staging 校验用 -PskipSigning=true 跳过。
        val key = providers.gradleProperty("signingInMemoryKey").orNull
        if (!skipSigning && key != null) {
            useInMemoryPgpKeys(
                key,
                providers.gradleProperty("signingInMemoryKeyPassword").orNull,
            )
            sign(extensions.getByType<PublishingExtension>().publications)
        }
    }
}
