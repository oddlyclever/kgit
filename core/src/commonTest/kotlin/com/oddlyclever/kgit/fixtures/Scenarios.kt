package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.Contents
import com.oddlyclever.kgit.Depth
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.TransferProgress
import com.oddlyclever.kgit.UpdateKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.internal.Shallow
import com.oddlyclever.kgit.internal.inBrowser
import com.oddlyclever.kgit.internal.removeAll
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.toList
import kotlin.random.Random
import kotlin.time.Instant

/**
 * What cloning and fetching must do, against the test server. Every target runs these: the JVM with a server it starts,
 * the rest with the one KGIT_TEST_SERVER names. Each is given storage and a path to clone into.
 */
internal class Scenarios(private val served: Served, private val mode: String = "git") {

    private fun answer(answers: List<String>, kind: String) = answers.filter { it.startsWith("$kind ") }.map { it.removePrefix("$kind ") }

    /** The references git has, `name id peeled`, as a clone of them should call them. */
    private fun references(answers: List<String>): Map<String, String> = answer(answers, "ref").associate { line ->
        val parts = line.split(' ')
        parts[0] to parts[1]
    }

    suspend fun whole(storage: WritableGitStorage, path: String): Repository {
        val answers = served.answers("history.git")
        val seen = mutableListOf<TransferProgress>()
        val repository = Repository.clone(served.url(mode, "history.git"), path, served.network(), storage, progress = seen::add)
        assertFalse(repository.isPartial)
        assertFalse(repository.isBare)
        assertTrue(seen.isNotEmpty() && seen.last().objectsReceived == seen.last().objects)
        val expected = references(answers)
        val branches = expected.filterKeys { it.startsWith("refs/heads/") }.mapKeys { "refs/remotes/origin/" + it.key.removePrefix("refs/heads/") }
        val tags = expected.filterKeys { it.startsWith("refs/tags/") }
        assertEquals(branches + tags, repository.references.all().filter { it.symbolicTarget == null }.associate { it.name to it.id.toString() } - "refs/heads/main")
        assertEquals("refs/remotes/origin/main", repository.references.find("origin/HEAD")?.symbolicTarget)
        val head = repository.references.head()
        assertTrue(head is Head.Branch && head.name == "refs/heads/main" && head.id.toString() == expected["refs/heads/main"])
        // Every file of main is there, as git lists it.
        for (line in answer(answers, "file")) {
            val (mode, _, idAndPath) = line.split(' ', limit = 3)
            val (id, file) = idAndPath.split('\t', limit = 2)
            val read = repository.files.read(head.id, file)
            assertEquals(id, read.id.toString())
            assertEquals(mode == "120000", read.mode == FileMode.SymbolicLink)
        }
        assertEquals(4, repository.history.from(head.id).count())
        return repository
    }

    suspend fun singleBranch(storage: WritableGitStorage, path: String): Repository {
        val expected = references(served.answers("history.git"))
        val repository = Repository.clone(served.url(mode, "history.git"), path, served.network(), storage, CloneOptions(branch = "side", singleBranch = true))
        val names = repository.references.all().map { it.name }.toSet()
        // The branch, and the tags on its history: v1.0 is on the commit side began from, light on side itself.
        assertEquals(setOf("refs/heads/side", "refs/remotes/origin/side", "refs/tags/light", "refs/tags/v1.0"), names)
        assertEquals(expected["refs/heads/side"], repository.references.find("side")?.id?.toString())
        assertEquals("refs/heads/side", (repository.references.head() as Head.Branch).name)
        return repository
    }

    /**
     * Housekeeping in a partial clone: the packs from its remote stay as they are, marked as its remote's, and only what
     * the clone made itself is packed; a file it never fetched is still not on the device, and is not fetched.
     */
    suspend fun partialHousekeeping(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(served.url(mode, "history.git"), path, served.network(), storage, CloneOptions(contents = Contents.WhenOpened))
        val head = repository.resolve("HEAD")
        val readme = repository.files.read(head, "README.md").text()
        val packs = "$path/.git/objects/pack"
        val before = storage.list(packs).sorted()
        assertTrue(before.count { it.endsWith(".promisor") } >= 2, "the clone's pack and the one a read fetched: $before")
        // Something of its own, which nothing on the server has: an annotated tag.
        repository.tags.create("local", head, "Made here", Person("A. Author", "author@example.com", Instant.fromEpochSeconds(1_700_000_000)))
        val requests = served.requests.size

        val result = repository.housekeeping.run()
        assertEquals(1, result.objectsPacked, "$result")
        assertEquals(0, result.packsRemoved, "$result")
        val after = storage.list(packs).sorted()
        assertTrue(after.containsAll(before), "the remote's packs stay: $before, $after")
        assertEquals(before.count { it.endsWith(".promisor") }, after.count { it.endsWith(".promisor") })
        assertEquals(before.count { it.endsWith(".pack") } + 1, after.count { it.endsWith(".pack") })
        assertEquals(readme, repository.files.read(head, "README.md").text())
        assertFalse(repository.files.isOnDevice(head, "run.sh"))
        assertEquals(requests, served.requests.size, "housekeeping fetches nothing")
        assertEquals("Made here\n", (repository.objects.read(repository.resolve("local")) as com.oddlyclever.kgit.Tag).message)
        repository.close()
    }

    suspend fun partial(storage: WritableGitStorage, path: String): Repository {
        val answers = served.answers("history.git")
        served.requests.clear()
        val repository = Repository.clone(served.url(mode, "history.git"), path, served.network(), storage, CloneOptions(contents = Contents.WhenOpened))
        assertTrue(repository.isPartial)
        val head = repository.resolve("HEAD")
        val requests = served.requests.size

        // History and every folder are here, and need no network.
        assertEquals(4, repository.history.from(head).toList().size)
        val readme = repository.files.find(head, "README.md")!!
        assertEquals(setOf("README.md", "docs", "link", "run.sh", "src"), repository.files.list(head).map { it.name }.toSet())
        assertFalse(repository.files.isOnDevice(head, "README.md"))
        assertTrue(repository.files.isOnDevice(head, "docs"))
        assertEquals(requests, served.requests.size)

        // A file is fetched the first time it is read, once, and then read from the device.
        assertEquals("# history\n\nNow longer.\n", repository.files.read(head, "README.md").text())
        val afterFirst = served.requests.size
        assertTrue(afterFirst > requests)
        assertTrue(repository.files.isOnDevice(head, "README.md"))
        assertEquals(readme.id, repository.files.read(head, "README.md").id)
        assertEquals(afterFirst, served.requests.size)

        // Opened again without a network, what is on the device reads and what is not says why it cannot.
        repository.close()
        val offline = Repository.open(path, storage)
        assertEquals("# history\n\nNow longer.\n", offline.files.read(head, "README.md").text())
        val needed = assertFailsWith<GitException> { offline.files.read(head, "run.sh") }
        assertEquals(GitFailure.Network, needed.failure)

        // And with a network that cannot reach the server, the same.
        val nowhere = Repository.open(path, storage, network = served.nowhere())
        val unreached = assertFailsWith<GitException> { nowhere.files.read(head, "run.sh") }
        assertEquals(GitFailure.Network, unreached.failure)
        assertFalse(nowhere.files.isOnDevice(head, "run.sh"))
        offline.close()
        nowhere.close()
        assertEquals(answer(answers, "without-blobs").single().toInt() + 1, repository.objectCount())
        return repository
    }

    /**
     * A fetch that prunes what the server deleted, before taking a name only then free, and a tag the server moved,
     * refused until a rule that takes tags may force it; with a reflog line for each reference made or moved.
     */
    suspend fun pruning(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        val repository = Repository.clone(served.url(mode, copy), path, served.network(), storage)
        served.change(copy, 1)
        repository.fetch()
        served.change(copy, 2)
        served.change(copy, 3)
        served.change(copy, 4)
        val person = Person("C. Committer", "committer@example.com", kotlin.time.Instant.fromEpochSeconds(1_800_000_000), 0)

        val first = repository.fetch(prune = true, pruneTags = true, person = person)
        val kinds = first.updates.associate { it.name to it.kind }
        assertEquals(UpdateKind.Pruned, kinds["refs/remotes/origin/fresh"], "$first")
        assertEquals(UpdateKind.Pruned, kinds["refs/tags/v2.0"], "$first")
        assertEquals(UpdateKind.Created, kinds["refs/remotes/origin/fresh/inner"], "$first")
        assertEquals(UpdateKind.Forced, kinds["refs/remotes/origin/side"], "$first")
        val light = first.updates.single { it.name == "refs/tags/light" }
        assertEquals(UpdateKind.Refused, light.kind)
        assertEquals("would clobber existing tag", light.reason)
        assertEquals(null, repository.references.find("refs/remotes/origin/fresh")?.takeIf { it.name == "refs/remotes/origin/fresh" })
        assertEquals(null, repository.references.find("refs/tags/v2.0"))
        val top = path.trimEnd('/')
        val log = storage.open("$top/.git/logs/refs/remotes/origin/fresh/inner")!!.let { f -> f.read(0, f.size.toInt()).decodeToString().also { f.close() } }
        assertTrue(log.endsWith("\tfetch --prune --prune-tags origin: storing head\n"), log)
        // fresh's reflog went with it: what is there now is the directory fresh/inner's is in.
        assertEquals(com.oddlyclever.kgit.StorageKind.Directory, storage.stat("$top/.git/logs/refs/remotes/origin/fresh")?.kind)

        // Forced, the tag the server moved moves here too.
        val forced = repository.fetch(tags = true, force = true, person = person)
        assertEquals(UpdateKind.Forced, forced.updates.single { it.name == "refs/tags/light" }.kind, "$forced")
        assertEquals(repository.references.find("refs/remotes/origin/main")!!.id, repository.objects.read(repository.references.find("refs/tags/light")!!.id).let { (it as? Tag)?.target ?: it.id })
        repository.close()
    }

    suspend fun fetch(storage: WritableGitStorage, path: String, contents: Contents): Pair<Repository, String> {
        val copy = served.copy("history.git")
        val repository = Repository.clone(served.url(mode, copy), path, served.network(), storage, CloneOptions(contents = contents))
        assertEquals("nothing new", repository.fetch().toString())

        served.change(copy, 1)
        val first = repository.fetch().updates.associate { it.name to it.kind }
        assertEquals(
            mapOf(
                "refs/remotes/origin/main" to UpdateKind.FastForward,
                "refs/remotes/origin/fresh" to UpdateKind.Created,
                "refs/tags/v2.0" to UpdateKind.Created,
            ),
            first,
        )
        val expected = references(served.answers(copy))
        assertEquals(expected["refs/heads/fresh"], repository.references.find("origin/fresh")?.id?.toString())
        assertEquals(expected["refs/tags/v2.0"], repository.references.find("v2.0")?.id?.toString())

        served.change(copy, 2)
        val second = repository.fetch().updates.associate { it.name to it.kind }
        assertEquals(mapOf("refs/remotes/origin/side" to UpdateKind.Forced, "refs/tags/light" to UpdateKind.Refused), second)
        val after = references(served.answers(copy))
        assertEquals(after["refs/heads/side"], repository.references.find("origin/side")?.id?.toString())
        assertEquals(expected["refs/tags/light"], repository.references.find("light")?.id?.toString())
        assertEquals(contents != Contents.All, repository.isPartial)
        if (repository.isPartial) assertFalse(repository.files.isOnDevice(repository.resolve("origin/fresh"), "fresh.txt"))
        assertEquals("fresh\n", repository.files.read(repository.resolve("origin/fresh"), "fresh.txt").text())
        return repository to copy
    }

    /**
     * kgit's clone holds what git's does: the same commits where history stops, the same commits, and the same
     * references; and kgit's history ends at each commit where it stops.
     */
    private suspend fun sameAsGit(repository: Repository, storage: WritableGitStorage, path: String, git: List<String>) {
        val stops = Shallow.read(storage, "$path/.git", GitLimits())
        assertEquals(answer(git, "shallow").toSet(), stops.map { it.toString() }.toSet(), "where history stops")
        assertEquals(stops.isNotEmpty(), repository.isShallow())
        val references = repository.references.all().filter { it.symbolicTarget == null }
        assertEquals(
            answer(git, "ref").filter { !it.startsWith("refs/remotes/origin/HEAD ") }.toSet(),
            references.map { "${it.name} ${it.id}" }.toSet(),
            "references",
        )
        val commits = HashSet<String>()
        for (reference in references) repository.history.from(repository.objects.commit(reference.id).id).collect { commits += it.id.toString() }
        assertEquals(answer(git, "commit").toSet(), commits, "commits")
        for (stop in stops) assertEquals(listOf(stop), repository.history.from(stop).toList().map { it.id })
    }

    /** A name for git's clone that no other test uses. */
    private fun named(what: String) = "$what-${Random.nextLong().toULong()}"

    /** A clone by depth, by date, and of one branch by depth, each as git makes it. */
    suspend fun shallow(storage: WritableGitStorage, path: String) {
        suspend fun check(options: CloneOptions, vararg git: String) {
            val at = "$path/${named("kgit")}"
            val repository = Repository.clone(served.url(mode, "history.git"), at, served.network(), storage, options)
            sameAsGit(repository, storage, at, served.git("history.git", named("git"), "clone", *git))
            assertTrue(repository.isShallow(), "$options")
            repository.close()
        }
        check(CloneOptions(depth = Depth.Commits(1)), "--depth=1", "--no-single-branch")
        check(CloneOptions(depth = Depth.Commits(2), branch = "main", singleBranch = true), "--depth=2", "--single-branch", "--branch=main")
        check(CloneOptions(depth = Depth.Since(Instant.fromEpochSeconds(THIRD))), "--shallow-since=@$THIRD", "--no-single-branch")
        check(CloneOptions(depth = Depth.Commits(1), contents = Contents.WhenOpened), "--depth=1", "--no-single-branch", "--filter=blob:none")
    }

    /**
     * A shallow clone fetched into, deepened by a count, back to a date, cut afresh and made whole, each step as git
     * does it to its own shallow clone of the same repository.
     */
    suspend fun shallowFetch(storage: WritableGitStorage, path: String): Pair<Repository, String> {
        val copy = served.copy("history.git")
        val git = named("git")
        val repository = Repository.clone(served.url(mode, copy), path, served.network(), storage, CloneOptions(depth = Depth.Commits(1)))
        sameAsGit(repository, storage, path, served.git(copy, git, "clone", "--depth=1", "--no-single-branch"))
        assertEquals("nothing new", repository.fetch().toString())

        served.change(copy, 1)
        repository.fetch()
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch"))
        assertTrue(repository.isShallow())
        served.change(copy, 2)
        repository.fetch()
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch"))

        repository.deepen(1)
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch", "--deepen=1"))
        repository.fetch(depth = Depth.Since(Instant.fromEpochSeconds(SECOND)))
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch", "--shallow-since=@$SECOND"))
        repository.fetch(depth = Depth.Commits(2))
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch", "--depth=2"))
        repository.fetch(depth = Depth.Whole)
        sameAsGit(repository, storage, path, served.git(copy, git, "fetch", "--unshallow"))
        assertFalse(repository.isShallow())
        assertEquals(storage.kind("$path/.git/shallow"), null)
        return repository to copy
    }

    /**
     * A clone checked out as it is made: every file of the branch is there and the status is clean. A partial clone
     * fetches what it checks out in one more request, not one for each file.
     */
    suspend fun checkedOut(storage: WritableGitStorage, path: String) {
        val url = served.url(mode, "history.git")
        served.requests.clear()
        Repository.clone(url, "$path/plain", served.network(), storage, CloneOptions(contents = Contents.WhenOpened)).close()
        val plain = served.requests.size
        served.requests.clear()
        val repository = Repository.clone(url, "$path/out", served.network(), storage, CloneOptions(contents = Contents.WhenOpened, checkout = true))
        // One more conversation: what the server can do, then the files.
        assertEquals(plain + 2, served.requests.size, "${served.requests}")
        assertTrue(repository.index.status().isClean, repository.index.status().toString())
        val head = repository.resolve("HEAD")
        assertTrue(repository.files.isOnDevice(head, "README.md"))
        assertEquals("# history\n\nNow longer.\n", storage.open("$path/out/README.md")!!.let { it.read(0, 100).decodeToString().also { _ -> it.close() } })
        repository.close()
        Repository.clone(url, "$path/whole", served.network(), storage, CloneOptions(checkout = true)).let {
            assertTrue(it.index.status().isClean)
            it.close()
        }
    }

    suspend fun credentials(storage: WritableGitStorage, path: String) {
        val url = served.url("auth", "history.git")
        val none = assertFailsWith<GitException> { Repository.clone(url, path, served.network(), storage) }
        assertEquals(GitFailure.Credentials, none.failure)
        assertNull(storage.kind(path))

        val wrong = assertFailsWith<GitException> { Repository.clone(url, path, served.network(mapOf("localhost" to GitCredentials("user", "wrong-secret"))), storage) }
        assertEquals(GitFailure.Credentials, wrong.failure)
        assertFalse("wrong-secret" in wrong.toString())

        val asked = mutableListOf<String>()
        val repository = Repository.clone(url, path, served.network(mapOf("localhost" to GitCredentials("user", "secret")), asked), storage)
        assertEquals(listOf("localhost"), asked)
        assertEquals(4, repository.history.from(repository.resolve("HEAD")).count())
        // The password is in none of the files written.
        for ((file, bytes) in storage.everything(path)) assertFalse("secret" in bytes.decodeToString(), file)
        assertFalse("secret" in GitCredentials("user", "secret").toString())

        // Asked again for a fetch, as nothing kept them.
        Repository.open(path, storage, network = served.network(mapOf("localhost" to GitCredentials("user", "secret")), asked)).fetch()
        assertEquals(listOf("localhost", "localhost"), asked)
    }

    /**
     * A repository that has moved is followed, and credentials given for one host are not sent to another a redirect
     * leads to. Not in a browser, where the proxy follows redirects or does not.
     */
    suspend fun redirected(storage: WritableGitStorage, path: String) {
        if (inBrowser) return
        val moved = Repository.clone(served.url("moved", "history.git"), "$path/moved", served.network(), storage)
        assertEquals(4, moved.history.from(moved.resolve("HEAD")).count())

        val asked = mutableListOf<String>()
        val away = Repository.clone(served.url("away", "history.git"), "$path/away", served.network(mapOf("localhost" to GitCredentials("user", "secret")), asked), storage)
        assertEquals(listOf("localhost"), asked)
        assertEquals(4, away.history.from(away.resolve("HEAD")).count())
    }

    suspend fun refusals(storage: WritableGitStorage, path: String) {
        suspend fun refused(url: String, options: CloneOptions = CloneOptions(), network: GitNetwork = served.network()): GitException {
            val thrown = assertFailsWith<GitException> { Repository.clone(url, path, network, storage, options) }
            assertNull(storage.kind(path), "$url left something behind")
            return thrown
        }
        // A server of version 0 alone that does not leave contents out, refused by name, as version 2's is below.
        refused(served.url("oldnofilter", "history.git"), CloneOptions(contents = Contents.WhenOpened)).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "partial clones")
        }
        assertFalse(Repository.clone(served.url("oldnofilter", "history.git"), path, served.network(), storage, CloneOptions(contents = Contents.WhenOpenedIfOffered)).isPartial)
        storage.removeEverything(path)
        refused(served.url("nofilter", "history.git"), CloneOptions(contents = Contents.WhenOpened)).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "partial clones")
        }
        assertFalse(Repository.clone(served.url("nofilter", "history.git"), path, served.network(), storage, CloneOptions(contents = Contents.WhenOpenedIfOffered)).isPartial)
        storage.removeEverything(path)

        assertEquals(GitFailure.Refused, refused(served.url("git", "nothing-here.git")).failure)
        assertEquals(GitFailure.NotFound, refused(served.url("git", "history.git"), CloneOptions(branch = "no-such-branch")).failure)
        assertEquals(GitFailure.Unsupported, refused("http://example.com/acme/notes.git").failure)
        assertEquals(GitFailure.Unsupported, refused("https://user:pass@example.com/acme/notes.git").failure)
        assertEquals(GitFailure.Network, refused("http://localhost:9/nothing.git", network = GitNetwork(served.client)).failure)

        // Into a directory that is there and empty, which is left there and empty.
        storage.makeDirectory(path)
        assertFailsWith<GitException> { Repository.clone(served.url("git", "nothing-here.git"), path, served.network(), storage) }
        assertEquals(emptyList(), storage.list(path))
        storage.createFile("$path/something")
        assertEquals(GitFailure.Storage, assertFailsWith<GitException> { Repository.clone(served.url("git", "history.git"), path, served.network(), storage) }.failure)
        storage.removeEverything(path)
    }

    /** A clone given a person begins the reflogs git begins as it clones; one without, or of an empty repository, none. */
    suspend fun reflogs(storage: WritableGitStorage, path: String) {
        val person = Person("C. Committer", "committer@example.com", kotlin.time.Instant.fromEpochSeconds(1_700_000_000), -300)
        val url = served.url("git", "history.git")
        Repository.clone(url, "$path/named", served.network(), storage, CloneOptions(person = person)).close()
        val line = "0000000000000000000000000000000000000000 %s C. Committer <committer@example.com> 1700000000 -0500\tclone: from $url\n"
        suspend fun log(name: String) = storage.readWhole("$path/named/.git/logs/$name", GitLimits())?.decodeToString()
        val main = Repository.open("$path/named", storage).let { r -> r.resolve("main").also { r.close() } }
        for (name in listOf("HEAD", "refs/heads/main", "refs/remotes/origin/HEAD")) assertEquals(line.replace("%s", main.toString()), log(name), name)
        Repository.clone(url, "$path/unnamed", served.network(), storage).close()
        assertEquals(null, storage.stat("$path/unnamed/.git/logs"))
        Repository.clone(served.url("git", "empty.git"), "$path/empty", served.network(), storage, CloneOptions(person = person)).close()
        assertEquals(null, storage.stat("$path/empty/.git/logs"))
    }

    suspend fun empty(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(served.url(mode, "empty.git"), path, served.network(), storage)
        val head = repository.references.head()
        assertTrue(head is Head.Unborn && head.name == "refs/heads/main", "$head")
        assertEquals(emptyList(), repository.references.all())
        assertEquals("nothing new", repository.fetch().toString())
    }

    /** A clone or fetch cancelled partway leaves no repository, and the repository as it was. */
    suspend fun cancelled(storage: WritableGitStorage, path: String) = coroutineScope {
        val clone = async {
            Repository.clone(served.url(mode, "history.git"), path, served.network(), storage) { throw CancellationException("stopped") }
        }
        assertFailsWith<CancellationException> { clone.await() }
        assertNull(storage.kind(path))

        val copy = served.copy("history.git")
        val repository = Repository.clone(served.url(mode, copy), path, served.network(), storage)
        served.change(copy, 1)
        val before = repository.references.all()
        val packs = storage.list("$path/.git/objects/pack").toSet()
        val fetch = async { repository.fetch { throw CancellationException("stopped") } }
        assertFailsWith<CancellationException> { fetch.await() }
        assertEquals(before, repository.references.all())
        assertEquals(packs, storage.list("$path/.git/objects/pack").toSet())

        // A failure, as cancelling, leaves it as it was; and afterwards a fetch brings it all.
        val broken = Repository.open(path, storage, network = served.nowhere())
        assertEquals(GitFailure.Network, assertFailsWith<GitException> { broken.fetch() }.failure)
        assertEquals(before, repository.references.all())
        assertEquals(3, repository.fetch().updates.size)
    }

    /** In a browser, a request straight to a server that does not allow the page is refused, and says what to do. */
    suspend fun browser(storage: WritableGitStorage, path: String) {
        if (!inBrowser) return
        val refused = assertFailsWith<GitException> { Repository.clone(served.url("git", "history.git"), path, served.network(direct = true), storage) }
        assertEquals(GitFailure.Network, refused.failure)
        assertContains(refused.message!!, "proxy")
    }

    private suspend fun Repository.objectCount(): Int = objects.count().toInt()
}

/** When the test repositories' second and third commits were made, by their committer's dates. */
private const val SECOND = 1_700_007_200L
private const val THIRD = 1_700_010_800L

internal suspend fun WritableGitStorage.removeEverything(path: String) = removeAll(path)

internal suspend fun WritableGitStorage.createFile(path: String) = create(path).close()
