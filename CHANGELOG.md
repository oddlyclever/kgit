# Changelog

What changes for those who use kgit, newest first. All modules are released together, at one version.

## Unreleased

### Fixed

- **kgit**, **kgit-lfs** — a connection lost part-way through a server's answer is told as `GitFailure.Network`. Lost at the wrong moment, it was taken for the end of the answer, and a short answer was told as `GitFailure.Damaged`.

## 0.1.0 (2026-12-27)

The first version, on Maven Central as `com.oddlyclever.kgit`. Native, JS and Wasm need Kotlin 2.5 or later, since each module's klibs for those targets are published as one Kotlin Archive; the JVM and Android do not.

### Added

- **kgit** — git in Kotlin, on every target, with no git installed and no native library.
  - Repositories opened from disk, memory or a browser's private storage, or cloned: whole, one branch, partial or shallow.
  - Files, branches, tags and history read; status, staging, checkout, sparse checkout and restoring.
  - Differences as `git diff` gives them, by line or word, with renames and copies.
  - Commits, branches and tags made, signed through the application where it wants.
  - Merging with git's strategies, pulling, rebasing, cherry-picking, reverting and stashing, and conflicts handed to a resolver.
  - Fetching and pushing over HTTPS, and over SSH through a connection the application gives.
  - Submodules, linked worktrees, and housekeeping as `git gc` does it, bitmap indexes and the commit-graph included.
- **kgit-ssh** — SSH through the `ssh` already installed, on macOS, Linux and Windows.
- **kgit-lfs** — Git LFS on every target, beside `git-lfs` in the same repository; transfers are tried again after a dropped connection, and downloads go on from where they broke off.
- **kgit-ewah** — EWAH compressed bitmaps, a port of JavaEWAH, until now `com.oddlyclever.kewah:kewah`. The package is now `com.oddlyclever.kgit.ewah`, and `KewahException` is `EwahException`; nothing else changed.
