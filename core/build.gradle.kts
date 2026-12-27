import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.multiplatformLibrary)
    alias(libs.plugins.vanniktech.mavenPublish)
}

// Group and version come from the root build file.
// Named after the artifactId, since Kotlin otherwise names the JVM module and KLIB after the project.
base.archivesName = "kgit"

kotlin {
    jvmToolchain(libs.versions.javaVersion.get().toInt())

    jvm()

    android {
        namespace = "com.oddlyclever.kgit"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()

        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(libs.versions.javaVersion.get()))
        }

        withHostTest {}
        // On a device too: files are read through java.io there, on a file system the host does not have.
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
    }

    js {
        browser()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
    }

    iosArm64()
    iosSimulatorArm64()

    // No macosX64: Kotlin is retiring it.
    macosArm64()
    linuxX64()
    linuxArm64()
    mingwX64()

    sourceSets {
        commonMain {
            dependencies {
                // History is a Flow, and every call that may take time suspends.
                api(libs.jetbrains.kotlinx.coroutines.core)
                // Cloning and fetching use the application's own client.
                api(libs.ktor.client.core)
                // git's bitmap indexes are EWAH-compressed, as :ewah writes and reads them.
                implementation(project(":ewah"))
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.jetbrains.kotlinx.coroutines.test)
                implementation(libs.ktor.client.mock)
            }
        }
        // Each target's tests reach the test server with an engine of its own.
        jvmTest {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
        getByName("androidHostTest") {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
        getByName("androidDeviceTest") {
            dependencies {
                implementation(libs.androidx.test.runner)
                implementation(libs.ktor.client.cio)
            }
        }
        appleTest {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        linuxTest {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
        mingwTest {
            dependencies {
                implementation(libs.ktor.client.winhttp)
            }
        }
        webTest {
            dependencies {
                implementation(libs.ktor.client.js)
            }
        }
    }
}

// The tests of every target but the JVM's reach a server of git's own through this address, given when they are built:
// KGIT_TEST_SERVER=http://localhost:8765, with `testServer` running. Without it, they pass over what needs a server.
val testServerSource = layout.buildDirectory.dir("generated/testServer")
val writeTestServer by tasks.registering {
    val address = providers.environmentVariable("KGIT_TEST_SERVER").orElse("")
    val output = testServerSource
    inputs.property("address", address)
    outputs.dir(output)
    doLast {
        val file = output.get().file("com/oddlyclever/kgit/fixtures/TestServer.kt").asFile
        file.parentFile.mkdirs()
        val value = address.get().takeIf(String::isNotBlank)?.let { "\"$it\"" } ?: "null"
        file.writeText("package com.oddlyclever.kgit.fixtures\n\n/** Where the test server is, from KGIT_TEST_SERVER when the tests were built. */\ninternal val configuredTestServer: String? = $value\n")
    }
}
kotlin.sourceSets.commonTest { kotlin.srcDir(writeTestServer) }

// Serves test repositories with git's own http-backend, for the tests of the targets that cannot start it themselves.
tasks.register<JavaExec>("testServer") {
    group = "verification"
    description = "Serves kgit's test repositories with git http-backend on port 8765, until stopped."
    val test = kotlin.jvm().compilations["test"]
    classpath = files(test.output.allOutputs, test.runtimeDependencyFiles)
    mainClass = "com.oddlyclever.kgit.server.GitServerKt"
}

// A clone larger than the memory it is given, in a JVM of its own with little.
tasks.register<Test>("jvmLargeTest") {
    group = "verification"
    description = "Clones a repository larger than the heap the test is given."
    val test = kotlin.jvm().compilations["test"]
    testClassesDirs = test.output.classesDirs
    classpath = files(test.output.allOutputs, test.runtimeDependencyFiles)
    maxHeapSize = "96m"
    environment("KGIT_LARGE", "256")
    filter { includeTestsMatching("*LargeCloneTest*") }
}

mavenPublishing {
    coordinates(group.toString(), "kgit", version.toString())

    // The licence, developers and the rest of the POM come from the root build file.
    pom {
        name = "kgit"
        description =
            "git for applications that carry it with them: clone, read, change, merge and push repositories in " +
                    "Kotlin, on every target, with no git installed."
    }
}

// JS and wasm name their KLIB after the Gradle project, `core`; name it after the artifactId instead, as native and the
// JVM already are, so its unique name stays what consumers resolve.
val klibName = "$group:${base.archivesName.get()}"
kotlin.targets.withType<org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget>().configureEach {
    compilations.named("main") {
        compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xir-module-name=$klibName") }
    }
}
