import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.multiplatformLibrary)
    alias(libs.plugins.vanniktech.mavenPublish)
}

// Group and version come from the root build file.
// Named after the artifactId, since Kotlin otherwise names the JVM module and KLIB after the project.
base.archivesName = "kgit-ewah"

// EWAH compressed bitmaps: a port of JavaEWAH to common Kotlin, writing and reading the same serialised bytes.
// It depends on nothing beyond the standard library.
kotlin {
    jvmToolchain(libs.versions.javaVersion.get().toInt())

    jvm()

    android {
        namespace = "com.oddlyclever.kgit.ewah"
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

    // Desktop native, for command-line tools and native desktop apps. No macosX64: Kotlin is retiring it.
    macosArm64()
    linuxX64()
    linuxArm64()
    mingwX64()

    sourceSets {
        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }
    }
}

mavenPublishing {
    coordinates(group.toString(), "kgit-ewah", version.toString())

    // The licence, developers and the rest of the POM come from the root build file.
    pom {
        name = "kgit-ewah"
        description =
            "EWAH compressed bitmaps for Kotlin Multiplatform, as git's bitmap indexes hold them: a port of JavaEWAH " +
                    "with the same serialised format."
    }
}

// JS and wasm name their KLIB after the Gradle project, `ewah`; name it after the artifactId instead, as native and the
// JVM already are, so its unique name stays what consumers resolve.
val klibName = "$group:${base.archivesName.get()}"
kotlin.targets.withType<org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget>().configureEach {
    compilations.named("main") {
        compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xir-module-name=$klibName") }
    }
}
