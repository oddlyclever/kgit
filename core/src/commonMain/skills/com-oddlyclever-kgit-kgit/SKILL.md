---
name: com-oddlyclever-kgit-kgit
description: >-
  Clone, fetch, push and read a git repository from inside an app, with no
  git installed and no native library: clone from GitHub, GitLab or any git
  server over HTTPS or SSH, a partial clone that downloads each file
  only when it is opened, a shallow clone of only the recent commits that
  works offline, push branches and tags, show a folder's or file's history,
  read a file as it was in any commit. Kotlin Multiplatform on the JVM,
  Android, iOS, desktop native and in the browser, from disk, memory or
  OPFS, through the app's own Ktor HttpClient. Use instead of running git
  clone, log or push in a process, parsing .git by hand, or wrapping jgit,
  libgit2 or isomorphic-git. Safe on a repository or server from someone
  else. Status, staging, checkout and restore of a working tree, as git
  status, add, checkout and restore; diffs with renames and hunks; commits,
  branches, tags, stash, merge, pull, rebase, cherry-pick, revert and
  submodules,
  conflicts as git leaves them, resolved by a pluggable resolver or
  agent; gc.
license: Apache-2.0
compatibility: Native, JS and Wasm callers need Kotlin 2.5 or later; JVM and Android callers do not.
metadata:
  version: "0.1.0"
  repository: https://github.com/oddlyclever/kgit
---

# kgit

`com.oddlyclever.kgit:kgit`, package `com.oddlyclever.kgit`.

On native, JS and Wasm it needs Kotlin 2.5 or later: the klibs for those targets are published as one Kotlin Archive, which earlier Kotlin does not read. The JVM and Android artifacts have no such floor.

## What it solves

An app wants to show or use what is in a git repository, and there is no git to run: never on iOS or in a browser, and not to be relied on elsewhere. This opens the repository git made, in the folder git keeps it in, and answers the everyday questions: what branch is this, what happened lately, who changed this file and when, what did it say in version 1.0.

## How it is meant to be used

Open, ask the part that answers, close:

```kotlin
val repository = Repository.open("/home/someone/notes")     // or Repository.find(path) from anywhere inside it
val commit = repository.resolve("main~2")                    // as git rev-parse reads it: HEAD^2, v1^{commit}, @{u}, :/fix

repository.history.from(commit, limit = 20).collect { println("${it.id.abbreviated()} ${it.subject}") }
repository.history.from(commit, path = "docs/guide.md").collect { /* only what changed that file */ }

for (entry in repository.files.list(commit, "docs")) println("${entry.mode} ${entry.name}")
val text = repository.files.read(commit, "docs/guide.md").text()
repository.close()
```

What is checked out is one of three things, and all three happen in ordinary repositories:

```kotlin
when (val head = repository.references.head()) {
    is Head.Branch -> head.shortName      // and head.id
    is Head.Detached -> head.id           // a commit and no branch
    is Head.Unborn -> head.shortName      // a new repository: no commit yet, so no id
}
```

In a browser, say where the repository is:

```kotlin
Repository.open("/notes", BrowserStorage())   // the site's origin-private file system
```

Cloning takes the app's own Ktor client, and credentials only when a server asks for them:

```kotlin
val network = GitNetwork(httpClient) { host -> if (host == "github.com") GitCredentials("x", token) else null }
val repository = Repository.clone(
    "https://github.com/owner/repo.git", path, network,
    options = CloneOptions(contents = Contents.WhenOpened),   // partial: files arrive as they are read
) { progress -> show(progress.objectsReceived, progress.objects) }

repository.fetch().updates          // later: what moved, as ReferenceUpdate(name, before, after, kind)
repository.fetch(prune = true)      // also removes remote branches the server deleted: UpdateKind.Pruned
repository.files.isOnDevice(commit, "big.bin")   // whether reading it would need the network

// Shallow: the last 10 commits of each branch, every file of them on the device.
val synced = Repository.clone(url, path, network, options = CloneOptions(depth = Depth.Commits(10), singleBranch = true))
synced.deepen(10)                    // ten more before where it stops
synced.fetch(depth = Depth.Whole)    // all of it: no longer shallow
```

Status and staging, with git's own index:

```kotlin
val status = repository.index.status()          // what git status says, renames not looked for
status.files                                    // FileStatus(path, staged, unstaged) as Change values
repository.index.stage("notes/today.md")        // git add --all for the path; a directory stages what is in it
repository.index.unstage("notes/today.md")      // git restore --staged
repository.checkout.switchTo("main")            // git checkout; a tag or commit detaches HEAD
repository.checkout.restore("notes/today.md")   // git restore, from the index; from = commit for both
val changed = repository.differences.between(parent, commit)   // or staged(), unstaged()
repository.differences.lines(changed.first()).hunks             // Hunk(header, lines), as git diff shows them
repository.differences.patch(changed)                           // git's patch text
repository.differences.lines(file, algorithm = DiffAlgorithm.Histogram)   // git diff --histogram; else diff.algorithm, else Myers
repository.differences.between(parent, commit, copies = CopyDetection.All) // git diff -C -C: DifferenceKind.Copied
repository.differences.words(file).hunks.map { it.porcelain }              // git diff --word-diff=porcelain
repository.commits.create("Message", author = Person(name, email, Clock.System.now()))
repository.branches.create("topic"); repository.tags.create("v1.0", commit.id, "Version 1.0", me)
```

Merging and pulling, conflicts given back as data:

```kotlin
when (val result = repository.merges.merge("topic")) {             // or repository.pull().merge
    is MergeResult.Conflicted -> result.conflicts.forEach { c ->       // c.kind, c.base, c.ours, c.theirs, c.hunks
        writeResolution(c.path); repository.index.stage(c.path)
    }
    else -> {}                                                       // UpToDate, FastForwarded, Merged, Staged
}
repository.commits.create("Merge branch 'topic'", author = me)       // finishes the merge in progress
repository.merges.abort()                                            // or git merge --abort
```

Pushing, each reference reported rather than thrown:

```kotlin
val result = repository.push()                                     // HEAD's branch, to the same name on origin
repository.push(Push.branch("topic"), Push.tag("v1.0"), Push.delete("refs/heads/old"))
repository.push(Push.branch("main", force = true))                 // --force-with-lease, never a blind force
result.references.filterNot { it.isAccepted }.forEach { println("${it.name}: ${it.status} ${it.reason}") }
```

Linked worktrees, in git's own shape, so git and kgit share them:

```kotlin
val task = repository.worktrees.add("/work/task-12", newBranch = "task-12", person = me)
repository.worktrees.remove(task.path)                             // refused with changes unless discardChanges
repository.branches.delete("task-12", force = true)                // remove never touches the branch; delete refuses it while any worktree has it checked out
```

## Invariants and traps

**`diff.algorithm` is the repository's own.** kgit reads the repository's `config`, never the person's `~/.gitconfig`, so a histogram set there does not reach kgit: pass `algorithm =` to `lines` or `patch`.

**A tag's id is usually not a commit's.** `references.tags()` gives an annotated tag's own id, so comparing it with a commit's never matches. `objects.commit(id)` follows it to the commit; `history.from` and everything in `files` do so by themselves.

**A clone has nothing checked out unless asked.** Without `CloneOptions(checkout = true)` it is `git clone --no-checkout`: read files with `files.read(commit, path)`, never from the directory, which holds only `.git`. Nor does it begin a reflog unless `CloneOptions(person = ...)` names who cloned.

**Checking out refuses to lose work.** A change in the way is `GitFailure.Conflict` naming the paths, with nothing changed; `switchTo(target, discardChanges = true)` is `--force`. A remote branch's name alone, `topic`, makes a local branch following `origin/topic`, as `git switch` does.

**A partial clone needs its network when it is opened again.** `Repository.open(path)` alone reads history and lists folders, and a file not read before fails with `GitFailure.Network`. Pass `network =` to `open`. `isOnDevice` never fetches.

**A shallow clone's history ends where it was cut.** `history.from` stops at those commits as if they had no parents, and `fetch()` keeps the cut where it was, as `git fetch` does, so history grows as commits arrive; pass `depth =` to cut it afresh. `Depth.Commits` does not imply `singleBranch`, unlike git's `--depth`. Choose shallow to keep files usable offline, and partial to browse a large repository's whole history.

**A changed size is a change, as git counts it.** A file rewritten with CRLF where git would store LF shows as modified in `status()`, as it does in `git status`, until it is staged. Line endings are converted when staging, by `core.autocrlf` and `.gitattributes`.

**A commit message is stored as given,** as `git commit-tree` stores it: kgit adds only a final newline, so trim blank lines and trailing spaces first if the app wants git's tidying. `Person` takes the time; for the same inputs the id is git's.

**A patch does not carry binary files.** `patch()` names them, as `git diff` without `--binary` does; `git apply` takes the rest. Hunks match `git diff`; only on a very large file changed throughout can git place one differently.

**A filter's program is not run; give a `GitFilter` for it.** `Repository.open`, `find` and `clone` take `filters`, each doing the work of the filter of its `name` in `.gitattributes`. For Git LFS that is `Lfs()`, in `com.oddlyclever.kgit:kgit-lfs`, package `com.oddlyclever.kgit.lfs`, which also downloads the large files on checkout and uploads them before a push. A filter of your own that needs a server uses `beforeCheckout`, `beforePush` and `FilteredRepository.requests`, not a client of its own. Without one, a file under a filter, `filter=lfs` or one that encrypts, is checked out as it is stored, an LFS file as its pointer, and can show as modified. Staging or stashing one that is new or changed is `GitFailure.Unsupported`, naming the files, and nothing is staged: stage the other paths by name, or tell the person. `repository.skippedFilters = setOf("tidy")` stores a filter's files as they are; never set it for `lfs` or a filter that encrypts, which would put the large file or the secret in the history.

**In a browser, cloning needs a proxy**, `GitNetwork(client, proxy = { url -> ... })`: git hosts do not allow a page's requests, and the browser refuses them. Without one the failure is `GitFailure.Network`, whose message says so.

**A merge commit needs a committer.** `MergeOptions(committer = ...)`, or `user.name` and `user.email` in the repository's own config; without either, `merge` and `pull` throw `IllegalArgumentException`, before writing anything, when there is a merge commit to make.

**A conflicted merge is finished by a commit, as with git.** `Conflicted` is a result, not an exception: resolve each file, `index.stage` it, then `commits.create`, which refuses with `Conflict` while any is left and makes the merge commit once none is. Until then `merges.inProgress()` is not null and another `merge` is refused. git can finish what kgit began, and the other way round.

**`-X ours` is not `-s ours`.** `StrategyOptions(favor = MergeFavor.Ours)` settles only the hunks that conflict and still takes the other side's other changes; `MergeOptions(strategy = MergeStrategy.Ours)` keeps this branch's files whole and records the merge. Strategy options are `StrategyOptions.parse(listOf("theirs"))` in git's spellings, and a `merge=<name>` driver is a `MergeDriver` function in `MergeOptions.drivers`, never a program run. Several branches are `merges.merge(listOf(...))`, an octopus.

**A resolver proposes; the application accepts.** `MergeOptions(resolver = ...)` or `merges.resolve(resolver)` returns `CheckedProposal`s and writes nothing: pass the ones wanted to `merges.accept`, which writes and stages them, then `commits.create`. A proposal that fails a check, two for one hunk, or a file with some hunks unproposed is `IllegalArgumentException` there. `RulesResolver` offers both orders when both sides added lines; choose one.

**A directory renamed on one side moves what the other side added in it.** By default, as git's `merge.directoryRenames=conflict`, the file is at its new path and the merge stops there, `AddedByUs` or `AddedByThem`, until it is staged; `MergeOptions(directoryRenames = DirectoryRenames.Follow)` moves it and goes on. A directory split evenly between several stops a merge as `Conflicted` with no conflicts, only a note: commit to finish it.

**`stash --patch` is data.** `stash.choices()` lists the changes git would ask about; pass the ones wanted as `push(chosen = ...)`, which refuses them together with `untracked` or `all`, as git does.

**A stash needs a person, and `apply` keeps it.** `stash.push(person = me)` or `user.name`/`user.email`, else `IllegalArgumentException`; it returns null when there is nothing to stash. `apply(n)` keeps the stash and `pop(n)` drops it only when clean. A conflict comes back as `StashApplied.Conflicted`, not an exception, with no merge to commit; changes in the way throw `Conflict` with nothing written. Positions count from the newest, as `stash@{0}`.

**A rebase takes its plan as data, never an editor.** `rebases.plan(upstream)` gives git's starting list of `RebaseStep.Pick`; change it to `Reword(id, message)`, `Edit`, `Squash`, `Fixup`, `Drop` or `Break` and pass `rebase(upstream, plan = ...)`. `RebaseResult.Stopped` is not an exception: stage the resolution and `rebases.proceed()`, or `skip()` or `abort()`. `HEAD` is detached until it finishes; `rebases.inProgress()` says so.

**A stopped cherry-pick or revert is a result, carried on by `picks.proceed()`.** `PickResult.Stopped` is a conflict to resolve and stage, or, when `empty`, a change the branch has already: `skip()` it, or ask for `PickOptions(empty = EmptyCommits.Keep)` or `Drop`. A merge commit needs `PickOptions(mainline = 1)`. Names are read as `resolve` reads them, `HEAD~1` included, plus `a..b` ranges.

**A sparse checkout leaves files out of the working tree, skip-worktree in the index.** `sparseCheckout.set(listOf("docs"))` keeps whole directories (cone mode); `cone = false` takes `.gitignore`-style patterns instead. A file left out is not deleted as far as `status` is concerned; read it with `files.read(commit, path)`, not from disk. A file with changes stays until they are gone: see `SparseCheckoutResult.left` and `reapply()`.

**Submodules are filled by `submodules.update`, or by recursion where asked.** A clone, `switchTo`, merge or pull records the commit a submodule should be at and leaves its folder as it was, empty after a plain clone, unless `switchTo(recurseSubmodules = true)`, `MergeOptions(recurseSubmodules = true)` or `submodule.recurse` asks; a merge recurses only when its option says, as git's merge never does; `CloneOptions(checkout = true, submodules = true)` or `submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true))` fills them, detached at the commit recorded. A relative address in `.gitmodules` is resolved against the repository's remote; anything not `https://`, SSH with a provider, or `http://` on this machine, is `Unsupported`, and a hostile name, path or update command is `Refused`, both before anything is written. `submodules.open(path)` gives the submodule's own `Repository`; close it.

**`pull` merges unless told to rebase.** `pull(rebase = PullRebase.Rebase)`, or `pull.rebase` / `branch.<name>.rebase`, rebases instead, and the result is then `PullResult.rebase` with `merge` null. It follows `branch.<name>.remote` and `.merge`, which a clone and `switchTo` of a remote branch set; a branch that follows nothing is `NotFound`.

**A rebase's `exec` runs nothing.** Give `RebaseOptions(exec = { command -> ... })`; a plan with `RebaseStep.Exec` and no function is `Refused` before anything is written.

**Housekeeping runs only when asked.** Loose objects and packs pile up as kgit stages, commits and fetches; `repository.housekeeping.run()` packs and prunes as `git gc` does, and `housekeeping.automatic = true` runs it after a fetch or commit past git's thresholds. It fails with `GitFailure.Storage` while git's own `gc` holds `gc.pid`. It first expires reflog entries as `git reflog expire --all` does, `gc.reflogExpire` 90 days and `gc.reflogExpireUnreachable` 30 unless set; `run(expireReflogs = false)` skips that. It keeps the deltas packs already store, as `git gc` does; `run(reuseDeltas = false)` or `run(aggressive = true)` finds every one afresh, `repack -f` and `gc --aggressive`, several times slower. Nothing a reference, a kept reflog entry or an index names is removed, and objects nothing reaches stay for `gc.pruneExpire`, two weeks. In a bare repository, or with `repack.writeBitmaps` true, it also writes a bitmap index git uses as its own, and a push then counts what the server lacks from the bitmaps instead of walking its history; housekeeping itself always walks, as git's `gc` does. Nothing needs a bitmap: a damaged or foreign one is passed over.

**A refused push is a result, not an exception.** `push` throws only when the whole push fails: no network, credentials, a pack the server could not take. A branch that is not a fast-forward, a stale lease or a server hook's refusal comes back as that reference's `PushStatus`, so check `result.isAccepted`. `force = true` is `--force-with-lease` against the remote branch here, `origin/main`: fetch first, or give `expected`. Destinations are whole names, `refs/heads/main`; `Push.branch` and `Push.tag` make them.

**SSH needs `GitNetwork(client, ssh = ...)`.** kgit runs no `ssh` and opens no socket. On a desktop, native or JVM, `InstalledSsh` in `com.oddlyclever.kgit:kgit-ssh`, package `com.oddlyclever.kgit.ssh`, does, with the person's own keys and settings; look there before writing one. A `GitSsh` is given a `GitSshRequest`, its host, port, user, command and environment, and returns a `GitSshConnection`: `read`, `write`, `end` and `close`, with `read` and `write` called at the same time, each suspending and ending when cancelled. The provider holds the key, must check the host key, and may throw `GitException(GitFailure.Credentials, ...)` itself. Without one, `git@host:path` and `ssh://` are `GitFailure.Unsupported`. Pass the request's fields to a library, or to a program as separate arguments, never in one string through a local shell. `core.sshCommand` and `GIT_SSH_COMMAND` are ignored.

**Otherwise only HTTPS.** Fetching speaks git's protocol version 2, and version 0 to a server that offers nothing newer; pushing speaks version 0, as git does. `http://` is refused unless it is this machine; a server without partial clones when `Contents.WhenOpened` is asked, or without shallow clones when a depth is, is `GitFailure.Unsupported`. `Contents.WhenOpenedIfOffered` falls back to a whole clone. A password in the URL is refused: give it through `GitNetwork`.

**Credentials are asked for every time.** kgit keeps them only for the one clone, fetch, push or read that asked, so the provider should read them from the app's own secure storage.

**A clone's path must be new or empty**, or it is `GitFailure.Storage`; a failed or cancelled clone leaves it as it was.

**`Repository.open` with no storage fails in a browser** with `GitFailure.Unsupported`, "A browser has no file system". Pass `BrowserStorage()` or a `MemoryStorage`. It is the one call that behaves differently by platform.

**Errors are thrown, all as `GitException`.** Decide on its `failure`, an enum, not on the message: `Network` to try again later, `Credentials` to ask the person to sign in, `Refused` for the server's own refusal. `files.find` and `references.find` give null for what is not there; `files.read`, `files.list` and `resolve` throw `NotFound`.

**`history` is a cold `Flow`.** Nothing is read, and nothing can fail, until it is collected. `limit` or `take` is what keeps a long history cheap; `toList()` on it reads all of it. With `path`, finding a few commits may read many.

**Paths are from the top of the commit**, with `/` and no leading one: `docs/guide.md`. `/docs/guide.md` and `./docs/guide.md` are `NotFound`, and so is `docs/` for `files`, which also does not depend on the directory `find` began at. Case matters on every system.

**`read` on a symbolic link gives the path it leads to**, as the file's text, with `FileMode.SymbolicLink`. A submodule has no contents here: it is listed as `FileMode.Submodule`, and reading it is `NotFound`.

**Signing needs `repository.signer`.** kgit runs no `gpg` or `ssh-keygen`: set a `Signer` that returns the armoured signature for the payload, format and key it is given. With `commit.gpgSign`, `tag.gpgSign` or `push.gpgSign` set and no signer, commits, tags and pushes are refused as `Refused`, not made unsigned. `signatures.verify` needs a `Verifier` the same way.

**A file over 128 MiB is `TooLarge`**, because an object is read whole. `GitLimits(maxObjectBytes = …)` at `open` changes that.

**`Person.at` and the order of history are whatever people's clocks said.** A commit may be dated before its parent.

## What moved, and what it used to be called

This is the first release. The names are not jgit's: there is no `Git`, `FileRepositoryBuilder`, `RevWalk`, `TreeWalk`, `ObjectLoader` or `Ref`. Opening is `Repository.open` and not a builder, walking is `history.from`, a tree is `files.list`, and a reference is `Reference`. Nor is there a command object to `call()`, `git.log()` or `Git.cloneRepository()`: cloning is `Repository.clone`, with `CloneOptions`, and credentials are a `GitCredentialsProvider`, not a `CredentialsProvider` object set on each command. isomorphic-git's `corsProxy` is `GitNetwork.proxy`, a function of the whole address.

## What it is not for

Running a merge driver's, signing or `ssh` program, or connecting to an SSH server without the app's `GitSsh`. Repositories named by SHA-256 or stored with reftable, which are refused by name.
