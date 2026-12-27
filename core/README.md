# kgit

`com.oddlyclever.kgit:kgit`, package `com.oddlyclever.kgit`. Opens a git repository, or clones one from a server, and reads what is in it: the files of any commit, branches and tags, and history. Fetches what is new, merges and pulls, and pushes what was made here. A partial clone fetches each file's contents the first time it is opened; a shallow clone has only the recent history, and every file of it.

**Targets:** JVM · Android · iOS (arm64, simulator) · macOS (arm64) · Linux (x64, arm64) · Windows (mingwX64) · JS · wasmJs.

```kotlin
val repository = Repository.open("/home/someone/notes")

val head = repository.references.head()
if (head is Head.Branch) {
    println("on ${head.shortName}")
    repository.history.from(head.id, limit = 20).collect { commit ->
        println("${commit.id.abbreviated()} ${commit.author.name}: ${commit.subject}")
    }
    println(repository.files.read(head.id, "README.md").text())
}
repository.close()
```

```kotlin
val network = GitNetwork(httpClient) { host -> if (host == "example.com") GitCredentials("someone", token) else null }
val repository = Repository.clone(
    "https://example.com/acme/notes.git", "/home/someone/notes", network,
    options = CloneOptions(contents = Contents.WhenOpened),
) { progress -> println(progress) }
repository.fetch().updates.forEach { println(it) }
```

## What is here

- **`Repository`**: opened at a path, with `open`, or found from a path inside it, with `find`. With a working tree or bare, and through the `.git` file a worktree or a submodule has; `worktrees` adds, lists, locks, removes and prunes linked worktrees. `resolve("main")` turns what a person types into an id as `git rev-parse` reads it: a branch, a tag, `HEAD`, a whole id or the beginning of one, then git's notation after it, `HEAD~2`, `main^2`, `v1.0^{commit}`, `stash@{1}`, `@{-1}`, `@{upstream}`, `^{/fix}` and `:/fix`, and `main:docs/README.md` or `:path` for a file. `@{push}`, and dates such as `@{yesterday}` or `@{2023-11-14 12:00}`, are read too, a time with no zone as UTC; ranges are refused by name. An object `git replace` replaced is read as its replacement, as git reads it, unless `open(replaceObjects = false)`; housekeeping and pushing use the objects as stored.
- **`repository.references`**: `head()`, which is a branch, a branch with no commit yet, or a commit alone; `branches()`, `remoteBranches()`, `tags()`, `all()` and `find(name)`. Read afresh at each call, so what git changes meanwhile is seen.
- **`repository.files`**: `list(commit, path)`, `find(commit, path)` and `read(commit, path)`, which gives the bytes with the file's mode: an ordinary file, one that can be run, or a symbolic link.
- **`repository.history`**: `from(commit)` is a `Flow` of commits in `git log`'s order, read as it is collected and never ahead. It can be limited to a path, between two dates, and to a count.
- **`repository.objects`**: any `Commit`, `Tree`, `Blob` or `Tag` by its id, loose or packed, with every kind of delta and index git writes, and from repositories this one borrows from.
- **`Repository.clone`** and **`repository.fetch()`**: from a server over HTTPS, or over SSH through a provider of the application's; see below.
- **`repository.push(...)`**: branches and tags to a server, and deletions, each reported; see [Pushing](#pushing).
- **`repository.merges`** and **`repository.pull()`**: merging a branch, tag or commit into the one checked out, and fetching and merging at once; see [Merging and pulling](#merging-and-pulling).
- **`repository.picks`** and **`repository.rebases`**: cherry-picking and reverting commits, and rebasing a branch with a plan as `git rebase -i` takes one; see [Cherry-picking and reverting](#cherry-picking-and-reverting) and [Rebasing](#rebasing).
- **`repository.stash`**: setting changes aside and bringing them back, as `git stash` does; see [Stashing](#stashing).
- **`repository.housekeeping`**: packing, pruning and packing references, as `git gc` does; see [Keeping a repository small](#keeping-a-repository-small).

Everything suspends, can be cancelled, and may be called from the main thread. All of a repository may be used from several coroutines at once.

## Where a repository is

The `storage` given to `open` and `find` is a `GitStorage`:

| Storage | Where |
|---|---|
| `diskStorage()`, the default | The device's files: JVM, Android, iOS, macOS, Linux, Windows |
| `BrowserStorage()` | A browser's private storage for the site (OPFS), on JS and wasmJs |
| `MemoryStorage()` | Memory, anywhere |
| Your own | Four functions, for an archive or a database; four more, as a `WritableGitStorage`, to clone and fetch into it |

All three of kgit's own can be written, which cloning and fetching need. They write as git does: a new file under a name of its own, then moved over the one it replaces, so git can use the same repository meanwhile. On Windows that move replaces a file another program has open, as it does elsewhere, where the file system allows it (Windows 10 1709 and later, NTFS). In a browser two pages writing one repository at once can both take git's lock, since the browser cannot make a file only where there is none in one step: give a repository to one page or worker.

A browser has no files a page can name, so the default is refused there, with `GitFailure.Unsupported`.

```kotlin
val repository = Repository.open("/notes", BrowserStorage())
```

Paths have `/` between their parts everywhere, Windows included: `C:/Users/someone/notes`.

## Cloning and fetching

`Repository.clone(url, path, network)` clones into a new or empty directory, as `git clone --no-checkout` does: the history, the server's branches as remote branches such as `origin/main`, its checked-out branch as the repository's own, and its tags. Nothing is checked out, which is for a later version. `CloneOptions` chooses:

- **`contents`**: `Contents.All`, every version of every file; `Contents.WhenOpened`, a partial clone, git's `--filter=blob:none`, which has every commit and folder at once and fetches a file's contents the first time `files.read` needs them; `Contents.WhenOpenedIfOffered`, partial where the server offers it and whole where it does not.
- **`depth`**: `Depth.Whole`, all the history; `Depth.Commits(n)`, a shallow clone of each branch's last `n` commits, git's `--depth`; `Depth.Since(instant)`, the commits made since then, git's `--shallow-since`. Unlike git's `--depth`, a depth does not make the clone a single branch: say `singleBranch` for that.
- **`branch`** and **`singleBranch`**: a branch other than the server's, and that branch alone, with the tags on its history.
- **`bare`**, and **`remote`**, the remote's name, `origin` unless given.

`repository.fetch()` brings what is new from the remote, as `git fetch` does: the branches its settings name, moving the remote branches, and the tags that come with them. It answers with each reference that was made, moved or pruned, and those it left as they were because they may not move: a tag the server moved, `would clobber existing tag`, or a branch whose settings do not allow it to go back, `non-fast-forward`. A partial clone stays partial.

`fetch(prune = true)` removes each remote branch the server no longer has, as `git fetch --prune` does, before making any new one, so a branch the server replaced with `fresh/inner` comes down where `fresh` was. `pruneTags = true` takes every tag and, with `prune`, removes the tags the server no longer has, as `--prune-tags` does. Unless given, each follows `remote.<name>.prune` and `remote.<name>.pruneTags`, then `fetch.prune` and `fetch.pruneTags`, as git's do. A symbolic reference, such as `origin/HEAD`, is never pruned. `tags = true` takes every tag, as `--tags` does, and `force = true` lets every rule move what it takes anywhere, as `--force` does: a tag the server moved moves here only with both, as in git. Each reference made or moved gets git's reflog line, such as `fetch --prune origin: storing head`, recording `person` or the configured `user.name` and `user.email`, and none where neither is known; a pull's say `pull`.

A shallow clone stays shallow: `fetch()` brings what is new down to where its history stops, and that stays where it was, as `git fetch` leaves it. `fetch(depth = Depth.Commits(n))` or `Depth.Since(instant)` cuts the history afresh from the server's branches, as `git fetch --depth` and `--shallow-since` do; `fetch(depth = Depth.Whole)` brings the rest, as `--unshallow` does; `deepen(n)` brings `n` more commits before where it stops, as `--deepen` does. A depth never removes what is already on the device. The repository records where history stops in git's own `shallow` file, and `history` ends there; `isShallow()` says whether it does.

**Partial or shallow?** A partial clone has all the history and every folder at once, and fetches a file when it is first opened: the better choice for browsing a large repository, but a file not yet opened needs the network. A shallow clone has every file of the recent commits on the device, and none of the history before them: the better choice for an app that keeps its own files in a repository and has to work with what is on the device. The two can be combined.

In a partial clone, history, `files.list` and `files.find` never need the network. `files.read` fetches a file the first time and keeps it; `files.isOnDevice(commit, path)` says, without fetching, whether it is there yet. Open the repository with `Repository.open(path, network = network)` so it can fetch; opened without one, a file that is not on the device fails with `GitFailure.Network`, as it does when the server cannot be reached.

Progress is given as objects arrive, and anything can be cancelled. A clone that is cancelled or fails leaves no repository, and the directory as it was. A fetch that is cancelled or fails leaves the repository as it was: what arrives is stored before any reference moves, and removed again if it was not all there. Objects are written as they arrive, so a large repository does not have to fit in memory; each object is held whole while it is checked, up to `GitLimits.maxObjectBytes`.

### The network

`GitNetwork` takes the application's own Ktor `HttpClient`, with whatever engine it has, and kgit does not close it. kgit fetches with git's smart HTTP protocol, version 2, which GitHub, GitLab and any git since 2.18 serve, and from a server that offers nothing newer, with version 0, as git falls back: partial clones from such a server need `uploadpack.allowFilter`, and a partial clone's later reads need `uploadpack.allowReachableSHA1InWant` or `allowAnySHA1InWant`, which version 2 does not. It pushes with version 0, as git does. Partial clones need the server to offer them: GitHub and GitLab do, and a server of your own needs `uploadpack.allowFilter`. Shallow clones need it too; git's own server offers them without being asked.

Connections are HTTPS, or [SSH](#over-ssh). Plain HTTP is refused unless the address is this machine, and a redirect from HTTPS to plain HTTP is not followed. kgit follows a repository that has moved, as git does, on the first request only. Give the client a timeout: kgit waits as long as the client lets a server take.

### Credentials

A server that asks for credentials gets those `GitNetwork.credentials` gives for its host: a user name and a password, or a token as the password. They are asked for when the server asks, once for each host in each clone, fetch, push or read, and kept only until it ends. kgit never stores, logs or writes them, puts them in an error, or sends them to another host after a redirect. An address with a password in it is refused, as it would be written in the repository's configuration. A `Logging` plugin on the application's client sees the `Authorization` header like any other; `sanitizeHeader` hides it.

### Over SSH

`git@example.com:acme/notes.git` and `ssh://git@example.com:2222/acme/notes.git` are cloned, fetched from and pushed to like any other address, when `GitNetwork` has a `GitSsh`. kgit speaks git's protocol over the connection; the `GitSsh` makes it, with an SSH library or program of the application's choosing, and decides which key signs in. kgit starts no program, opens no socket and holds no key. Without a `GitSsh`, an SSH address is `GitFailure.Unsupported`.

On a desktop, [`kgit-ssh`](../ssh) is one ready-made: `GitNetwork(httpClient, ssh = InstalledSsh())` starts the `ssh` already installed, with the person's own keys, agent, settings and known hosts. Elsewhere, or with an SSH library of the application's own:

```kotlin
val network = GitNetwork(httpClient, ssh = { request ->
    val session = sshLibrary.connect(request.host, request.port ?: 22, request.user ?: "git")
    MyConnection(session.exec(request.command, request.environment))
})
val repository = Repository.clone("git@example.com:acme/notes.git", "/home/someone/notes", network)
```

`MyConnection` is a `GitSshConnection`: `read` what the command writes, `write` to it, `end`, which gives its exit status and what it wrote to its error stream, and `close`. `read` and `write` are called at the same time. Three things are the provider's to get right:

- **Check the server's host key**, and refuse one that is unknown or has changed. Nothing else tells the server from another in its place.
- **Give up in time.** kgit waits as long as the provider does, and when it is cancelled, `read` and `write` must end.
- **Say what went wrong.** A `GitException` it throws reaches the application as it is, `GitFailure.Credentials` for a key the server refuses, say. Anything else thrown is `GitFailure.Network`. When the command ends too soon, its exit status decides: 255 or none is `Network`, any other is `Refused`, with the end of what it wrote to its error stream in the message.

`request.environment` asks for version 2 of git's protocol. Many servers allow no environment, an ordinary `sshd` among them, and then answer in version 0, which kgit speaks too. A partial clone from such a server can read a file it left out only if the server also allows an object to be asked for by its id, `uploadpack.allowReachableSHA1InWant`.

Addresses are read as git reads them, with two differences. `C:/notes` is a Windows path and not a host called `C`. And more is refused before the provider is asked: a host, user or path beginning with `-`, which a program could take for an option, as git refuses, and also a host or user with a character a shell gives a meaning to, a control character anywhere, and a password. What a repository's configuration says to connect with, `core.sshCommand`, is not followed, nor is `GIT_SSH_COMMAND`. A web page cannot make an SSH connection, so in a browser a `GitSsh` needs a server of yours to relay it.

### In a browser

Most git hosts refuse requests from a page of another site, and the browser then refuses to make them, saying no more than that the request failed. Give `GitNetwork` a `GitProxy` that sends each request through a server of your own, which forwards it and allows the page's site, the `Git-Protocol`, `Authorization` and `Content-Type` headers among what it allows. The proxy sees the credentials, so run it yourself. A request the browser refuses is a `GitFailure.Network` whose message says this.

```kotlin
val network = GitNetwork(client, proxy = { url -> "https://proxy.example.com/" + url.removePrefix("https://") })
val repository = Repository.clone(url, "/notes", network, BrowserStorage())
```

## The working tree: status and staging

`repository.index` is git's index, the staging area, read and written as git keeps it, versions 2, 3 and 4, under git's lock, so git and kgit agree about the same folder.

```kotlin
val status = repository.index.status()
status.files.forEach { println("${it.staged} ${it.unstaged} ${it.path}") }   // Modified Unchanged notes/today.md
status.untracked.forEach { println("new: $it") }
repository.index.stage("notes/today.md", "drafts")   // a directory stages what is in it, removals included
repository.index.unstage("drafts")
```

`status()` says what `git status` says, with renames not looked for: for each tracked file what is staged, the index against `HEAD`, and what is changed and not staged, the working tree against the index, as `Change.Added`, `Modified`, `Removed` or `TypeChanged`; paths with a conflict; files not tracked; and with `StatusOptions(ignored = true)`, what is ignored. Ignore rules come from `.gitignore` at every level and `.git/info/exclude`, and from a file of the person's own only when `StatusOptions(excludesFile = …)` names it, as kgit does not read their git configuration.

Files are compared as git compares them. One whose size and times match what the index recorded is unchanged without being read, unless it changed in the same moment the index was written, which is read to be sure. One whose size differs is changed, as git counts it, even where converted line endings would make up the difference. Otherwise its contents are stored as git would store them, line endings by `core.autocrlf` and `.gitattributes`' `text`, `eol` and `crlf`, and compared. The executable bit counts unless `core.filemode` is false, and storage that cannot say whether a file may be run, memory and a browser's, is read as if it were false. A file under a filter, such as Git LFS's, is compared as the `GitFilter` given for it would store it; where none was given, a file the filter filled in shows as changed.

`stage(paths)` is `git add --all` for those paths: each file as it is now, a file that is gone as removed, a directory as everything in it that is not ignored, and a conflict as resolved by what is there. Naming an ignored file is refused, as git refuses it unless forced. A file a sparse checkout leaves out of the working tree stays as it is staged. `unstage(paths)` is `git restore --staged`. Both write the index once, and new contents as loose objects, compressed as zlib compresses at its usual level.

**Filters are the application's to give.** Where `.gitattributes` gives a file a `filter`, `filter=lfs` for Git LFS or one that encrypts, git runs a program to turn it into what is stored, and back. kgit runs none. An application gives a `GitFilter` of the same name instead, where it opens or clones the repository; [kgit-lfs](../lfs) has the one for Git LFS:

```kotlin
val repository = Repository.open("/home/someone/game", filters = listOf(Lfs()))
```

kgit then asks it wherever git would run the program, in the submodules and linked worktrees it opens itself too. It is given files to read a part at a time, so they may be larger than `GitLimits.maxObjectBytes`. Before kgit writes files into the working tree, and before it pushes, it tells the filter which, so that the filter can download or upload what they need: `beforeCheckout` and `beforePush`, which stop the checkout or push by throwing. `FilteredRepository.requests` lets it reach servers through the repository's own `GitNetwork`, by kgit's rules: HTTPS or this machine only, and credentials that never go on to another host.

**A file under a filter not given is refused.** Storing the file as it is would put the whole of a large file in the repository where a small pointer belongs, or a secret unencrypted. So staging a new or changed one is `GitFailure.Unsupported`, naming every such file, and nothing is staged; stashing is the same. A file that has not changed, a removal, and an LFS pointer, which is what kgit's own checkout leaves, are staged as ever. kgit does not read the person's git configuration, so it cannot tell whether they have the filter's program, and refuses either way. Where a filter does not matter, name it, and its files are stored as they are:

```kotlin
repository.skippedFilters = setOf("tidy")
```

## Checking out and restoring

`repository.checkout` puts files in the working tree, as `git checkout` and `git restore` do.

```kotlin
repository.checkout.switchTo("main")                         // a branch: HEAD leads to it
repository.checkout.switchTo("topic")                        // only origin has it: a branch that follows origin/topic
repository.checkout.switchTo("v1.0")                         // a tag or a commit: HEAD detached there
repository.checkout.restore("notes/today.md")                // as it is staged
repository.checkout.restore("notes", from = commit)          // the index and the files, as that commit has them
Repository.clone(url, path, network, options = CloneOptions(checkout = true))
```

Only the files that differ between the commit checked out and the one asked for are written or removed, and directories left empty go. Work that is not committed is never lost unless asked: a change to a file the other commit changes, an untracked file where it has one, a directory holding such files where it has a file, or a symbolic link where it has a directory, is `GitFailure.Conflict` naming the paths, and nothing is changed. A change to a file it does not change is carried across, and an ignored file in the way is written over, as git does. `switchTo(target, discardChanges = true)` is `git checkout --force`.

Files are written as git writes them: line endings by `core.autocrlf`, `core.eol` and `.gitattributes`, executable where `core.filemode` allows, symbolic links where `core.symlinks` allows. Storage that cannot do either, memory and a browser's, gets a file holding the link's target, and `core.symlinks` false is recorded, as git records it; a clone records both for its storage as it is made. Where nothing says a text file has CRLF, kgit writes LF on every system, Windows among them, where git for Windows usually has `core.autocrlf` set instead. A file is never written through a symbolic link.

A partial clone fetches the files a checkout or a restore needs in one request. `CloneOptions(checkout = true)` checks out as the clone is made; without it a clone has nothing checked out, which suits a partial clone that is only browsed. `CloneOptions(person = ...)` begins the reflogs of the branch, `HEAD` and the remote's `HEAD` with `clone: from` and the address, as `git clone` begins them; without a person no reflog is begun.

### Sparse checkout

`repository.sparseCheckout` checks out only part of the tree, as `git sparse-checkout` does.

```kotlin
repository.sparseCheckout.set(listOf("docs", "app/src"))           // cone mode: whole directories
repository.sparseCheckout.set(listOf("/*.md", "src/", "!src/test/"), cone = false)   // patterns
repository.sparseCheckout.add(listOf("tools"))
repository.sparseCheckout.list()                                    // [app/src, docs, tools]
repository.sparseCheckout.set(listOf("docs"), sparseIndex = true)   // what is left out kept as one index entry per directory
repository.sparseCheckout.clean()                                   // directories outside the cone, untracked files and all
repository.sparseCheckout.disable()
```

In cone mode, a directory that leaves the cone holding only ignored files is removed with it, as git removes it; one holding other untracked files is left and named in `SparseCheckoutResult.untracked`, as git warns of it, and `clean()` removes those whole, as `git sparse-checkout clean -f` does, or with `dryRun = true` only names them.

In cone mode, the default, the patterns are directories: every file at the top of the tree is kept, every file below a directory named, and the files directly in each directory above one. With `cone = false` they are patterns as in a `.gitignore`, saying what to keep. A file left out is removed from the working tree and marked skip-worktree in the index; status does not call it deleted, and checking out, merging and stashing leave it out too, as git does. A file with changes is left where it is until they are committed or dropped: `SparseCheckoutResult.left` names it, and `reapply()` takes it once they are gone. A conflict is always checked out, whatever the patterns say.

The patterns go in `info/sparse-checkout` and the settings in the checkout's own `config.worktree`, with `extensions.worktreeConfig` set, as git keeps them, so git and kgit share one sparse checkout and each carries on with the other's.

A sparse index, `index.sparse`, keeps each directory wholly left out as one entry, so a large tree's index stays small; kgit reads one whole and writes one where git would, in cone mode. A split index, `core.splitIndex`, keeps most entries in a shared index beside it; kgit reads one whole and keeps writing it split on the same shared index until a fifth of it has changed, by `splitIndex.maxPercentChange`, as git does, writing a new shared one then and removing those older than `splitIndex.sharedIndexExpire`. A split index is never also sparse, as with git.

## Differences

`repository.differences` says what changed, as `git diff` does, as data to draw in an application's own design, or as a patch.

```kotlin
val files = repository.differences.between(parent, commit)      // commit against commit; null for a first commit
repository.differences.staged()                                   // HEAD against the index: git diff --cached
repository.differences.unstaged(listOf("notes"))                  // the index against the working tree: git diff
for (file in files) {
    println(file)                                                 // M notes/today.md, R90 old.md -> new.md
    for (hunk in repository.differences.lines(file).hunks) {
        println(hunk.header)                                      // @@ -3,7 +3,8 @@ fun main
        hunk.lines.forEach { println(it) }                        // " context", "-removed", "+added"
    }
}
val patch = repository.differences.patch(files)                   // what git diff prints; git apply takes it
```

Each `FileDifference` is added, modified, removed, renamed or a change of kind, with both paths, modes and ids. Renames are found as git finds them by default: the same contents first, then contents at least half the same, measured as git measures it, by pieces of up to a line, with `similarity` in percent; above a thousand files on each side only the same contents count, as `diff.renameLimit` has it. Copies are found when asked, `between(…, copies = CopyDetection.Changed)` as `git diff -C` among the files that changed, or `CopyDetection.All` as `-C -C` among every file, or where the repository's `diff.renames` is `copies`: each is `DifferenceKind.Copied`, its `oldPath` the file it came from, and a removed file copied to several is renamed to the last of them, as git tells it. `similarity = n` sets how much must be the same, as `-M<n>` and `-C<n>` do. The working tree is compared as git stores it, line endings converted, and a file whose times changed and whose contents did not is no difference.

Lines come in hunks with three lines of context, or as many as asked, slid to where they read best by the indent heuristic git uses by default, with the same function line beside each header. They are found with the `DiffAlgorithm` asked for, `lines(file, algorithm = …)` or `patch(files, algorithm = …)`, or else the one the repository's `diff.algorithm` names, as git reads it:

- `Myers`, git's default and kgit's: the shortest edit, but for git's two shortcuts. A line that occurs very often, such as a closing brace, is not matched where most lines around it changed, and when a large file changed throughout makes the search costly, an edit near the shortest is taken instead. A 50,000-line file rewritten end to end takes milliseconds.
- `Minimal`: always the shortest edit, `git diff --minimal`.
- `Histogram`: anchored on the rarest lines both sides share, so a function or paragraph stays whole where the shortest edit would match it on braces and blank lines; `git diff --histogram`, and the diff git's own merge uses.
- `Patience`: anchored on the lines that occur once on each side, in the order both keep them, so a moved block of distinct lines stays whole; `git diff --patience`. Written for kgit from the algorithm's description.

The function line beside a hunk's header is the last line before it that starts a definition. A file whose `.gitattributes` names a `diff=<driver>` is read by that driver's `xfuncname` or `funcname`, or by kgit's own patterns for git's built-in drivers: `bash`, `cpp`, `csharp`, `css`, `golang`, `html`, `java`, `kotlin`, `markdown`, `objc`, `perl`, `php`, `python`, `ruby`, `rust` and `tex`, which find the lines git's find in ordinary code. Other built-in drivers use the default rule. A driver's `binary` is honoured. Where git would run a driver's `textconv` or `command` as a program, kgit runs none: `lines(file, drivers = DiffDrivers(textconv = mapOf("pdf" to converter)))` converts each side with the application's `TextConverter`, and without one the file is compared as it is, which `LineDifference.missingDriver` names.

`words(file)` tells the words that changed, hunk by hunk, as `git diff --word-diff=porcelain` does: each `WordHunk` is parts in order, what both have, what was removed and added, and where a line ends, and `porcelain` writes them as git does. Words are runs of what is not white space, or what `regex = …`, the driver's `wordRegex` or the repository's `diff.wordRegex` matches, a POSIX expression as git takes it.

Only the repository's own configuration is read, not the person's `~/.gitconfig`. A `diff.algorithm` kgit does not know is taken as Myers, where git refuses it. A file is binary when it has a NUL in its first 8000 bytes, or `.gitattributes` says so with `-diff` or `binary`, and has no lines; so has one larger than `lines(file, largest = …)` allows, `GitLimits.maxObjectBytes` unless given. A patch names a binary file and does not include it, as `git diff` without `--binary` does, so `git apply` takes the rest.

## Committing, branches and tags

```kotlin
val me = Person("A. Author", "author@example.com", Clock.System.now())
repository.index.stage("notes/today.md")
val commit = repository.commits.create("Add today's notes", author = me)
repository.commits.create("Add today's notes, and yesterday's", committer = me, amend = true)   // the author stays
repository.branches.create("topic")                       // at HEAD; or at a commit
repository.branches.rename("topic", "notes")              // its configuration, reflog and every HEAD on it with it
repository.branches.delete("notes")                       // refused when HEAD does not have its commits, unless forced
repository.tags.create("v1.0", commit.id, "Version 1.0", tagger = me)                         // annotated; no message, lightweight
```

`commits.create` commits what is staged and moves the branch `HEAD` leads to onto it, or makes the branch's first commit, or moves a detached `HEAD`. The same tree, parents, people, times and message give the commit git would make, with the same id: the message is stored as given, with a newline at its end, as `git commit-tree` stores it, so tidy it first if it needs it. Amending keeps the last commit's parents and, unless given, its author, as `git commit --amend` does. A commit that changes nothing is refused unless `allowEmpty`, and so is one with a conflict not resolved. The branch moves only from the commit it was at, under git's lock: another program that moved it meanwhile is `GitFailure.Conflict`, and nothing is lost. Where git keeps reflogs, each commit and each move of a branch is recorded as git records it; a branch made or renamed is recorded with `user.name` and `user.email` from the repository's configuration, when they are set.

Branches and tags follow `git branch` and `git tag`: a name git would not take, or one already there, is refused unless forced; a branch any worktree has checked out or is rebasing is not deleted or moved, even with force, and renaming it moves the `HEAD` of every worktree on it; an annotated tag records its tagger and message, with git's id for the same ones.

## Pushing

```kotlin
repository.push()                                                  // the branch HEAD leads to, to the same name
repository.push(Push.branch("work", to = "review/work"), Push.tag("v1.0"), Push.delete("refs/heads/old"))
repository.push(Push.branch("main", force = true))                 // as git push --force-with-lease
val result = repository.push(Push.branch("main"))
result.references.forEach { println("${it.name} ${it.status} ${it.reason ?: ""}") }
```

`push` sends each branch or tag to the remote, `origin` unless given, as `git push` does: what the server lacks of it, found from what the server says it has, and a request to make, move or delete the reference there. The result has a `PushedReference` for each, in the order asked, with what the server had before and a `PushStatus`: `UpToDate`, `Created`, `FastForward`, `Forced` or `Deleted` when the server has it as asked, and otherwise why not.

A push that would leave the server's commits behind is refused before anything is sent, as `NotFastForward`, and so is one where the server has a commit that is not here, as `FetchFirst`, and a tag the server has already, as `AlreadyExists`. `force = true` replaces them, and only while the server still has what this repository last fetched from there, its remote branch such as `origin/main`, or what `expected` says: otherwise it is `Stale`, and the server is left as it was. That is `git push --force-with-lease`; kgit has no force that does not check. The server's own rules, a hook or a protected branch, can refuse any reference, which comes back as `RefusedByServer` with the server's own words; the others still go. Afterwards the remote branches here follow what the server took.

What is sent is the new commits and the files and folders they bring that the server's commits do not have, each stored as a delta of a similar one where that is smaller, as `git push` sends them: of another object sent, or of the server's own copy of the same file, in a thin pack, which the server completes. An edit to a large file sends little more than the edit. A server that says it takes no thin packs gets every delta's base in the pack itself. A partial clone fetches a file it is to send and does not hold, as reading it would; a shallow clone pushes what it has above where its history stops, as git does. The objects are written as the request is sent, so a large push need not fit in memory where the client's engine streams what it sends.

`atomic = true` asks for every reference or none, as `git push --atomic` does: one refused here sends nothing for the rest, which are `AtomicPushFailed`, and the server refuses them all where it refuses one. `pushOptions` sends strings to the server, as `git push -o` does, such as a host's options for opening a merge request or skipping its checks, `push.pushOption` from the configuration unless given. A server that does not offer either is refused before anything is sent, as git refuses it.

Pushing speaks version 0 of git's protocol, the only version git pushes with over HTTP, and needs the server to take pushes over HTTP, as GitHub and GitLab do with a token that may write; a server of your own needs `http.receivepack`, or a signed-in user. Credentials are asked for as fetching asks for them, and `pushurl` is used when the remote has one. A failure or cancelling leaves the repository as it was. Whether the server took what was sent before then is the server's matter, as it is with git: fetch to see.

## Signing

```kotlin
repository.signer = Signer { request -> keystore.sign(request.payload, request.format, request.key) }
repository.commits.create("Signed", author, sign = true)            // as git commit -S
repository.tags.create("v1.0", head, "Release", tagger, sign = true)  // as git tag -s
repository.push(Push.branch("main"), signed = SignedPush.IfAsked)     // as git push --signed=if-asked
repository.verifier = Verifier { signature -> keystore.verify(signature.payload, signature.signature) }
repository.signatures.verify(commit.id)                               // as git verify-commit
```

git signs by running `gpg`, `ssh-keygen` or `gpgsm`, which kgit never runs. The application's `Signer` signs instead: it is given the bytes git would have given its program, the format `gpg.format` names (`openpgp` unless set, `ssh` or `x509`) and the key, `user.signingKey`, or for OpenPGP and X.509 without one the committer's `Name <email>`, and returns the armoured signature the program would have printed; SSH signatures are in the `git` namespace. kgit places it as git does: a commit's in its `gpgsig` header, a tag's after its message. With the same key and payload the commit or tag is git's, byte for byte, and `git verify-commit` and `git verify-tag` accept it.

A commit is signed when asked, `sign = true`, or by `commit.gpgSign`, and so are the commits merges, cherry-picks, reverts and rebases make, as git signs them; a stash is signed as git's is. An annotated tag is signed when asked or by `tag.gpgSign`; a lightweight one never is. Where signing is wanted and no signer is set, the commit or tag is refused by name, never made unsigned.

`signatures.of(id)` splits a commit's or tag's signature from what it signs, as git splits them, and `signatures.verify(id)` gives the application's `Verifier` both and returns its verdict, since kgit checks no signature itself.

A signed push, `signed = SignedPush.Always` or `IfAsked`, or `push.gpgSign`, sends git's push certificate: the pusher, named by the signing key's id and the time, the remote's address, the server's nonce, any push options and each reference's change, signed by the signer. `Signer.keyId` gives the key's id, for SSH its `SHA256:` fingerprint, as git names the pusher; without it the key itself names it. `Always` is refused before anything is sent by a server that takes no certificate; `IfAsked` then pushes unsigned.

## Merging and pulling

```kotlin
when (val result = repository.merges.merge("topic")) {
    MergeResult.UpToDate -> {}
    is MergeResult.FastForwarded -> println("moved to ${result.to}")
    is MergeResult.Merged -> println("merged as ${result.commit.id}")
    is MergeResult.Staged -> {}                                     // with MergeOptions(commit = false)
    is MergeResult.Conflicted -> for (conflict in result.conflicts) {
        println("${conflict.kind} ${conflict.path}")                // BothModified, RemovedByThem, ...
        conflict.hunks.forEach { println("line ${it.line}: ours ${it.ours}, theirs ${it.theirs}, base ${it.base}") }
    }
}
// Resolve each conflicted file, stage it, and commit: the commit finishes the merge.
repository.index.stage("notes/today.md")
repository.commits.create("Merge branch 'topic'", author = me)
repository.merges.abort()                                         // or give up, as git merge --abort
repository.pull()                                                 // fetch the upstream and merge it, as git pull
```

`merges.merge` merges into the branch checked out as `git merge` does with its default strategy. Where the branch has everything already, nothing changes; where the other has all the branch's commits, the branch moves forward, unless `FastForward.Never` asks for a merge commit or `FastForward.Only` allows nothing else. Otherwise the two are combined against their best common ancestor, several of which are first merged into one as git merges them. A file one side changed takes that side; a file both changed is merged line by line, the changed lines found with the histogram diff, as git's merge finds them; a file renamed on one side, found by the same measure differences use, is merged with what the other did under its old name. A directory renamed on one side takes with it a file the other side added in it, or renamed into it, as `merge.directoryRenames` says, or `MergeOptions.directoryRenames`: by default, `Conflict`, the file moves and the merge stops there with a conflict for the person to confirm, as git's does; `Follow` moves it and goes on; `Ignore` leaves it where it was added. A directory counts as renamed when that side has none of its files left, and is renamed to where most of them went; one split between several with none taking the most stops the merge with a conflict that names no path, which a commit finishes. The merge commit has git's message, `Merge branch 'topic'`, with `into` for a branch other than `main` or `master`, and git's id for the same people and times: the committer from `MergeOptions` or `user.name` and `user.email`, which a merge commit needs.

What cannot be combined stops the merge as `MergeResult.Conflicted`, left as git leaves it, so that either can finish it: each path in the index at stages 1, 2 and 3; a text file in the working tree with conflict markers in the style `merge.conflictStyle` chooses, or `MergeOptions.conflictStyle`, `Merge`, `Diff3` or `ZealousDiff3`; one side's version of a binary file, or of a file the other removed; a file one side has where the other has a directory or a link, set aside as git sets it aside to `path~label`, the label's `/` written `_` so it is one name beside the directory; and `MERGE_HEAD`, `MERGE_MSG`, `MERGE_MODE` and `ORIG_HEAD`. Each `Conflict` says which sides it has, as `git status` does, gives the base, our and their versions, and for text, each hunk where they disagree. `merges.conflicts()` gives the same for a merge in progress, git's included, and `merges.inProgress()` its commits and proposed message. Staging a path resolves its conflict; `commits.create` refuses while any is left, and once none is, makes the merge commit and clears the merge. `merges.abort()` puts back what the merge changed, as `git merge --abort` does.

A merge never starts over work that is not committed and that it would change, a file git does not track where it would write one included, and one that has to combine the two never starts while anything is staged, as git's does not: it is refused as `GitFailure.Conflict`, naming the paths, and nothing is written. Changes not staged to other files are carried through it. A merge already in progress, git's or kgit's, is refused the same way, and so is a commit with no history in common with the branch, unless `allowUnrelatedHistories`.

### Strategies, their options and merge drivers

```kotlin
repository.merges.merge("topic", MergeOptions(strategyOptions = StrategyOptions.parse(listOf("theirs", "ignore-space-change"))))
repository.merges.merge("topic", MergeOptions(strategy = MergeStrategy.Ours))       // git merge -s ours
repository.merges.merge(listOf("a", "b", "c"))                                       // an octopus
repository.merges.merge("library", MergeOptions(strategy = MergeStrategy.Subtree))  // into the directory it matches
val keepTheirs = MergeDriver { file -> MergeDriverResult(file.theirs, conflicted = false) }
repository.merges.merge("topic", MergeOptions(drivers = mapOf("generated" to keepTheirs)))  // for merge=generated
```

`MergeOptions.strategyOptions` takes what `git merge -X` takes, and `StrategyOptions.parse` reads git's spellings: `ours` or `theirs` settles each conflicting hunk with one side, and a link or binary file that conflicts too; `ignore-space-change`, `ignore-all-space`, `ignore-space-at-eol` and `ignore-cr-at-eol` let lines that differ only so count as the same, keeping this side's where both agree; `renormalize`, or `merge.renormalize`, puts each side through the line-ending conversion `.gitattributes` asks for before merging, so a change only of line endings merges as none; `no-renames` and `find-renames=<n>` turn rename detection off or set its threshold, as `merge.renames` does; `subtree=<path>` moves the other side into, or out of, a directory; and `diff-algorithm` chooses how changed lines are found. Cherry-picks, reverts and rebases take them in `PickOptions` and `RebaseOptions`, and a cherry-pick of several commits keeps them for the rest, where git can carry on with them too.

`MergeOptions.strategy` chooses as `git merge -s` does, `pull.twohead` and `pull.octopus` deciding when it does not: `Ort`, git's default, and `Recursive`, which git 2.56 takes as it; `Ours`, which keeps this branch's files exactly and records the merge; `Subtree`, which guesses the directory the other side's files belong in by git's own scoring; `Octopus`, for several branches in one merge commit, merged in turn without renames, where only the last may stop with conflicts and an earlier one refuses the whole merge with nothing written; and `Resolve`, one branch merged a file at a time. `ours` and `subtree` always make a merge commit, never moving the branch forward, and `resolve` and `octopus` first try git's really trivial merge, which the reflog calls an in-index merge, as git's does. `merges.merge(listOf(...))` takes several branches, leaving out those another, or the branch, already has, and names them as git does, `Merge branches 'a' and 'b'`. Where git labels conflict markers in `resolve` and `octopus` with the names of its own temporary files, kgit writes `HEAD` and the branch.

`.gitattributes` decides how a file merges, `merge=` naming its driver: git's own `text`, `binary`, or `-merge`, which keeps this side and conflicts, and `union`, which keeps both sides' lines and never conflicts, are done as git does them, and `merge.default` names the driver for a file that names none; `conflict-marker-size` sets how long its markers are. A driver git would run as a program, `merge.<name>.driver`, kgit never runs: `MergeOptions.drivers` gives a function for it by name, which receives the three versions, the path, the marker size and the labels git would pass the program, and returns the file and whether it still conflicts. A driver the configuration names with no function is merged as text, and the result's notes say so; a name nothing defines is merged as text, as git merges it.

`pull()` fetches the remote and branch the branch checked out follows, `branch.<name>.remote` and `.merge`, as a clone sets them, and merges what it brought, with the same options; the message names the branch and the remote's address, as `git pull`'s does. With `rebase = PullRebase.Rebase`, or `branch.<name>.rebase` or `pull.rebase` set, it rebases the branch's own commits onto what it fetched instead, as `git pull --rebase` does, from where the branch forked from its upstream by the upstream's reflog; `PullRebase.Merges` keeps the branch's merges, and a branch with nothing of its own is moved forward. The result is in `PullResult.rebase`.

## Cherry-picking and reverting

```kotlin
when (val result = repository.picks.cherryPick("fix-crash", "main..topic", options = PickOptions(recordOrigin = true))) {
    is PickResult.Applied -> println("made ${result.commits.size}")
    is PickResult.Stopped -> {
        result.conflicts.forEach { println("${it.kind} ${it.path}") }   // or result.empty: the branch has that change
        repository.index.stage("notes/today.md")                          // resolve and stage, then carry on
        repository.picks.proceed()                                        // or skip(), or abort()
    }
    is PickResult.Staged -> {}                                            // with PickOptions(noCommit = true)
}
repository.picks.revert(commitId)
```

`picks.cherryPick` applies the change each commit made to the branch checked out, in order, and commits it with its own author and message, as `git cherry-pick` does; `picks.revert` applies the reverse and commits it with git's message, `Revert "…"` and `This reverts commit …`, or `Reapply "…"` for a revert of a revert. A name is a branch, tag or commit, or a range `a..b`, the commits `b` has that `a` does not, oldest first; either side is read as `resolve` reads it, so `main~3..main` works. Each commit is a three-way merge onto `HEAD`, as git's is, so the same commits, people and times give git's commit ids. `PickOptions` has git's options: `recordOrigin` (`-x`), `mainline` for a merge commit (`-m`), which one needs, `noCommit` (`-n`), `allowEmpty` for a commit empty itself, and `empty` for one whose change the branch has already: `EmptyCommits.Stop`, as git does unless told, `Drop` or `Keep`.

A commit that conflicts, or would be empty, stops the operation as `PickResult.Stopped`, left as git leaves it: the index stages and the working tree's markers, labelled as git labels them, `CHERRY_PICK_HEAD` or `REVERT_HEAD`, `MERGE_MSG`, and for several commits git's `sequencer` directory with what is left, so either can carry on what the other began. `picks.proceed()` makes the stopped commit from what is staged, with `MERGE_MSG` tidied as git tidies it, and goes on with the rest; `skip()` drops it and goes on; `abort()` puts back what it changed and, for several, the branch where it was before the first, as `--continue`, `--skip` and `--abort` do; where that would lose work, it is refused with everything as it was, as git's is. `commits.create` can make the stopped commit too, as `git commit` can, keeping a cherry-pick's author; `proceed()` then goes straight on. Conflicts can be handed to a resolver, `PickOptions(resolver = ...)` or `merges.resolve`, as a merge's can. Work that is not committed is never lost: anything staged refuses either, unless `noCommit`, as does a change not staged to a file it would change; a merge, cherry-pick or revert in progress refuses another.

## Rebasing

```kotlin
// Bring the branch up to date with the one it came from, as git rebase does.
repository.rebases.rebase("origin/main")

// Tidy it first: the plan git rebase -i would offer, changed as a person would change it in the editor.
val plan = repository.rebases.plan("origin/main")
val tidied = listOf(
    RebaseStep.Reword(plan[0].commit!!, "Add the importer\n"),
    RebaseStep.Fixup(plan[1].commit!!),                       // melded into the one before, its message dropped
    RebaseStep.Drop(plan[2].commit!!),
) + plan.drop(3)
when (val result = repository.rebases.rebase("origin/main", plan = tidied)) {
    is RebaseResult.Stopped -> {                                // a conflict, an Edit or a Break
        repository.index.stage("notes/today.md")
        repository.rebases.proceed()                            // or skip(), or abort()
    }
    else -> println(result)
}
```

`rebases.rebase` replays the commits the branch has that the upstream does not onto the upstream, or onto `onto` with the commits after the upstream, as `git rebase` does: oldest first, each applied as a cherry-pick is and committed with its author, leaving out merge commits and each commit whose change the upstream has already, judged by the change rather than the id, as git judges it. A commit whose parent is where the rebase has got to is reused as it is, as git reuses it, so a branch already on its upstream is `UpToDate` and nothing is written. With no plan, a commit that comes out empty is left out, as `git rebase` leaves it.

A plan is what `git rebase -i` takes from its editor, as data: `rebases.plan()` gives the list git starts from, each a `RebaseStep.Pick`, and the application changes it. `Reword` gives a commit a new message; `Edit` stops after it for the commit to be changed; `Squash` melds a commit into the one before with every message combined as git's editor offers them, or the message given; `Fixup` melds it keeping the one before's message; `Drop` leaves it out; `Break` stops. With a plan, a commit that comes out empty stops the rebase, as `git rebase -i` does, unless `RebaseOptions(empty = ...)` says otherwise.

While it runs, `HEAD` is detached and git's own `rebase-merge` directory says where it is, written as git writes it, so git can carry on what kgit began and the other way round. A conflict stops it as `RebaseResult.Stopped`, with the conflicts left as a merge leaves them and `REBASE_HEAD` naming the commit; resolve and stage them, then `proceed()`, which commits them as the commit stopped at, or melds them into a squash. After an `Edit`, `proceed()` puts anything staged into the commit made there. `skip()` leaves the commit stopped at out, finishing a run of squashes it ended as git finishes it, and `abort()` checks the branch out again where it was, putting back changes made while stopped as `git rebase --abort` does. A rebase that cannot start, such as for a file not tracked in the way, writes nothing. At the end the branch moves to the last commit and is checked out again, with `ORIG_HEAD` and the reflogs as git leaves them. A conflict can be handed to a resolver, `RebaseOptions(resolver = ...)` or `merges.resolve` on the rebase in progress.

Work that is not committed is never lost: any change to a tracked file, staged or not, refuses a rebase, as git refuses it, and so does a merge, cherry-pick, revert or rebase in progress.

Git's other rebase commands are steps too, and git's options shape the plan as they shape git's:

- `RebaseOptions(rebaseMerges = true)` keeps the branch's merges, as `--rebase-merges` does: `Label`, `Reset` and `Merge` steps, the merge remade with the original's message and author, or reused where nothing under it changed.
- `autosquash = true`, or `rebase.autoSquash` for `plan()`, moves each `fixup!`, `squash!` and `amend!` commit after the one it names, as `--autosquash` does; `Fixup(commit, FixupMessage.Use)` is `fixup -C`, taking that commit's message.
- `updateRefs = true`, or `rebase.updateRefs`, moves other branches at the commits rebased with them, as `--update-refs` does, by `UpdateRef` steps.
- `Exec(text)` is `exec`: kgit runs no program, so `RebaseOptions.exec` is called with the text and returns whether it succeeded; a failure, or changes it leaves, stop the rebase as `RebaseStop.Exec`.

Each is written in `rebase-merge` as git writes it, so git and kgit carry on each other's.

## Resolving conflicts

```kotlin
val result = repository.merges.merge("topic", MergeOptions(resolver = RulesResolver))
if (result is MergeResult.Conflicted) {
    for (checked in result.proposals) println(checked)       // passed, rejected with the check it failed, or declined
    val chosen = pick(result.proposals.filter { it.passed })  // where two are offered for a hunk, the person picks one
    repository.merges.accept(chosen)                          // writes and stages; the commit is still the application's
}

// Any resolver an application writes: its own rules, a coding agent, a model.
val agent = ConflictResolver { merge ->
    merge.conflicts.map { conflict ->
        val around = merge.files.list(merge.ours, "src")          // the whole project, at ours, theirs or a base
        Proposal.WholeFile(conflict.path, decide(conflict, around))   // decide: the agent's own judgement
    }
}
val proposals = repository.merges.resolve(agent)                // on the merge in progress, git's included
```

A merge's conflicts can be handed to a `ConflictResolver` the application supplies, in `MergeOptions(resolver = ...)` or by `merges.resolve` on a merge already in progress. kgit owns the plug and nothing behind it. A resolver is given the whole merge: every conflict with its kind, its base, ours and theirs and its hunks, both sides' commits and their common ancestors, and `files` and `history` to read the repository at any of them, so one that needs the whole project to judge a resolution can read it. It may suspend for as long as it needs, and call out of process. It answers with proposals: `Proposal.WholeFile` for the whole file, or its removal; `Proposal.OneHunk` for one hunk; or `Proposal.Declined`, with a reason. Several for the same hunk are alternatives.

Every proposal is checked, whichever resolver made it, and comes back a `CheckedProposal`: rejected if it names no such conflict, leaves a conflict marker none of the three versions has, has a line none of them has, unless it says it `rewrites`, or drops a line all three have. Nothing is written until the application passes the ones it wants to `merges.accept`, which writes each file and stages it, as a person resolving it by hand would; a file resolved hunk by hunk needs a proposal for every hunk. kgit never commits a resolution: `commits.create` finishes the merge, as before.

`RulesResolver` is the one kgit ships, with no AI: it proposes only what is certain. Both sides made the same change: that change. One side's change contains the other's: the larger. Both only added lines at the same place: both, offered in either order, for the application to choose. Anything else, binary files and conflicts with a removal among it, it declines. Whether one change contains another is judged against the hunk's base, which only `ConflictStyle.Diff3` keeps exact, so in the other styles that rule is used only where both sides only added.

## Stashing

```kotlin
val stash = repository.stash.push(person = me)                       // null when there was nothing to stash
repository.stash.push(message = "spike", untracked = true, keepIndex = true, person = me)
repository.stash.push(paths = listOf("src/Parser.kt", "*.md"), person = me)  // only those: git's pathspecs
repository.stash.push(all = true, person = me)                       // ignored files too, as --all
val hunks = repository.stash.choices()                                // as git stash --patch offers them
repository.stash.push(chosen = hunks.filter { it.path == "notes.md" }, person = me)
repository.stash.list().forEach { println(it) }                      // stash@{0}: On main: spike
when (val back = repository.stash.pop(1)) {                          // or apply(1), which keeps it
    StashApplied.Applied -> {}
    is StashApplied.Conflicted -> back.conflicts.forEach { println("${it.kind} ${it.path}") }
}
repository.stash.drop(0)
repository.stash.clear()
```

`stash.push` records the changes as `git stash push` does, in git's own shape: a commit of the working tree whose parents are the commit checked out and a commit of the index, and with `untracked = true` a third, of the untracked files, which are then removed; with `all = true` the ignored files go in it too, as `--all` puts them. Paths are git's pathspecs: files, directories, patterns such as `*.md` where `*` crosses `/`, and the magic `:(glob)`, `:(icase)`, `:(literal)` and `:(exclude)` or `:!`. `stash.choices()` lists what `git stash --patch` would ask about, a change of mode, a deletion or each hunk of a file's lines, and `push(chosen = ...)` stashes those, as `--patch` does with the same answers: the stash's index is what is staged, and only the chosen changes leave the working tree. It is kept on `refs/stash`, with its reflog, and git's message, `WIP on main: 1a2b3c4 Subject`, or `On main: ` and the message given. Then the index and the working tree go back to the commit checked out, or with `keepIndex`, to what was staged; with `paths`, only those files or directories are stashed and put back, while the stash still records the whole index. A stash is made of commits, so it needs a person: given, or `user.name` and `user.email`. The same person at the same moment makes the same stash git makes, to the id, so git applies kgit's stashes and kgit applies git's.

`apply(position)` brings a stash back and keeps it; `pop` drops it as well when it applied cleanly. The stash's changes are merged into what is there now, against the commit they were stashed on, so what changed since stays: a file the stash changed that is changed and not staged here refuses it with `GitFailure.Conflict`, as git does, and nothing is written. What merged is left changed and not staged, but for files the stash added, which are staged, as git leaves them; `restoreIndex = true` stages again what was staged, as `--index` does. What conflicts is left in the index and the working tree as a merge leaves it, with markers labelled `Updated upstream` and `Stashed changes`, and comes back as `StashApplied.Conflicted`; there is no merge to commit, and a popped stash that conflicted is kept. An untracked file the stash holds that is in the working tree already is left as it is, as git leaves it, and the rest applied; then `GitFailure.Conflict` names it, and the stash is kept. `drop` and `clear` remove stashes as git's do.

Housekeeping keeps every stash: git's `gc.reflogExpire` and `gc.reflogExpireUnreachable` never reach `refs/stash`, and only a `gc.<pattern>.reflogExpire` whose pattern matches it, such as `gc.refs/stash.reflogExpire`, expires stashes, as with git.

## Worktrees

```kotlin
val task = repository.worktrees.add("/work/acme-task-12", newBranch = "task-12", person = me)  // from HEAD, checked out
Repository.open(task.path).commits.create("Done", author = me)       // an ordinary repository to work in
repository.worktrees.list().forEach { println(it) }                  // the main one first, then the rest by path
repository.worktrees.lock(task.path, "on a drive not always there")
repository.worktrees.unlock(task.path)
repository.worktrees.remove(task.path)                               // its folder and its entry; the branch stays
repository.worktrees.prune()                                         // entries whose folders are gone
```

`worktrees.add` adds a linked worktree as `git worktree add` does: a new branch with `newBranch`, made at `commitish` or `HEAD`; a detached `HEAD` with `detach`; a branch named by `commitish`, or one only a single remote has, which makes a branch to follow it; anything else `resolve` reads, detached; and with none of these, the branch named as the folder, made at `HEAD` if there is none. It is kept in git's own shape, `worktrees/<name>` in the repository and a `.git` file in the folder, so git lists, opens and removes what kgit added, and kgit what git added. The entry is named from the folder's last part, made a valid name and numbered when taken, as git names it; paths are whole, or relative where `worktree.useRelativePaths` is set, as git writes them. A sparse checkout is carried to the new worktree, and its `HEAD` reflog and a new branch's are git's.

A folder with something in it is refused, even with `force`, as git refuses it; an empty one is used. A branch checked out in another worktree, the main one's among them, is refused unless `force`, and so is a path a worktree whose folder went missing is registered at. `remove` takes the folder, ignored files and all, and the entry; one with changes, untracked files or a submodule checked out is refused with `GitFailure.Conflict` unless `discardChanges`, and a locked one unless `evenIfLocked`, as `--force` and `--force --force` are. The main working tree is never removed or locked. `prune` removes the entries of worktrees whose folders are gone or whose entries are broken, and leaves locked ones, as `git worktree prune` does. None of them touches a branch: `branches.delete` removes one.

## Submodules

```kotlin
val repository = Repository.clone(url, path, network, options = CloneOptions(checkout = true, submodules = true))
repository.submodules.list().forEach { println(it) }     // " 1a2b3c… libs/library", as `git submodule status`
repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true))
repository.submodules.add("../library.git", "libs/library")   // relative to the remote's address
repository.submodules.deinit(listOf("libs/library"))
val library = repository.submodules.open("libs/library")       // its own Repository
```

`repository.submodules` works with the repositories checked out inside this one as `git submodule` does, and keeps them where git keeps them: each one's repository in `.git/modules/<name>`, with a `.git` file in its folder that says so, so git and kgit each update what the other set up. `list()` gives each submodule the index records, with its name, path, address, the commit recorded and the commit checked out, and its state: `Current`, `Moved` to another commit, `NotCheckedOut`, or `Conflicted`. `init()` copies each one's address, resolved, into the repository's configuration, as `git submodule init` does. `update()` clones each one initialised that has no repository yet, fetches when the commit recorded is not in it, asking for that commit by its id when no branch has it, and checks it out, detached, as `git submodule update` does; `SubmoduleUpdateOptions(init = true, recursive = true)` is `--init --recursive`. A submodule's own changes are carried across where checking out allows it, and where it does not, the update stops with `GitFailure.Conflict` and nothing in it is lost. `CloneOptions(submodules = true)` is `git clone --recurse-submodules`, and each submodule is cloned whole. `add` is `git submodule add`, staging `.gitmodules` and the submodule's commit for the next commit to record. `deinit` empties a submodule's folder and removes its configuration, keeping its repository, so `update` brings it back without fetching; one with changes of its own is refused unless forced. Only the `checkout` update mode is carried out, and `none` passes a submodule over; `rebase` and `merge` are `Unsupported`.

Submodules move with the repository where it is asked, as git's `--recurse-submodules` moves them: `checkout.switchTo(target, recurseSubmodules = true)`, or `submodule.recurse` set, updates each active submodule to the commit the new commit records; `pull` does the same by `MergeOptions(recurseSubmodules)` or `submodule.recurse`; and `merge` only when `MergeOptions(recurseSubmodules = true)` asks, since git's merge never does. `fetch` fetches into the submodules checked out on demand, git's default, when a newly fetched commit records one they lack, or always or never by `recurseSubmodules = SubmoduleFetch.Yes` or `No`, `fetch.recurseSubmodules` or `submodule.<name>.fetchRecurseSubmodules`. `submodules.update` carries out `rebase` and `merge` update modes as git does, takes the tip of the branch each follows with `SubmoduleUpdateOptions(remote = true)`, as `--remote` does, and clones shallow with `depth` or, for those `.gitmodules` marks `shallow = true`, `recommendShallow`. `submodules.absorbGitDirectories()` moves a submodule's own `.git` directory into `.git/modules`, as `git submodule absorbgitdirs` does.

Checking out, merging, stashing and rebasing the repository leave what is checked out in a submodule as it is and record the commit it should be at, as git leaves it to `git submodule update`. Status says what `git status` says of a submodule, with `FileStatus.submodule` saying what changed in it: new commits, modified content, untracked content, as `submodule.<name>.ignore` or `diff.ignoreSubmodules` allows. Differences show its commit as `Subproject commit`, with `-dirty` where what it tracks changed, as `git diff` does.

`.gitmodules` is written by whoever can push, so what it says is checked before anything is fetched or written, as git checks it: a name with a `..` part, which could lead outside `.git/modules`, a path outside the working tree, into `.git` or through a symbolic link, an address that begins with `-`, and an update mode that runs a command are refused. A relative address, `../library.git`, is resolved against the address of the repository's remote, as git resolves it, and kgit fetches only from `https://`, an SSH address when there is a `GitSsh`, or `http://` on this machine: a local path and `file://` are `Unsupported`. Submodules inside submodules are followed 16 deep at most.

## Keeping a repository small

```kotlin
if (repository.housekeeping.isNeeded()) {
    val result = repository.housekeeping.run()
    println("${result.bytesBefore} bytes before, ${result.bytesAfter} after")
}
repository.housekeeping.automatic = true   // or after each fetch or commit, past git's thresholds
```

A repository that syncs for months keeps every object it was ever given or made: a loose file for each change staged or committed, and a pack for each fetch. `housekeeping.run()` does what `git gc` does:

- **Expires reflog entries**, first, as `git reflog expire --all` does: each reference's entries older than `gc.reflogExpire`, 90 days unless set, and those older than `gc.reflogExpireUnreachable`, 30 days unless set, that name a commit the reference's current value does not reach; for `HEAD`, one no reference reaches. A reflog whose reference is gone loses all of the latter. `gc.<pattern>.reflogExpire` and `gc.<pattern>.reflogExpireUnreachable` speak for the references their pattern matches, the first matching pattern in the configuration deciding, and what it leaves unset is never. `never` and `false` keep entries; `now` and `all` expire them; an age is written as git writes one, `90.days.ago`. An entry goes even when it is the newest, as git's does, and its reflog file stays. Each reflog is rewritten under its reference's lock, and one git holds locked is left for the next time. `run(expireReflogs = false)` skips this, and `housekeeping.expireReflogs()` does only this.
- **Packs.** Every object a reference, `HEAD` and git's other names such as `MERGE_HEAD` and `ORIG_HEAD`, a reflog or an index reaches, in this checkout or another of the same repository, goes into one new pack, each stored as a delta of a similar one where that is smaller. Deltas are chosen as git chooses them: objects in order by kind, by the hash git makes of their path, in which its last characters count most, and by size, each tried against the ten before it, in chains no longer than 50; `pack.window`, `pack.depth`, `pack.windowMemory` and `core.bigFileThreshold` change that. What the packs already store is kept as git's `gc` keeps it: a delta whose base goes into the new pack too is copied as it is, and not looked at again; an object stored whole is copied without being compressed again; two objects from one pack are not tried against each other when that pack stored the target whole, since whoever made it tried that already; and a chain of stored deltas longer than `pack.depth` is broken at every link past a multiple of it. Nothing is copied unless the checksum the pack's index keeps of it matches, and what fails is written from the object itself. `run(reuseDeltas = false)` finds every delta afresh, as `git repack -f` does, which is slower and can find smaller ones; `run(aggressive = true)` does what `git gc --aggressive` does, afresh, through `gc.aggressiveWindow` objects, 250 unless set, in chains up to `gc.aggressiveDepth`, 50. The pack and its index are git's, version 2, and every object is read back and checked before anything is removed. The packs and loose objects it replaces then go. A pack marked to be kept, a partial clone's packs from its remote, and git's cruft packs stay as they are.
- **Prunes.** Objects nothing reaches go once they are older than `gc.pruneExpire`, two weeks unless set, or `pruneOlderThan`; until then they stay, loose, since git or another program may be about to name them. On storage that cannot say when a file changed, memory and a browser's, they stay unless `pruneOlderThan` is `Duration.ZERO`.
- **Packs references** into `packed-refs`, under git's locks.
- **Writes a bitmap index** beside the new pack where git would: in a bare repository, or where `repack.writeBitmaps` is true, and only when the pack holds everything reachable, so not beside a kept pack, in a partial or shallow clone, or where objects are borrowed from another repository. It is git's `.bitmap` format, which `git rev-list --test-bitmap` checks and git uses as its own; `result.bitmapWritten` says whether one was written. Where the packs it replaces have bitmaps, git's or kgit's, each commit one of them covers takes what it reaches from there instead of from its trees, as git builds one, and the bitmap comes out the same as one built from scratch; `result.bitmapsReused` counts them. An old bitmap that is damaged or for another pack is passed over.
- **Writes git's commit-graph**, the same bytes `git commit-graph write --reachable` writes for the commits the references reach, in place of any git left, a split chain included, as `git gc` does; not where `core.commitGraph` or `gc.writeCommitGraph` is false, or in a shallow repository, one with grafts or one with replacements, where a graph naming a commit housekeeping removed is removed instead. kgit writes no changed-path Bloom filters, and reads no commit-graph itself.
- **Writes a reverse index**, git's `.rev` file, beside the new pack, the same file git's `index-pack` writes for it, unless `pack.writeReverseIndex` is false. A pack a clone or fetch receives gets one too, as git's does.

Where neither expiry is set, kgit uses the 90 and 30 days git documents. Some versions of git expire differently when neither is set, so where git and kgit must agree on a repository's reflogs, set both.

It takes git's own lock, `gc.pid`, so git's `gc` and kgit's never run at once: while git's is running, `run` fails with `GitFailure.Storage`. `isNeeded()` says whether the repository has passed git's thresholds, `gc.auto` loose objects, 6,700 unless set, or `gc.autoPackLimit` packs, 50. With `automatic = true`, kgit runs it after a fetch or a commit when it is needed, before the call returns; it is off unless the application turns it on.

Measured on a real history of 18,390 objects, all loose as kgit's commits leave them: 20.6 MB before, 9.6 MB after kgit's housekeeping, and 9.4 MB after `git gc` of the same objects. On a real history of 185,924 objects in one pack, as git's own `repack -ad` left it, 29.5 MB: `git gc` took 0.6 seconds and left 29.5 MB; kgit's housekeeping took 5.3 seconds and left 29.6 MB, and 12.2 seconds to find every delta afresh, leaving 24.8 MB. Of kgit's 5.3 seconds, 2.5 are reading the new pack back to check every object before anything is removed, which git does not do. Before kgit reused what packs store, its housekeeping took 13.4 seconds there. Housekeeping of that pack writing a bitmap took 15.7 seconds building it from scratch and 13.4 building it from the bitmap it had, before deltas were reused.

### Bitmap indexes

A bitmap index lists, for some of a pack's commits, every object of the pack each one reaches, so that what a set of commits reaches is a few bitmaps joined rather than a walk through every tree. kgit reads one where git or kgit wrote it, and counts with it what a push sends: everything the branches being pushed reach that the server's do not, exactly, where without a bitmap a little the server already has may be sent again, as git sends it. On that real history, counting a push of 50 commits took 10 to 50 milliseconds with a bitmap and 300 to 600 without, and reaching every object from every reference 0.5 seconds with one and 3.7 without.

Housekeeping reads every tree, as git's `gc` does: git's `pack-objects` counts with a bitmap only for a pack it sends, never for one it writes to disk, and kgit follows the same rule. A bitmap that is damaged, cut short, for another pack, or uses pseudo-merges or a version kgit does not know is passed over, and the objects counted without it; git's reverse index, `.rev`, is used where it is whole and for the same pack, and worked out from the pack's index otherwise. A multi-pack index's bitmap is not read.

## When it goes wrong

Everything that goes wrong with a repository is a `GitException`, and its `failure` says what to do about it:

| `GitFailure` | Means |
|---|---|
| `NotARepository` | There is none at the path |
| `Unsupported` | It uses something kgit does not do, named in the message: SHA-256 object names, a reftable, an extension that is not known, an address that is not HTTPS, or SSH with no `GitSsh` given, a server without partial or shallow clones when one was asked for, or one that does not report what it did with each reference pushed |
| `NotFound` | No such object, reference, file, branch or remote |
| `Ambiguous` | The beginning of an id fits more than one object |
| `Damaged` | The data is corrupt, or was made to mislead, in the repository or from the server |
| `TooLarge` | Past a limit in `GitLimits` |
| `Storage` | The files could not be read or written, or a clone's directory is not empty |
| `Network` | The server could not be reached, or the browser refused the request; or a partial clone was opened without a network and a file is not on the device |
| `Refused` | The server refused: no such repository, no access, a pack it could not take, or its own error; or staging a file that is ignored, or that is neither tracked nor there; or merging a history with nothing in common, or what is not a fast-forward when only one was allowed. A push refused for one reference is not thrown: its `PushedReference` says so |
| `Conflict` | Checking out or merging would lose work that is not committed, in the paths the message names; a merge is in progress already; or a conflict is not resolved |
| `Credentials` | The server asked for credentials and none were given, or it refused those given |

## A server someone else runs

A server is taken as untrusted, as a repository is.

- Every object received is checked against its id, with collision detection, and the pack against its checksum. What was asked for must all be there, and every commit and folder it needs, or the clone or fetch is refused.
- Nothing is given memory for what the server claims. Objects are limited by `GitLimits.maxObjectBytes`, how many it sends by `maxObjectCount`, and the references it lists by `maxReferences`. A line longer than git's protocol allows is refused before it is read.
- A reference whose name could lead out of the repository is passed over, as git passes it over.
- An answer that is cut short, malformed, or not git's ends in kgit's own error, never in a hang of kgit's making.

## Opening a repository someone else made

A repository is taken as untrusted.

- Every object is checked against its id, with SHA-1 that notices input built to collide, as git's does.
- Nothing is given memory for what it claims to be. An object or a file of the repository is at most `GitLimits.maxObjectBytes`, 128 MiB unless set, and that holds for compressed data that expands past it.
- A tree that names something `..`, `.git` or anything a file system takes for either is refused, so a path put together from what `list` gives stays below where it starts. A name may still be no name for a file on some system: kgit does not say whether it can be written.
- A reference's name cannot lead out of the repository, and a symbolic link among the references is refused. The two places git itself lets a repository point elsewhere are followed as git follows them: the `.git` file of a worktree or submodule, and the list of repositories it borrows objects from. What is found there is read as a repository or an object and never shown otherwise.
- A symbolic link in a commit is data. `read` gives the path it leads to and follows nothing.
- Nothing in a repository is run, its filters and a submodule's update command included. It is written only by a clone, a fetch, a push's remote branches, a partial clone's reads, staging, checking out, committing, merging, pulling, stashing, making branches and tags, working with submodules, and housekeeping.
- The index is checked against its checksum, and an entry whose path would lead out of the working tree or into `.git` is refused, as a tree's are.

## What it does not do

- **Run a program for a rebase's `exec`**: the application's function, `RebaseOptions.exec`, carries it out, and a plan with an exec and no function is refused. A reword that git carries on from a stop kgit began keeps the commit's own message, since git does not read the one kgit was given. Nor does a cherry-pick or revert take a strategy or `-X` options, or open an editor: its message is the commit's own, or git's.
- **Run a merge driver's program.** `merge.<name>.driver` is a program, which kgit never runs; `MergeOptions.drivers` gives a function in its place. Nor does it keep a rebase's `-X` options for carrying on: give them again to `rebases.proceed`.
- **Write a multi-pack index** while housekeeping; read a multi-pack index's bitmap or a bitmap with pseudo-merges. Nor does it rewrite the entries a reflog keeps, as `git reflog expire --rewrite` would.
- **Run a filter's program**, Git LFS's among them. Without a `GitFilter` to do its work, a checkout writes what is stored, for LFS the pointer, and a new or changed file under a filter is refused rather than staged or stashed; see [status and staging](#the-working-tree-status-and-staging).
- **Run hooks**, or a signing program: the application's `Signer` and `Verifier` sign and check instead.
- **Fetch a submodule from a local path.**
- **Run a diff driver** from `.gitattributes`, or its `textconv`, as a program: the application converts the text instead. Nor does it carry the word regexes of git's built-in drivers, or the function patterns of those not listed above. On a file with thousands of changed lines or words, kgit can settle on a different edit from git's for the same change.
- **Connect to an SSH server itself.** The application gives it a `GitSsh` that does, such as [`kgit-ssh`](../ssh)'s on a desktop; see [Over SSH](#over-ssh).
- **Follow symbolic links below `refs`**, or a `HEAD` that is one, as very old repositories have.
- **Decode an encoding the platform has no decoder for.** A commit's `encoding` header is decoded by the JVM's charsets, the browser's `TextDecoder`, iconv on Apple's systems and Linux, or the common Windows code pages; one none of them knows is read as UTF-8, with replacement characters, and `Commit.encodingKnown` is false. `i18n.logOutputEncoding` is not read: kgit's text is Kotlin's own strings.

## How it is checked

git is what correct means. The tests read repositories the installed git wrote, in each way it has stored them, and compare every answer with git's own, on each target; [`fixtures/make-fixtures.py`](fixtures/make-fixtures.py) writes them. A test for the JVM does the same for any repository on the machine:

```bash
KGIT_REPOSITORY=/path/to/any/repository ./gradlew :core:jvmTest --rerun --tests '*AgainstGitTest*'
```

Cloning and fetching are checked against a server of git's own: the tests serve repositories with the installed git's `git http-backend`. On the JVM, `git fsck --strict` finds nothing wrong in each clone, whole, single-branch, partial and shallow, and git can fetch into each and read a partial clone's files. On every target, each shallow clone, fetch and deepening holds exactly the commits, references and record of where history stops that git's own shallow clone of the same repository holds after the same steps; on the JVM, git and kgit also fetch into and deepen each other's shallow clones. A JVM with a heap of 96 MiB clones 256 MiB (`./gradlew :core:jvmLargeTest`). What a hostile server might send is tried on every target with a scripted one.

Status and staging are checked against git on the JVM: `git status --porcelain=v2` and kgit agree on working trees git made, ignore rules at every level, a file changed in the moment its index was written, line endings under each `core.autocrlf` and `.gitattributes`, and the executable bit; what kgit stages is what `git add` stages, and git reads the index kgit wrote, in each version. On every target, kgit reads a working tree git left part way through some work, with a conflict, in each index version, and says what git said of it.

Committing is checked against git doing the same in a copy of the same repository, with the same people and times: first, ordinary, amended, empty and detached commits have git's ids, branches and tags made, renamed and deleted leave git's references and configuration, the reflogs read the same in `git reflog`, and `git fsck --strict` is content. On every target, a file committed to a repository git made has the id git gave the same commit.

Ignore patterns are checked against `git check-ignore`: 34 patterns, stars, classes, escapes and anchors among them, on 48 paths.

Differences are checked against `git diff`: between two commits, staged and unstaged, with renames and without, the files and the patch to the byte, binary files, modes, links, CRLF and a last line without a newline among them, and random edits to text of repeated lines, where the place a hunk goes is a choice; `git apply` takes the patch and gives the same tree. On every target, the same between two commits git made. On three real histories, 21,621 changed files, `Minimal` and `Patience` give git's hunks for every one, `Myers` for all but 8, `Histogram` for all but 15, and the word diff git's words for all but 12.

Pushing is checked against git's own server, which takes each push strictly and keeps it with `git index-pack`: branches, a new branch, an annotated tag and a deletion pushed at once, one of them refused by a hook of the server's, and `git fsck --strict` content with what it holds; a push that is not a fast-forward, one whose commits on the server are not here, a forced one whose lease is stale and one that is not, and a tag moved; partial and shallow clones pushing what they made; credentials, a network failure and cancelling, after which nothing has changed on either side. On the JVM, the objects chosen are exactly what `git rev-list --objects` lists, and `git index-pack --strict` takes the pack kgit writes. On every target, the same pushes, with what git then says the server holds.

Checking out is checked against git doing the same in a copy of the same repository: the files, their modes and links, the index and `HEAD` are what `git checkout`, `git checkout --force`, `git switch` and `git restore` leave, line endings under each `core.autocrlf`, and git calls the result clean. On every target, a repository git made is checked out from nothing and between branches and a tag, with each file as the commit has it and the status clean after, and a clone is checked out as it is made, a partial one in one more request.

The other targets reach the server when it runs by itself, with its address given as they are built:

```bash
./gradlew :core:testServer
```

```bash
KGIT_TEST_SERVER=http://localhost:8765 ./gradlew :core:macosArm64Test
```

A device or a container reaches it on its own `localhost`: `adb reverse tcp:8765 tcp:8765`, `docker run --network host`, or `ssh -R 8765:localhost:8765`. In a browser the tests go through the server's proxy, and also check that a request straight to it is refused and explained. Without the address, they pass over what needs the server.

These tests run on every target: they have passed on the JVM, on Android 7, on the iOS simulator, on macOS, in Chrome as JavaScript and as wasm, on Debian 12 on both architectures and on Windows 10. They have not been run on an iPhone, or on an Android phone.

## Dependencies and notices

kotlinx-coroutines, Ktor's client core, which cloning and fetching use, and kgit-ewah, whose EWAH bitmaps are the ones git's bitmap indexes are made of; the application brings the engine. Decompression and SHA-1 are in Kotlin here, so that every target gives the same answer for the same bytes. The SHA-1 is derived from jgit's and from sha1collisiondetection, whose notices are in [`NOTICE`](NOTICE), and in the sources and JVM jars. **An application that ships kgit has to show them**, as it does its other open-source notices: the Android, native and web artifacts do not carry the file.
