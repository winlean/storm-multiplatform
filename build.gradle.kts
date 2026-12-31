import com.zxhhyj.level.rules.coroutines.NoGlobalScopeRule
import com.zxhhyj.level.rules.coroutines.NoSwallowCancellationRule
import com.zxhhyj.level.rules.coroutines.NonCancellableCleanupRule
import com.zxhhyj.level.rules.safety.NoCatchThrowableRule
import com.zxhhyj.level.rules.safety.NoDivByZeroRule
import com.zxhhyj.level.rules.safety.RequireAndCheckRule
import com.zxhhyj.level.gradle.LevelExtension
import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    alias(libs.plugins.android.kotlin.multiplatform.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.dokka)
    alias(libs.plugins.level) apply false
}

subprojects {
    val attachLevel: () -> Unit = {
        if (!plugins.hasPlugin("com.zxhhyj.level")) {
            apply(plugin = "com.zxhhyj.level")
            dependencies {
                add("levelImplementation", libs.level.rule.noSwallowCancellation)
                add("levelImplementation", libs.level.rule.noGlobalScope)
                add("levelImplementation", libs.level.rule.nonCancellableCleanup)
                add("levelImplementation", libs.level.rule.noCatchThrowable)
                add("levelImplementation", libs.level.rule.noDivByZero)
                add("levelImplementation", libs.level.rule.requireAndCheck)
            }

            extensions.configure<LevelExtension>("level") {
                rules {
                    enable(NoSwallowCancellationRule.noSwallowCancellation)
                    enable(NoGlobalScopeRule.noGlobalScope)
                    enable(NonCancellableCleanupRule.nonCancellableCleanup)
                    enable(NoCatchThrowableRule.noCatchThrowable)
                    enable(NoDivByZeroRule.noDivByZero)
                    enable(RequireAndCheckRule.requireAndCheck)
                }
            }
        }
    }
    plugins.withId("org.jetbrains.kotlin.multiplatform") { attachLevel() }
    plugins.withId("org.jetbrains.kotlin.jvm") { attachLevel() }
}

// 模块清单只有一份（gradle/storm-modules.txt），这里只读，不再重复列举。
// The module list lives in gradle/storm-modules.txt; nothing is enumerated here.
private data class ModuleSpec(val name: String, val publishable: Boolean)

private val moduleSpecs: List<ModuleSpec> = file("gradle/storm-modules.txt").readLines()
    .map { it.substringBefore('#').trim() }
    .filter { it.isNotEmpty() }
    .map { line ->
        val tokens = line.split(Regex("\\s+"))
        ModuleSpec(name = tokens.first(), publishable = "--no-publish" !in tokens)
    }

val publishableModules: Set<String> = moduleSpecs.filter { it.publishable }.map { it.name }.toSet()

// 发布版本取 tag；本地构建回退到 0.0.0。
val releaseVersion =
    providers.gradleProperty("releaseVersion").orNull
        ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
            ?.takeIf { providers.environmentVariable("GITHUB_REF_TYPE").orNull == "tag" && it.startsWith("v") }
            ?.removePrefix("v")
        ?: providers.environmentVariable("CNB_BRANCH").orNull
            ?.takeIf { providers.environmentVariable("CNB_IS_TAG").orNull == "true" && it.startsWith("v") }
            ?.removePrefix("v")
        ?: "0.0.0"

allprojects {
    group = "com.zxhhyj"
    version = releaseVersion
}

// 每个模块一个聚合入口；CI 只调这些，不再逐条枚举 Gradle 任务。
// Per-module aggregate entry points so CI never enumerates tasks.
configure(subprojects) {
    tasks.register("checkModule") {
        group = "verification"
        description = "Runs this module's JVM tests and Android variant when it has them."
        dependsOn(
            tasks.matching {
                it.name == "jvmTest" || it.name == "test" || it.name == "compileKotlin" ||
                    it.name == "assembleAndroidMain"
            },
        )
    }
}

tasks.register("checkAll") {
    group = "verification"
    description = "Builds and tests every module in gradle/storm-modules.txt."
    dependsOn(moduleSpecs.map { ":${it.name}:checkModule" })
}

/**
 * 校验 Markdown 里的相对链接是否指向真实文件（README 与各模块 Markdown）。
 * Only local relative links are checked; `http(s)://`、`mailto:`、纯 `#anchor` 跳过。
 */
tasks.register("checkDocLinks") {
    group = "verification"
    description = "Fails when a relative Markdown link points at a file that does not exist."

    val rootDir = layout.projectDirectory.asFile
    val skippedDirs = setOf("build", ".gradle", ".kotlin", ".git")
    val markdownLink = Regex("""\]\(([^)\s]+)\)""")

    doLast {
        val missing = mutableListOf<String>()
        var fileCount = 0
        var linkCount = 0

        rootDir.walkTopDown()
            .onEnter { it.name !in skippedDirs }
            .filter { it.isFile && it.extension == "md" }
            .forEach { file ->
                fileCount++
                file.readLines().forEachIndexed { index, line ->
                    for (match in markdownLink.findAll(line)) {
                        val target = match.groupValues[1]
                        if (target.startsWith("http://") || target.startsWith("https://") ||
                            target.startsWith("mailto:") || target.startsWith("#")
                        ) {
                            continue
                        }
                        val path = target.substringBefore('#')
                        if (path.isEmpty()) continue
                        linkCount++
                        if (!File(file.parentFile, path).normalize().exists()) {
                            missing += "${file.relativeTo(rootDir)}:${index + 1} -> $target"
                        }
                    }
                }
            }

        if (missing.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Broken relative links ($fileCount files scanned, $linkCount links):")
                    missing.forEach { appendLine("  $it") }
                },
            )
        }
        println("checkDocLinks: $fileCount Markdown files, $linkCount relative links, 0 missing")
    }
}

tasks.register("printPublishableModules") {
    group = "help"
    description = "Prints publishable module names (one per line) for CI scripts."
    doLast {
        publishableModules.sorted().forEach { println(it) }
    }
}

// 发布目标：默认走 Maven Central（需要签名密钥）。
// 传入 -PpublishRepoUrl/…User/…Pass 时改为发布到指定仓库（例如 CNB Maven），
// 此时不做签名，因为自建仓库不需要，CI 上也没有密钥。
val publishRepoUrl: String? = providers.gradleProperty("publishRepoUrl").orNull
val publishRepoUser: String? = providers.gradleProperty("publishRepoUser").orNull
val publishRepoPass: String? = providers.gradleProperty("publishRepoPass").orNull
val stagingRepository = providers.gradleProperty("stagingRepository").map { rootProject.file(it) }.orNull
require(stagingRepository == null || publishRepoUrl == null) { "Choose local staging or a remote publication repository, not both." }

if (publishRepoUrl != null) {
    tasks.register("publishReleaseArtifacts") {
        group = "publishing"
        description = "Publishes every publication of the declared release modules."
        for (module in publishableModules) dependsOn(":$module:publishAllPublicationsToZxhhyjRepository")
    }
}

if (stagingRepository != null) {
    tasks.register("stageJvmArtifacts") {
        group = "publishing"
        description = "Stages all JVM-facing modules and their multiplatform metadata."
        // 只依赖真实存在的发布任务：wasm-only 模块（storm-driver-sqljs）没有 JVM 发布。
        // Depend on publications that actually exist; wasm-only modules have no JVM one.
        val jvmPublications = setOf(
            "publishJvmPublicationToStagingRepository",
            "publishMavenPublicationToStagingRepository",
            "publishKotlinMultiplatformPublicationToStagingRepository",
        )
        for (module in publishableModules - "storm-driver-android-sqlite") {
            dependsOn(project(":$module").tasks.matching { it.name in jvmPublications })
        }
    }
    tasks.register("stageReleaseArtifacts") {
        group = "publishing"
        description = "Stages every publication of the declared release modules."
        for (module in publishableModules) dependsOn(":$module:publishAllPublicationsToStagingRepository")
    }
}

configure(subprojects.filter { it.name in publishableModules }) {
    apply(plugin = "org.jetbrains.dokka")
    apply(plugin = "com.vanniktech.maven.publish")

    configure<MavenPublishBaseExtension> {
        if (publishRepoUrl == null && stagingRepository == null) {
            publishToMavenCentral()
            signAllPublications()
        }

        coordinates(group.toString(), project.name, version.toString())

        pom {
            name = project.name
            description =
                "A type-safe Kotlin Multiplatform SQL DSL with SQLite, PostgreSQL and MySQL/MariaDB drivers, transactions and schema management."
            inceptionYear = "2024"
            url = "https://github.com/winlean/storm-multiplatform"
            licenses {
                license {
                    name = "MIT License"
                    url = "https://opensource.org/licenses/MIT"
                }
            }
            organization {
                name = "zxhhyj"
            }
            developers {
                developer {
                    id = "zxhhyj"
                    name = "zxhhyj"
                    organization = "zxhhyj"
                }
            }
            scm {
                url = "https://github.com/winlean/storm-multiplatform"
                connection = "scm:git:https://github.com/winlean/storm-multiplatform.git"
                developerConnection = "scm:git:ssh://git@github.com/winlean/storm-multiplatform.git"
            }
            issueManagement {
                system = "GitHub"
                url = "https://github.com/winlean/storm-multiplatform/issues"
            }
        }
    }

    if (stagingRepository != null) {
        configure<PublishingExtension> {
            repositories {
                maven {
                    name = "staging"
                    url = stagingRepository.toURI()
                }
            }
        }
    }

    if (publishRepoUrl != null) {
        configure<PublishingExtension> {
            repositories {
                maven {
                    name = "zxhhyj"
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
}