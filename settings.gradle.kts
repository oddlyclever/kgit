rootProject.name = "kgit"

// No mavenLocal(): everything must resolve from public repositories, so a build that passes here passes for anyone.
pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

// kgit: git itself, in Kotlin, for an application to carry with it.
include(":core")
// kgit-ssh: SSH by the ssh program already installed. Desktops only: phones and the web have none to start.
include(":ssh")
// kgit-lfs: Git LFS, on every target kgit has.
include(":lfs")
// kgit-ewah: the compressed bitmaps git's bitmap indexes are made of.
include(":ewah")
