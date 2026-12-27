# kgit-lfs

Git LFS for [kgit](../core). In a repository that uses it, large files are checked out as themselves and stored as pointers, as with the `git-lfs` program, which need not be installed.

```kotlin
val repository = Repository.clone(url, "/home/someone/game", network, options = CloneOptions(checkout = true), filters = listOf(Lfs()))
repository.index.stage("art/title.psd")          // stages a pointer, and keeps the file in .git/lfs
repository.commits.create("New title", me)
repository.push()                                // uploads the file, then pushes the commit
```

`com.oddlyclever.kgit:kgit-lfs`, on every target kgit has: the JVM, Android, iOS, macOS, Linux, Windows and the browser. It depends on `kgit`, and on JetBrains' kotlinx-serialization for what an LFS server says.

**Give it where the repository is opened, found or cloned.** That one line is what turns it on; having the module among the dependencies is not enough. From then on it serves every file `.gitattributes` puts under `filter=lfs`, in the submodules and linked worktrees kgit opens from that repository as well. Without it, kgit refuses to stage a new or changed file of that kind, so that a large file never goes into the history by accident.

## What it does

- **Staging and stashing** store the pointer `git-lfs` would, byte for byte, and keep the file in the repository's LFS folder. A file that is a pointer already, or is empty, is stored as it is.
- **Checking out, restoring, merging and applying a stash** put the file in the working tree, from the LFS folder, downloading first what is not there.
- **Pushing** uploads the files its commits need that the server does not have, and pushes only once they are there.
- **Status and differences** compare the pointer the file would have, and keep nothing. A difference shows the two pointers, as `git diff` does.
- **The folder is `git-lfs`'s own**, `.git/lfs`, or where the repository's `lfs.storage` says, so the two can take turns in one repository, each finding what the other kept.
- **Files are read and written a part at a time.** They may be larger than memory, and than `GitLimits.maxObjectBytes`.

## Downloading

A checkout asks the LFS server for all the files it needs at once, before it changes anything, and brings them down four at a time. Cancelled meanwhile, it has changed nothing in the working tree. What arrives is checked against its pointer before it is kept.

**A file that cannot be had does not stop the checkout.** Its pointer is checked out in its place, which is no change as far as status is concerned, and `onProblem` is told of it, with why. So a branch can be switched to with no connection, where `git-lfs` stops with an error. `fetch` brings such files later:

```kotlin
val lfs = Lfs(onProblem = { println("${it.path}: ${it.error.message}") }, onProgress = { println(it) })
val repository = Repository.open(path, network = network, filters = listOf(lfs))
repository.checkout.switchTo("main")

val fetched = lfs.fetch(repository)              // whatever is still a pointer, as `git lfs pull` does
fetched.files                                    // now in place
fetched.problems                                 // and what still could not be had
```

**To choose what comes down**, give `Lfs(LfsDownload.WhenAsked)`: a checkout then leaves pointers, `pointers(repository)` lists them with their sizes, and `fetch(repository, listOf("art/title.psd", "sounds"))` brings files, or whole folders. The settings `lfs.fetchinclude` and `lfs.fetchexclude` are followed too, except for files asked for by name.

`fetch` throws when the server cannot be reached or refuses the credentials, once what had arrived is in place.

## Uploading

A push that sends pointers first asks the LFS server which of the files it lacks, and sends those. If any cannot be sent, nothing is pushed, and the error names them. A file that is on neither this device nor the server stops the push as well, unless `lfs.allowincompletepush` is on. A push with no pointers in it asks the LFS server nothing.

## When the connection drops

A download or upload that is cut off, or that the server is too busy or broken to answer (408, 429, 500, 502, 503 or 504), is tried again by itself: after a quarter of a second, then twice as long each time up to ten seconds, or as long as the server's `Retry-After` asks, up to a minute. After eight tries in a row that bring nothing it is given up, about 36 seconds in all. `lfs.transfer.maxretries` and `lfs.transfer.maxretrydelay` change that. `git-lfs` tries again after any failure at all; here a file the server does not have, or refuses, is not asked for again.

**With no connection to begin with, nothing is tried again**, so that switching branches without one stays quick.

**A download goes on from where it broke off**, also after it was cancelled or the application was stopped, or when `git-lfs` left it so. What had arrived is kept in `.git/lfs/incomplete` until the file is whole, and is checked along with the rest; delete that folder to have the room back. An upload starts from its beginning again, as there is no other way with this kind of transfer.

## Which server, and signing in

The server is the one `git-lfs` would use: `lfs.url`, the remote's `lfsurl`, or else the remote's own address with `/info/lfs` after it, with `lfs.pushurl` and `lfspushurl` for uploads. They are read from the repository's configuration, and then from the `.lfsconfig` that comes with the files, of which only the settings `git-lfs` takes from it count.

- **Over HTTPS**, requests go through the `GitNetwork` the repository was opened with, or the push was given, and it is asked for credentials by the host that wants them. An LFS server may be another host than the repository's, and is asked for by its own name.
- **Over SSH**, the server is asked to sign in by `git-lfs-authenticate`, through the network's `GitSsh`. The files then travel over HTTPS, so the network needs its `HttpClient` all the same. A server without that command is tried over HTTPS, with the application's credentials.
- **Credentials stay with their host.** The LFS server often sends the files' requests to storage elsewhere, at a signed address; no credentials go along unless that host asks for its own. Plain HTTP is refused, but for this machine.

**Mind the client's timeouts.** A large file is one request. An `HttpClient` with a request timeout, which Ktor's CIO engine has by default, at 15 seconds, stops it part way: set `engine { requestTimeout = 0 }`, and limit how long the connection may be silent instead.

## What is kept on the device

A file kept there that is damaged is never checked out: its contents are checked against the pointer as they are copied, and the pointer is left instead. Nor is it uploaded. `git-lfs` compares only the size. `pointers` has `isOnDevice` for each file, which says whether it has arrived since, by `git lfs fetch` for one.

## What it does not do

- **Go on with an upload that broke off.** It is sent from its start.
- **Transfer in any way but `basic`**, the one every server has: a request for each file. `git-lfs`'s transfer over SSH alone, without HTTPS, is not done.
- **Work in a browser with every server.** The browser refuses a server that does not allow the page, as with kgit's own requests, and LFS storage is another host to allow it. `GitNetwork`'s proxy is used for these requests as well.
- **Lock files** on the server, or remove old ones from the LFS folder. `git lfs prune` can.
- **Read the person's own git configuration.** An `lfs.storage` set there, rather than in the repository, is not seen.
- **Undo an LFS extension.** An extension is a program that changes the file as well. A pointer that names one stays a pointer.
- **Track new kinds of file**, as `git lfs track` does. Add a line to `.gitattributes`: `*.psd filter=lfs diff=lfs merge=lfs -text`.

## How it is checked

`./gradlew :lfs:jvmTest` compares it with `git-lfs` itself: the same files staged by each give the same index and the same folder, and each then works in the other's repository. Those tests are passed over where `git-lfs` is not installed. They also share a server: what each pushes, the other clones. The rest run on every target, against servers that go by a script. `./gradlew :lfs:jvmLargeTest` stages, checks out, uploads and downloads 512 MB in a JVM given 96 MB.
