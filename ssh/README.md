# kgit-ssh

Connects [kgit](../core) to git servers over SSH by starting the `ssh` program already installed on a desktop, as git itself does. The person's own keys, agent, hardware keys, `~/.ssh/config` and known hosts are used, and the application holds none of them.

```kotlin
val network = GitNetwork(httpClient, ssh = InstalledSsh())
val repository = Repository.clone("git@example.com:acme/notes.git", "/home/someone/notes", network)
```

`com.oddlyclever.kgit:kgit-ssh`, for macOS (arm64), Linux (x64 and arm64) and Windows (x64), natively and on the JVM. It depends on `kgit` and nothing else. It is a module of its own so that kgit still starts no program: an application chooses this one, or gives `GitNetwork` a `GitSsh` of its own. Phones and the web have no `ssh` to start, so there is no target for them; there, use HTTPS.

## What it uses

- **The program.** The first `ssh` in a folder of the `PATH`, then, on Windows, the one that comes with the system. `InstalledSsh("/opt/openssh/bin/ssh")` names another by its full path. A folder of the `PATH` that is not given in full is passed over, since it could be a repository's.
- **The person's setup.** Everything `ssh` reads for itself: `~/.ssh/config` with its aliases and `ProxyJump`, keys, known hosts, and the agent. If `ssh git@example.com` works in a terminal without asking anything, this works too.
- **git's newer protocol**, asked for by sending `GIT_PROTOCOL` as git does. A server that allows no environment answers in the older one, which kgit speaks.

`ssh` is started directly and never through a shell, with no terminal and, on Windows, no window. Closing the repository's connection ends it, and so does cancelling the clone, fetch or push: `ssh` is given up to two seconds to end by itself, since it may be sharing its connection with others, unless it was in the middle of something.

## It asks nothing

Nobody is there to answer, so `ssh` is told not to ask, and what would have been a question is an error. The [`GitException`](../core) thrown has an `SshException` as its cause where there is something to put right:

| `SshProblem` | `GitFailure` | What happened | What the person can do |
|---|---|---|---|
| `NoProgram` | `Unsupported` | There is no `ssh`, or it could not be started | Install OpenSSH |
| `UnknownHost` | `Refused` | Their `ssh` has never met this host | Connect to it once with `ssh` in a terminal, check the key it shows, and accept it |
| `ChangedHostKey` | `Refused` | The host's key is not the one they know, so another server may be in its place | Find out why it changed. Do not offer to go on |
| `RefusedKey` | `Credentials` | The server accepted none of their keys, or the key has a passphrase and no agent holds it | Add the key to the server, or to the agent with `ssh-add` |

```kotlin
try {
    repository.fetch()
} catch (e: GitException) {
    when ((e.cause as? SshException)?.problem) {
        SshProblem.UnknownHost -> explainFirstConnection()
        SshProblem.RefusedKey -> explainKeys()
        else -> show(e.message)
    }
}
```

Anything else keeps kgit's own meaning: `GitFailure.Network` when the connection failed, in `ssh`'s own words, and `GitFailure.Refused` when the server's command did, for a repository that is not there, say.

An agent may still ask something of its own, such as a touch on a security key or a confirmation, and the operation waits for it. Cancel it to stop waiting. A host that does not answer is waited for as long as `ssh` does, which `ConnectTimeout` in `~/.ssh/config` sets.

## What it does not do

- **Turn off the checking of host keys.** There is no option for it. What the person's own settings say is followed.
- **Take a password or a passphrase.** A key with a passphrase works through an agent.
- **Follow a repository's settings.** `core.sshCommand` is never read, since a repository could then choose a program to run, and `GIT_SSH` and `GIT_SSH_COMMAND` are not either.
- **Pass on a path with a double quote in it, on Windows.** A Windows program is given its arguments as one line, which a quote could split, so such a path is refused.
- **Start a batch file.** It would run in a shell. Name the program itself.

## Keeping a server from choosing

A repository's submodules may name any host, and `ssh` offers its keys to whichever it is told to reach. An application that opens repositories from people it does not know can decide which hosts are allowed before `ssh` is started:

```kotlin
val installed = InstalledSsh()
val ssh = GitSsh { request ->
    if (request.host !in allowed) throw GitException(GitFailure.Refused, "${request.host} is not one of this application's servers")
    installed.connect(request)
}
```

## How it is checked

The tests clone, push and fetch through the `ssh` of the computer they run on, to a real `sshd`, and see after each that no program is left. [`fixtures/server.sh`](fixtures/server.sh) makes that server, on this computer alone, with keys, settings and known hosts of its own; nobody's `~/.ssh` is read or written. Its hosts are the cases: one that allows no `GIT_PROTOCOL`, one that says more on its error stream than a pipe holds, one reached through another, one not known, one whose key changed, one that never answers, and so on.

- `./gradlew :ssh:jvmTest` starts the server itself, on macOS and Linux.
- The native tests are given one: run `sh fixtures/server.sh serve <folder> <port>` and, with `KGIT_SSH_TEST=<folder>` in the environment, `./gradlew :ssh:macosArm64Test`, or the test program copied to a Linux machine. Without it they pass over what needs a server.
- On Windows the server is on another computer: `server.sh config` makes the client's half, its header says how, and `KGIT_SSH_REPOSITORIES` names the server's folder of repositories.
- `./gradlew :ssh:jvmLargeTest` clones 256 MB in a JVM given 96 MB.
- `KGIT_SSH_URL`, set to the address of a repository of your own, adds a clone of it with your own settings and keys.
