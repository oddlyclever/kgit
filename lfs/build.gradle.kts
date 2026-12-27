import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.multiplatformLibrary)
    alias(libs.plugins.vanniktech.mavenPublish)
}

// Group and version come from the root build file.
// Named after the artifactId, since Kotlin otherwise names the JVM module and KLIB after the project.
base.archivesName = "kgit-lfs"

// Every target kgit itself has.
kotlin {
    jvmToolchain(libs.versions.javaVersion.get().toInt())

    jvm()

    android {
        namespace = "com.oddlyclever.kgit.lfs"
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
        commonMain.dependencies {
            // An api dependency: Lfs is a GitFilter. It brings coroutines, and reaches servers for this module.
            api(project(":core"))
            // An LFS server is asked, and answers, in JSON.
            implementation(libs.jetbrains.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.jetbrains.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmTest.dependencies {
            implementation(libs.ktor.client.cio)
        }
    }
}

// Files larger than the memory it is given, in a JVM of its own with little.
tasks.register<Test>("jvmLargeTest") {
    group = "verification"
    description = "Stages, checks out, uploads and downloads a file larger than the heap the test is given."
    val test = kotlin.jvm().compilations["test"]
    testClassesDirs = test.output.classesDirs
    classpath = files(test.output.allOutputs, test.runtimeDependencyFiles)
    maxHeapSize = "96m"
    environment("KGIT_LARGE", "512")
    filter { includeTestsMatching("*LargeFileTest*") }
}

mavenPublishing {
    coordinates(group.toString(), "kgit-lfs", version.toString())

    // The licence, developers and the rest of the POM come from the root build file.
    pom {
        name = "kgit-lfs"
        description =
            "Git LFS for kgit: large files checked out as themselves and stored as pointers, on every target, in the " +
                    "folders git-lfs uses."
    }
}

// JS and wasm name their KLIB after the Gradle project, `lfs`; name it after the artifactId instead, as native and the
// JVM already are, so its unique name stays what consumers resolve.
val klibName = "$group:${base.archivesName.get()}"
kotlin.targets.withType<org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget>().configureEach {
    compilations.named("main") {
        compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xir-module-name=$klibName") }
    }
}
