<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/kgit-logo-dark.png">
    <img src="docs/images/kgit-logo.png" alt="kgit" width="300">
  </picture>
</h1>

<p align="center"><strong>Git for Kotlin Multiplatform</strong><br>JVM · Android · iOS · macOS · Linux · Windows · JS · wasmJs</p>

git for applications that carry it with them: repositories cloned, fetched, read, changed and pushed in Kotlin, the same on every target, with no git installed beside the application and no native library inside it. It works with git's own repositories, in the folders git keeps them in, so git and kgit can take turns in one.

```kotlin
val network = GitNetwork(httpClient) { host -> if (host == "example.com") GitCredentials("someone", token) else null }
val repository = Repository.clone(
    "https://example.com/acme/notes.git", "/home/someone/notes", network,
    options = CloneOptions(checkout = true),
)

// The application writes /home/someone/notes/today.md, and then:
repository.index.stage("today.md")
repository.commits.create("Add today's notes", author = Person("A. Author", "author@example.com", Clock.System.now()))
repository.push()
```

**kgit is new.** 0.1.1 is its first release, and its API may still change before 1.0.

## Modules

Each is an artifact in the group `com.oddlyclever.kgit`, all released together at one version, and each module's README is its manual.

| Module | Artifact | What it is |
|---|---|---|
| [core](core) | `kgit` | Opens a repository, or clones one over HTTPS or SSH, whole, one branch, partial or shallow, and fetches into it; reads its files, branches, tags and history; gives the status of its working tree, stages, checks out and restores, shows differences, commits, branches and tags, merges, rebases and pulls, and pushes; from disk, memory or a browser's private storage |
| [ssh](ssh) | `kgit-ssh` | Connects kgit to SSH servers on a desktop by starting the `ssh` already installed, with the person's own keys, agent, settings and known hosts; macOS, Linux and Windows, natively and on the JVM |
| [lfs](lfs) | `kgit-lfs` | Git LFS: large files checked out as themselves and stored as pointers, downloaded on checkout and uploaded before a push, with the servers and in the folders `git-lfs` uses, on every target |
| [ewah](ewah) | `kgit-ewah` | EWAH compressed bitmaps, which git's bitmap indexes are made of: a port of JavaEWAH. kgit brings it; use it by itself for large sets of integers |

## Using it

From Maven Central:

```kotlin
implementation("com.oddlyclever.kgit:kgit:0.1.1")
// And those of the others an application wants, at the same version:
implementation("com.oddlyclever.kgit:kgit-ssh:0.1.1")
implementation("com.oddlyclever.kgit:kgit-lfs:0.1.1")
```

`kgit` brings `kgit-ewah` itself.

On native, JS and Wasm that needs Kotlin 2.5 or later: each module's klibs for those targets are published as one Kotlin Archive, which earlier versions cannot read. The JVM and Android have no such floor.

Or from source, as an included build. Gradle has to be told which project stands for which artifact, since it knows the projects by their folders:

```kotlin
// settings.gradle.kts
includeBuild("../kgit") {
    dependencySubstitution {
        substitute(module("com.oddlyclever.kgit:kgit")).using(project(":core"))
        substitute(module("com.oddlyclever.kgit:kgit-ssh")).using(project(":ssh"))
        substitute(module("com.oddlyclever.kgit:kgit-lfs")).using(project(":lfs"))
        substitute(module("com.oddlyclever.kgit:kgit-ewah")).using(project(":ewah"))
    }
}
```

Every module ships an [Agent Skill](https://agentskills.io/specification) in its sources jars, for the coding agents of projects that depend on it.

## How it compares

- **With starting `git`:** nothing has to be installed, and it works where no program can be started, on phones and in browsers. git is faster on large repositories.
- **With [JGit](https://github.com/eclipse-jgit/jgit):** JGit is mature, and runs on the JVM only. kgit is not a port of it.
- **With [libgit2](https://github.com/libgit2/libgit2):** libgit2 is C, to be built for each platform and bound to Kotlin on each. kgit is common Kotlin.

[docs/design.md](docs/design.md) has the decisions behind it, and where it differs from git on purpose.

## Building it

`./gradlew check` compiles every target and runs the tests this machine can run. The Apple targets need a Mac. The tests compare kgit with git itself, so `git` has to be installed; those for LFS use `git-lfs` where it is.

## Licence

The [Apache License 2.0](LICENSE). Two modules hold work derived from others', under licences that go with it: see [`core/NOTICE`](core/NOTICE) and [`ewah/NOTICE`](ewah/NOTICE). git is a trademark of the Software Freedom Conservancy, and kgit is no part of that project.
