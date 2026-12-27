---
name: com-oddlyclever-kgit-kgit-ssh
description: >-
  Clone, fetch and push a git repository over SSH from a desktop app or
  command-line tool in Kotlin, natively or on the JVM, with the keys, agent,
  ~/.ssh/config and known hosts the person already has: git@github.com:owner/repo
  and ssh:// addresses for kgit, by starting the ssh program installed on
  macOS, Linux or Windows. Use instead of running ssh or git in a process,
  bundling JSch, sshj or MINA, or asking for a private key. Tells an unknown
  host, a changed host key and a refused key apart. Not for Android, iOS or
  the browser, which have no ssh to start: use HTTPS there.
license: Apache-2.0
compatibility: Native callers need Kotlin 2.5 or later; JVM callers do not.
metadata:
  version: "0.1.0"
  repository: https://github.com/oddlyclever/kgit
---

# kgit-ssh

One class, `InstalledSsh`, which is a `GitSsh` for `com.oddlyclever.kgit:kgit`. Package `com.oddlyclever.kgit.ssh`.

```kotlin
val network = GitNetwork(httpClient, ssh = InstalledSsh())
val repository = Repository.clone("git@example.com:acme/notes.git", path, network)
```

Everything else is kgit's own API; its skill covers it.

Natively it needs Kotlin 2.5 or later: the native klibs are published as one Kotlin Archive, which earlier Kotlin does not read. The JVM artifact has no such floor.

## When to use it, and when not

- A desktop app or command-line tool on macOS arm64, Linux x64 or arm64, or Windows x64, native or on the JVM.
- In code shared with Android, iOS or the web, take a `GitSsh?` and give `InstalledSsh()` from the desktop source sets. The artifact has no target for the others.
- With an SSH library of the application's own, implement kgit's `GitSsh` instead.

## What an agent gets wrong

**It never asks the person anything.** There is no callback for a passphrase, a password or "accept this host?", and no terminal prompt. A key with a passphrase works only when an agent holds it. Do not try to answer a prompt; handle the failure.

**The reason is in the cause.** A failure is a `GitException`, as everywhere in kgit. Where there is something to put right, its `cause` is an `SshException` with a `problem`:

| `SshProblem` | `GitFailure` | Tell the person |
|---|---|---|
| `NoProgram` | `Unsupported` | OpenSSH is not installed, or not on the `PATH` |
| `UnknownHost` | `Refused` | Connect once with `ssh` in a terminal, check the key shown, accept it |
| `ChangedHostKey` | `Refused` | The server may not be the real one. Find out why its key changed. Never offer to continue |
| `RefusedKey` | `Credentials` | The server knows none of their keys, or the key's passphrase is not in an agent |

Match on `problem`, not on the message. No network and a repository that is not there have no `SshException`: they are `GitFailure.Network` and `GitFailure.Refused`.

**There is no way to turn host key checking off**, and none should be built, by writing to `known_hosts` for the person or by a wrapper that adds `StrictHostKeyChecking=no`. The person's own `~/.ssh/config` decides.

**`program` is a full path**, `InstalledSsh("/opt/openssh/bin/ssh")`, never a name, a command line with options, or a batch file. Leave it out to use the `PATH`. Options belong in the person's `~/.ssh/config`.

**`core.sshCommand`, `GIT_SSH` and `GIT_SSH_COMMAND` are not used.** Never read the first from a repository and pass it as `program`: the repository would choose what runs.

**It does not limit which hosts are reached.** A submodule may name any. To limit them, wrap it: a `GitSsh` that checks `request.host`, throws `GitException(GitFailure.Refused, ...)` or calls `installed.connect(request)`.

**A security key or an agent may still wait for a touch or a confirmation.** Show that the operation is running, and let it be cancelled; cancelling ends `ssh`.

On Windows, a repository path with a double quote is refused.
