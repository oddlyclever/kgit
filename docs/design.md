# Design

The decisions behind kgit, why each was made, and where kgit differs from git on purpose. How to use it is in each module's README.

## What it is for

An application that wants to work with git from inside itself: keep a person's documents under version history, sync a folder of notes through a hosted repository, show a project's history, or commit and push a change made on a phone. On a desktop it can start `git` if one is installed. On iOS and in a browser there is none to start, and on Android none to rely on.

It is the client side of git. These are not goals: a git server, a replacement for the command line and its output, a user interface, and a hosting service's API, such as pull requests.

## Principles

### git itself is what correct means

What kgit writes, git reads, and the other way round, in the same folder. Correct is what git does with the same repository, not what another library does, so the tests use repositories git made, do the same work with git, and compare. Rules git does not document are worked out from its answers.

**git's own code is not used.** git is under the GPL and its diff engine under the LGPL, and kgit under the Apache licence.

### Common Kotlin

A binding to libgit2 would need a native build for each platform, a Java binding of its own and a separate build for browsers, and its licence, the GPL with a linking exception, is refused by some. So kgit is Kotlin, in common code. Decompression and SHA-1 are too: every target then gives the same answer for the same bytes, and a browser's own decompression cannot say where an object in a pack ends.

Only files are read and written with each platform's own calls, about a hundred lines each. Storage is behind a small interface, with disk, memory and a browser's private storage as implementations, and an application can give its own.

JGit is a reference, for how it handles a hard case, not a model: kgit follows neither its classes nor its names. Where a file is derived from it, the file says so and keeps its notice.

### Where git would run a program, kgit asks the application

kgit starts no program. iOS and browsers cannot, and a repository must never choose one. In each place git would start one, the application gives a function or an object that gets what git would give the program: merge drivers, `textconv`, a rebase's `exec`, signing and checking signatures, filters, and the connection to an SSH server. Where none is given, kgit does what git does without the program, or refuses and says which one was needed.

The modules `kgit-ssh` and `kgit-lfs` are two such answers, ready-made. They are apart so that an application that does not include `kgit-ssh` can be sure that nothing is started.

### A repository is not trusted

A repository or a server made to do harm ends in an error, never in a file outside the working tree. Every object is checked against its id, with SHA-1 that notices input built to collide. Sizes are limited, whatever a file claims. Names that lead into `.git` or out of the tree are refused. Credentials go only to the host they were given for.

## Decisions by area

### The network

The application passes its own Ktor client. Fetching speaks version 2 of git's protocol, and version 0 where a server has no other. Pushing speaks version 0, since git has no newer one for it.

Cloning is in the same module as reading, because a partial clone fetches files as they are read. The price is Ktor's client core as a dependency of an application that only reads.

### Differences

Three algorithms, the repository's `diff.algorithm` choosing when a call does not: Myers, from his paper, with git's two shortcuts for large files; `Minimal`, without the shortcut that can miss the shortest edit; and `Histogram`, written from its description. On three real histories, 21,621 changed files, the hunks are git's for all but 8 with Myers, for every one with `Minimal`, and for all but 15 with `Histogram`.

### Conflicts

A merge that conflicts can hand its conflicts to a resolver the application gives. It sees the whole merge, with the repository at both sides and their common ancestor, so that one that needs the whole project to judge, a coding agent's for instance, can read it. Its answers are proposals: kgit checks each one, and the application decides which to take. kgit has one resolver of its own, which knows only exact rules.

### Rebase and stash take data

`git rebase -i` opens an editor and `git stash --patch` asks questions. An application has neither, so a rebase takes its plan, and a stash its hunks, as values.

### Housekeeping

A repository that syncs for months on a phone needs collecting, so kgit does what `git gc` does: it reuses the deltas packs already hold, writes `.rev` files and the commit-graph as git writes them, and bitmaps in bare repositories. It then reads the new pack back and checks every object before it removes anything, which git does not. On a history of 185,924 objects it took 5.3 seconds where `git gc` took 0.6, and left a pack of the same size.

### Bitmaps

git's bitmap indexes are EWAH-compressed, and `kgit-ewah` is a port of JavaEWAH, which writes the same bytes. It is a module of its own because it is derived work under its own notice, and of use without git.

### SSH

kgit speaks git's protocol over a two-way stream, and the application gives the stream. `kgit-ssh` gets one from the `ssh` the person has, with their keys, agent and known hosts. It never asks a question, so what would have been one is an error that says what to put right, and nothing turns off the checking of host keys. Addresses are taken more strictly than by git: a host or user with a character a shell gives a meaning to is refused.

An SSH client of kgit's own, which phones would need, is not written.

### Filters and Git LFS

A file under a filter that kgit was given nothing for is not stored: storing it as it is would put in the history what the filter is there to keep out. git stores it, where the filter is not set up. The application can say it does without that filter.

`kgit-lfs` uses `git-lfs`'s own folder, so that both can work in one repository. It differs where an application differs from a terminal:

- A file that cannot be downloaded leaves its pointer and is reported, and the checkout goes on, where `git-lfs` stops. An application is often without a connection, and has to be able to switch branches.
- An upload that fails does stop the push, since others would get pointers to files nobody has.
- Only a failure that may pass is tried again. `git-lfs` asks nine times for a file the server says it does not have.

## Where kgit differs from git on purpose

- A date with no time zone is UTC, since common Kotlin has no local zone. A date word it does not know fails, where git ignores it.
- On a file with thousands of changed lines or words, it can settle on a different edit for the same change.
- Function names in differences come from kgit's own patterns, fitted to what git finds.
- The person's own `~/.gitconfig` is not read. What an application needs from it, such as a name, it passes.
- A submodule is cloned only from an address kgit clones from, never from a local path, and a command in `.gitmodules` is refused.
- Where neither reflog expiry is set, kgit keeps the 90 and 30 days git documents. git 2.56 itself takes them the other way round.
- A sparse checkout does not clean untracked files out of the directories it leaves.

What it does not do yet is in each module's README.
