plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.vanniktech.mavenPublish)
}

// Group and version come from the root build file.
// Named after the artifactId, since Kotlin otherwise names the JVM module and KLIB after the project.
base.archivesName = "kgit-ssh"

// Where a person has an ssh of their own to start. Phones and the web have none, so there is no target for them.
kotlin {
    jvmToolchain(libs.versions.javaVersion.get().toInt())

    jvm()

    // posix_spawn, which Kotlin/Native's Apple platform libraries leave out; Linux's have it.
    macosArm64().compilations.getByName("main").cinterops.create("spawn")
    linuxX64()
    linuxArm64()
    mingwX64()

    compilerOptions {
        optIn.add("kotlin.concurrent.atomics.ExperimentalAtomicApi")
    }

    sourceSets {
        commonMain.dependencies {
            // An api dependency: InstalledSsh is a GitSsh. It brings coroutines, and nothing else is used.
            api(project(":core"))
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.jetbrains.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

// A clone larger than the memory it is given, in a JVM of its own with little.
tasks.register<Test>("jvmLargeTest") {
    group = "verification"
    description = "Clones a repository larger than the heap the test is given, over SSH."
    val test = kotlin.jvm().compilations["test"]
    testClassesDirs = test.output.classesDirs
    classpath = files(test.output.allOutputs, test.runtimeDependencyFiles)
    maxHeapSize = "96m"
    environment("KGIT_LARGE", "256")
    filter { includeTestsMatching("*LargeCloneTest*") }
}

mavenPublishing {
    coordinates(group.toString(), "kgit-ssh", version.toString())

    // The licence, developers and the rest of the POM come from the root build file.
    pom {
        name = "kgit-ssh"
        description =
            "SSH for kgit on desktops: connects to git servers by starting the ssh program already installed, with the " +
                    "person's own keys, agent, settings and known hosts."
    }
}
