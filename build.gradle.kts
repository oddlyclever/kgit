import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.kotlin.dsl.the
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootExtension
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootExtension
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin
import org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension
import org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootExtension

plugins {
    alias(libs.plugins.multiplatformLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.vanniktech.mavenPublish) apply false
    // Only :lfs, whose servers speak JSON.
    alias(libs.plugins.kotlinSerialization) apply false
}

// What every module shares. Each keeps only what is its own: its targets, its dependencies, and its artifact's name and
// description. The group is not given to this project itself: Gradle would then take it for `com.oddlyclever.kgit:kgit`
// in a build that includes this one, which is what `:core` is published as.
val kgitGroup = "com.oddlyclever.kgit"
val kgitVersion = libs.versions.versionName.get()
val repository = "github.com/oddlyclever/kgit"
val licence = layout.projectDirectory.file("LICENSE")
val notice = layout.projectDirectory.file("NOTICE")

subprojects {
    group = kgitGroup
    version = kgitVersion

    // The licence and the notices travel with every jar, the sources beside each klib included, since a klib cannot
    // carry them. A module derived from other works has a NOTICE of its own, which goes instead of the project's.
    // org.gradle.jvm.tasks.Jar, not the default Jar of a build script: that is a subclass, and misses Kotlin's jars.
    val ownNotice = layout.projectDirectory.file("NOTICE")
    val notices = if (ownNotice.asFile.exists()) ownNotice else notice
    tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
        metaInf {
            from(licence)
            from(notices)
        }
    }

    // Ships each module's agent skill in every sources jar, where a consumer's tooling reads it.
    val skills = layout.projectDirectory.dir("src/commonMain/skills")
    tasks.withType<org.gradle.jvm.tasks.Jar>().matching { it.name == "sourcesJar" || it.name.endsWith("SourcesJar") }.configureEach {
        from(skills) {
            include("*/SKILL.md", "*/references/**", "*/assets/**")
            into("commonMain/skills")
        }
    }

    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            // Central is a target, and artifacts are signed, only when the project's signing key is passed in, as the
            // publish workflow does (ORG_GRADLE_PROJECT_signingInMemoryKey). A `signing.*` key or a Central token that
            // a developer keeps in ~/.gradle/gradle.properties for other projects is therefore never used by accident,
            // and `publishToMavenLocal` stays unsigned.
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                // Releases the deployment as soon as Central has validated it. A released version can't be withdrawn.
                publishToMavenCentral(automaticRelease = true)
                signAllPublications()
            }
            pom {
                inceptionYear = "2026"
                url = "https://$repository"
                licenses {
                    license {
                        name = "The Apache License, Version 2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0"
                        distribution = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                    }
                }
                developers {
                    developer {
                        id = "bpappin"
                        name = "bpappin"
                        url = "https://github.com/bpappin"
                    }
                }
                scm {
                    url = "https://$repository"
                    connection = "scm:git:https://$repository.git"
                    developerConnection = "scm:git:ssh://git@$repository.git"
                }
            }
        }
    }
}

rootProject.plugins.withType<YarnPlugin> {
    rootProject.the<YarnRootExtension>().apply {
        lockFileDirectory = project.rootDir.resolve("gradle/kotlin-js-store")
        yarnLockMismatchReport = org.jetbrains.kotlin.gradle.targets.js.yarn.YarnLockMismatchReport.WARNING
        reportNewYarnLock = false
        yarnLockAutoReplace = true
    }
}

// The wasmJs npm dependencies' lock, beside the JS one rather than in a kotlin-js-store at the repository root.
rootProject.plugins.withType<WasmYarnPlugin> {
    rootProject.the<WasmYarnRootExtension>().apply {
        lockFileDirectory = project.rootDir.resolve("gradle/kotlin-js-store/wasm")
        yarnLockMismatchReport = org.jetbrains.kotlin.gradle.targets.js.yarn.YarnLockMismatchReport.WARNING
        reportNewYarnLock = false
        yarnLockAutoReplace = true
    }
}

// webpack for the browser tests and bundles, overriding the 5.108.1 that Kotlin 2.4.20 ships. That version rewrites
// the uses of an aliased `import.meta` (`const m = import.meta`) but leaves the `import.meta` in the declaration, so a
// classic-script bundle containing one fails to parse and the browser runs no tests at all. kotlinx-io's wasm Node.js
// support has exactly that line. Fixed in the catalog version. Remove once Kotlin's own tooling ships a webpack that is.
rootProject.plugins.withType<NodeJsRootPlugin> {
    rootProject.the<NodeJsRootExtension>().versions.webpack.version = libs.versions.webpack.get()
}
rootProject.plugins.withType<WasmNodeJsRootPlugin> {
    rootProject.the<WasmNodeJsRootExtension>().versions.webpack.version = libs.versions.webpack.get()
}
