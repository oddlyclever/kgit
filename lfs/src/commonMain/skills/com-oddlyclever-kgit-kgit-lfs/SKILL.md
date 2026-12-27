---
name: com-oddlyclever-kgit-kgit-lfs
description: >-
  Work with Git LFS repositories in Kotlin without the git-lfs program: check
  large files out as themselves, downloading them, stage them as pointers and
  upload them on push, for kgit, on the JVM, Android, iOS, macOS, Linux,
  Windows and the browser. Use when a repository has filter=lfs in
  .gitattributes, when files show up as small text files starting
  "version https://git-lfs.github.com/spec/v1", or when kgit refuses to stage
  a file under the filter lfs. Also shows download and upload progress,
  fetches chosen files later, and parses and writes LFS pointers.
license: Apache-2.0
compatibility: Native, JS and Wasm callers need Kotlin 2.5 or later; JVM and Android callers do not.
metadata:
  version: "0.1.0"
  repository: https://github.com/oddlyclever/kgit
---

# kgit-lfs

`Lfs` is a `GitFilter` for `com.oddlyclever.kgit:kgit`. Package `com.oddlyclever.kgit.lfs`.

```kotlin
val lfs = Lfs(onProblem = { warn(it.path, it.error) }, onProgress = { show(it.bytes, it.totalBytes) })
val repository = Repository.open(path, network = network, filters = listOf(lfs))
```

Everything else is kgit's own API; its skill covers it. There is nothing to call for staging, stashing, status, differences, checking out or pushing: kgit asks the filter itself, which downloads and uploads as needed.

On native, JS and Wasm it needs Kotlin 2.5 or later: the klibs for those targets are published as one Kotlin Archive, which earlier Kotlin does not read. The JVM and Android artifacts have no such floor.

## What an agent gets wrong

**The dependency alone does nothing.** Pass `filters = listOf(Lfs())` to `Repository.open`, `Repository.find` or `Repository.clone`, everywhere the application opens a repository. Submodules and linked worktrees opened from it get it too. One `Lfs` may serve any number of repositories.

**A checkout does not fail when a file cannot be downloaded.** It leaves the pointer and tells `onProblem`, a function given to `Lfs`. Without one, the application never hears of it. `LfsProblem` has `path`, `pointer` and `error`, a `GitException` whose `failure` says whether it was the network, the credentials, or a file the server does not have.

**Give the repository a `GitNetwork`** where it is opened, even if only to check out: that is what reaches the LFS server. With `Repository.open(path, filters = ...)` alone, every file not on the device is a problem.

**`lfs.fetch(repository)` brings what is still a pointer**, and puts it in the working tree; do not call `checkout.restore` after it. `fetch(repository, listOf("art"))` brings only those files or folders. It returns `LfsFetched` with `files` and `problems`, and throws when the server cannot be reached at all. For an application where the person picks what to download, use `Lfs(LfsDownload.WhenAsked)`.

**Find such files with `lfs.pointers(repository)`**, never by looking for the text yourself. Each `LfsFile` has `path`, `pointer` (`oid`, `size`) and `isOnDevice`.

**A push throws when a large file cannot be uploaded, and nothing is pushed.** The message names the files. `GitFailure.NotFound` means a file is on neither this device nor the server: have it fetched, or restored from where it was made, rather than pushing around it.

**Turn off the client's request timeout.** A large file is one request, and Ktor's CIO engine stops a request after 15 seconds unless it is given `engine { requestTimeout = 0 }`.

**Do not wrap transfers in a retry loop of your own.** A dropped connection or a busy server is tried again already, and a download goes on from where it broke off, also in the next run of the application. What `onProblem` and `fetch` report has been given up on: offer the person `fetch` again. With no connection at all, a transfer fails at once.

**`onProgress` is called often, from a background thread**, for checkouts and pushes alike; `direction` says which. Files with the same contents count once, and the bytes go back when an upload has to start again. To stop a transfer, cancel the coroutine.

**Do not write into `.git/lfs` or make pointers by hand to stage a file.** Write the file itself into the working tree and stage it. `LfsPointer.parse(bytes)` and `LfsPointer(oid, size).text` are for reading and writing pointers elsewhere, such as in a file read from a commit: `repository.files.read` gives what is stored, which is the pointer.

**Do not set `repository.skippedFilters = setOf("lfs")`** to get past a refusal. That stores the whole file in the history. The refusal means the repository was opened without `Lfs`.

**`GitLimits.maxObjectBytes` does not limit these files**, only the pointers. To limit what is staged, check the file's size first.

A difference of an LFS file is the difference of its two pointers. Do not show it as the file's contents.
