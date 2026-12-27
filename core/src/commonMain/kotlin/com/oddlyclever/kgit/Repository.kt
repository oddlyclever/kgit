package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.Deepening
import com.oddlyclever.kgit.internal.FetchRules
import com.oddlyclever.kgit.internal.FetchTarget
import com.oddlyclever.kgit.internal.PARTIAL_FILTER
import com.oddlyclever.kgit.internal.PackItem
import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.PushCertificate
import com.oddlyclever.kgit.internal.PushSource
import com.oddlyclever.kgit.internal.RefSpec
import com.oddlyclever.kgit.internal.Repacking
import com.oddlyclever.kgit.internal.Revisions
import com.oddlyclever.kgit.internal.Shallow
import com.oddlyclever.kgit.internal.fetchMissing
import com.oddlyclever.kgit.internal.readStart
import com.oddlyclever.kgit.internal.readWhole
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A git repository: opened where it is, or cloned from a server.
 *
 * ```kotlin
 * val repository = Repository.open("/home/someone/notes")
 * val head = repository.references.head()
 * if (head is Head.Branch) {
 *     repository.history.from(head.id, limit = 20).collect { println("${it.id.abbreviated()} ${it.subject}") }
 *     println(repository.files.read(head.id, "README.md").text())
 * }
 * repository.close()
 * ```
 *
 * Its parts do the work: [references] for names, [history] for commits, [files] for the files of a commit, [index] for
 * what is staged and the status of the working tree, [checkout] for putting files there, [differences] for what changed,
 * [commits], [branches] and [tags] for recording work, [merges] for combining it, [picks] for cherry-picking and
 * reverting, [rebases] for rebasing, [stash] for setting it aside, [submodules] for the repositories inside it,
 * [objects] for anything by its id, and [housekeeping] for keeping it small; [fetch], [pull] and [push] talk to a
 * server. All of them may be used from several coroutines at
 * once, and none of them blocks the thread it is called on.
 * Fetching, pulling, pushing, staging, checking out, committing, merging, cherry-picking, reverting, rebasing, stashing,
 * branches and tags, and reading a file a partial clone has not fetched yet, write to the repository, as git writes, and
 * git can be used in it meanwhile.
 */
class Repository private constructor(
    private val storage: GitStorage,
    private val limits: GitLimits,
    /** Where git's own files are: usually the `.git` in [workingTree], and for a bare repository the repository itself. */
    val gitDirectory: String,
    private val commonDirectory: String,
    /** The directory the files are checked out in, or null when the repository is bare and has none. */
    val workingTree: String?,
    private val config: Config,
    private val network: GitNetwork?,
) {
    /** The remote that a partial clone fetches the objects it left out from, or null for a repository that has all its own. */
    private val promisor: String? = config["extensions.partialclone"]

    private val fetching = Mutex()

    /** The objects, by id. */
    val objects: ObjectDatabase = ObjectDatabase(storage, "$commonDirectory/objects", limits, promisor?.let { { ids -> fetchLeftOut(it, ids) } })

    /** Branches, tags and what is checked out. */
    val references: References = References(storage, gitDirectory, commonDirectory, limits)

    /** The files of any commit. */
    val files: RepositoryFiles = RepositoryFiles(objects)

    /** The index: what is staged, and the status of the working tree. */
    val index: Index = Index(storage, gitDirectory, commonDirectory, workingTree, config, limits, objects, references)

    private val revisions = Revisions(storage, gitDirectory, commonDirectory, limits, objects, references, index)

    /** Whether objects are read as `git replace` replaced them; see [open]. */
    private var replaceObjects = true

    private var replacementsRead: Pair<TimeMark, Map<ObjectId, ObjectId>>? = null

    init {
        objects.replacements = replacements@{
            if (!replaceObjects || config.boolean("core.usereplacerefs") == false) return@replacements emptyMap()
            // Read afresh at most once a second: every object read asks, and git reads them once for each command.
            replacementsRead?.takeIf { it.first.elapsedNow() < 1.seconds }?.let { return@replacements it.second }
            val found = references.all().filter { it.name.startsWith(REPLACE) }
                .mapNotNull { reference -> ObjectId.parseOrNull(reference.name.removePrefix(REPLACE))?.let { it to reference.id } }.toMap()
            replacementsRead = TimeSource.Monotonic.markNow() to found
            found
        }
    }

    /** What changed: between commits, the index and the working tree. */
    val differences: Differences = Differences(storage, workingTree, commonDirectory, limits, objects, index)

    /** Keeping the repository small: packing its objects, removing what nothing reaches, and packing references. */
    val housekeeping: Housekeeping = Housekeeping(Repacking(storage, gitDirectory, commonDirectory, limits, objects, references) { index.currentConfig() })

    private val recording = Recording(storage, gitDirectory, commonDirectory, workingTree == null, limits, objects, references, index) { housekeeping.afterWrite() }

    /**
     * Signs commits, tags and pushes where signing is asked for, by a call or by `commit.gpgSign`, `tag.gpgSign` or
     * `push.gpgSign`, in place of the `gpg`, `ssh-keygen` or `gpgsm` git would run, which kgit never runs. With none,
     * whatever is to be signed is refused by name rather than made unsigned.
     */
    var signer: Signer?
        get() = recording.signer
        set(value) {
            recording.signer = value
        }

    /** Checks signatures for [signatures], in place of the program git would run to verify one. */
    var verifier: Verifier?
        get() = recording.verifier
        set(value) {
            recording.verifier = value
        }

    /** What does filters' work in this repository, as it was given to [open], [find] or [clone]. */
    val filters: List<GitFilter> get() = index.filters.values.toList()

    /** What a [GitFilter] is given to work with in this repository. */
    val filtered: FilteredRepository get() = index.filtered()

    /**
     * The filters, by the name `.gitattributes` gives them, that the application does without: a file under one is stored
     * as it is in the working tree.
     *
     * Empty unless set, and then [Index.stage] and [Stashes.push] refuse a new or changed file that is under a filter.
     * git runs a program to turn such a file into what is stored, and kgit runs none: with `filter=lfs` it would put the
     * whole of a large file in the repository in place of Git LFS's pointer, and with a filter that encrypts, the file
     * unencrypted, and once pushed neither is easily taken back. Name a filter only where that does not matter, such as
     * one that only tidies what it stores.
     *
     * It has no effect on a filter in [filters], whose work is done. Checking out, status and differences do not ask.
     */
    var skippedFilters: Set<String>
        get() = index.skippedFilters
        set(value) {
            index.skippedFilters = value.toSet()
        }

    /** The signatures on commits and tags, as `git verify-commit` and `git verify-tag` find and check them. */
    val signatures: Signatures = Signatures(objects) { recording.verifier }

    /** Making commits. */
    val commits: Commits = Commits(recording)

    /** Making, renaming and removing branches. */
    val branches: Branches = Branches(recording) { worktrees.list() }

    /** Making and removing tags. */
    val tags: Tags = Tags(recording)

    /** Checking out branches, tags and commits, and restoring files. */
    val checkout: Checkout = Checkout(storage, gitDirectory, commonDirectory, workingTree, config, limits, objects, references, index, recording) { resolve(it) }

    /** Merging another branch, tag or commit into the one checked out, and the merge in progress. */
    val merges: Merges = Merges(storage, gitDirectory, workingTree, limits, objects, references, index, checkout, commits, recording, files, { history }) { resolve(it) }

    /** Checking out only part of the tree, as `git sparse-checkout` does. */
    val sparseCheckout: SparseCheckout = SparseCheckout(storage, gitDirectory, commonDirectory, workingTree, limits, index, checkout)

    /** The working trees checked out from this repository, the main one and those linked to it, as `git worktree` keeps them. */
    val worktrees: Worktrees = Worktrees(storage, gitDirectory, commonDirectory, limits, network, recording) { resolve(it) }

    /** Setting changes aside and bringing them back, as `git stash` does. */
    val stash: Stashes = Stashes(storage, gitDirectory, commonDirectory, workingTree, limits, objects, references, index, checkout, merges, recording)

    /** Cherry-picking and reverting commits. */
    val picks: Picks = Picks(storage, gitDirectory, workingTree, limits, objects, references, index, checkout, commits, recording, merges) { resolve(it) }

    /** Rebasing the branch checked out onto another, with a plan as `git rebase -i` takes one. */
    val rebases: Rebases = Rebases(storage, gitDirectory, workingTree, limits, objects, references, index, checkout, commits, recording, merges, picks, differences) { resolve(it) }

    /** The commits that led to another. */
    val history: History = History(storage, commonDirectory, limits, objects, files)

    /** The other repositories checked out inside this one, as `git submodule` works with them. */
    val submodules: Submodules = Submodules(storage, gitDirectory, commonDirectory, workingTree, limits, objects, references, files, index, network, 0)
        .also { submodules -> index.submoduleIgnore = { path -> submodules.ignoreFor(path) } }

    init {
        index.network = network
        checkout.recurse = { asked -> updateSubmodules(asked) }
        merges.recurse = { asked -> updateSubmodules(asked) }
    }

    /** Updates the active submodules after a switch or a merge, when [asked] or else `submodule.recurse` says to. */
    private suspend fun updateSubmodules(asked: Boolean?) {
        if (workingTree == null || !(asked ?: index.currentConfig().boolean("submodule.recurse") ?: false)) return
        submodules.update()
    }

    /** Whether the repository is bare: it has no files checked out. */
    val isBare: Boolean get() = workingTree == null

    /**
     * Whether the repository is a partial clone, which fetches each file's contents the first time it is read; see
     * [Contents.WhenOpened].
     */
    val isPartial: Boolean get() = promisor != null

    /**
     * Whether the repository is a shallow clone, whose history stops at commits whose parents are not here; see [Depth].
     * It changes as [fetch] and [deepen] cut or extend the history, so it is read each time.
     */
    suspend fun isShallow(): Boolean = Shallow.read(storage, commonDirectory, limits).isNotEmpty()

    /**
     * Fetches what is new from the remote [remote], as `git fetch` does: the commits of its branches, updating the
     * remote branches here, such as `origin/main`, and the tags that come with them. The repository's own branches and
     * what is checked out are not changed.
     *
     * Only the branches the remote's settings name are fetched, as git's are, and a branch moves back only where they
     * allow it, as a clone's do. A tag that is here already is not moved unless a rule that takes tags may move it, as
     * [tags] or [pruneTags] with [force] does: otherwise it is [UpdateKind.Refused], `would clobber existing tag`, as
     * git 2.20 and later refuse it. A partial clone stays partial.
     *
     * With [prune], each remote branch here that the remote's settings map to a branch the server no longer has is
     * removed, with its reflog, as `git fetch --prune` does, and reported as [UpdateKind.Pruned]; with [pruneTags] too,
     * so is each tag the server no longer has. A reference no rule maps to, and a symbolic one such as `origin/HEAD`, is
     * never removed. Unless given, each follows the remote's own setting, `remote.<name>.prune` and
     * `remote.<name>.pruneTags`, then `fetch.prune` and `fetch.pruneTags`, as git's do.
     *
     * Each reference made or moved gets a reflog line, where git keeps one, as git's fetch writes it: `fetch origin:
     * fast-forward`, `storing head` or `forced-update`, with the options given named as git names them, such as `fetch
     * --prune origin`. Who is recorded is [person], or else `user.name` and `user.email`; with neither, no line is
     * written.
     *
     * A shallow clone stays shallow: what is new comes down to where its history stops now, and that stays where it was,
     * as `git fetch` leaves it. A [depth] cuts the history afresh, from the server's branches, as `git fetch --depth`
     * and `--shallow-since` do, and [Depth.Whole] fetches the rest of it, as `git fetch --unshallow` does. Objects
     * already here are kept: a depth only says how much more to fetch, and moves where history is said to stop.
     *
     * Cancelling it, or a failure, leaves the repository as it was: what arrived is stored before any reference is
     * moved, and removed again if it was not all there. Where [Housekeeping.automatic] allows it, housekeeping may run
     * afterwards.
     *
     * @param network how to reach the remote: the one the repository was opened with unless given.
     * @param depth how much history to have afterwards; where it stops now, unless given.
     * @param prune whether to remove remote branches the server no longer has; the repository's settings, unless given.
     * @param pruneTags whether to fetch every tag and, with [prune], remove those the server no longer has, as
     *   `--prune-tags` does; the repository's settings, unless given.
     * @param tags whether to fetch every tag, not only those that come with what is fetched, as `--tags` does.
     * @param force whether every rule may move a reference anywhere, as `--force` lets it.
     * @param person who to record in the reflogs.
     * @param progress told as objects arrive.
     * @param recurseSubmodules which submodules checked out to fetch into afterwards, as `--recurse-submodules` does:
     *   each one's `submodule.<name>.fetchRecurseSubmodules`, then `fetch.recurseSubmodules`, then `submodule.recurse`,
     *   and [SubmoduleFetch.OnDemand], git's default, unless given: those whose newly fetched commit they lack.
     * @return each reference that was made, moved or removed, and each that the server moved and was left as it was.
     * @throws GitException [GitFailure.NotFound] when there is no such remote, [GitFailure.Unsupported] when the
     *   repository's storage cannot be written or the remote is not one kgit can fetch from, such as one that cannot
     *   cut history when this is a shallow clone or [depth] is given, [GitFailure.Network], [GitFailure.Refused] and
     *   [GitFailure.Credentials] for what the server or the connection did, and [GitFailure.Damaged] or
     *   [GitFailure.TooLarge] for what it sent.
     */
    suspend fun fetch(
        remote: String = "origin",
        network: GitNetwork? = this.network,
        depth: Depth? = null,
        prune: Boolean? = null,
        pruneTags: Boolean? = null,
        tags: Boolean = false,
        force: Boolean = false,
        person: Person? = null,
        recurseSubmodules: SubmoduleFetch? = null,
        progress: ((TransferProgress) -> Unit)? = null,
    ): FetchResult {
        // The reflog names the options given, in the order git's own `fetch` is given them here, then the remote.
        val named = listOfNotNull(
            when (depth) {
                is Depth.Commits -> "--depth=${depth.commits}"
                Depth.Whole -> "--unshallow"
                else -> null
            },
            "--force".takeIf { force },
            "--tags".takeIf { tags },
            prune?.let { if (it) "--prune" else "--no-prune" },
            pruneTags?.let { if (it) "--prune-tags" else "--no-prune-tags" },
        )
        val fetched = fetching(remote, network, Deepening(depth = depth), progress, prune, pruneTags, tags, force, person, (listOf("fetch") + named + remote).joinToString(" "))
        submodules.fetchInto(fetched, recurseSubmodules, network)
        return fetched
    }

    /**
     * Fetches [by] more commits of history before where a shallow clone's history stops now, as `git fetch --deepen`
     * does, along with what is new, as [fetch] does. In a repository that has all its history, it is [fetch].
     *
     * @param by how many commits further back, at least one.
     * @throws GitException as [fetch] does.
     */
    suspend fun deepen(
        by: Int,
        remote: String = "origin",
        network: GitNetwork? = this.network,
        progress: ((TransferProgress) -> Unit)? = null,
    ): FetchResult {
        require(by >= 1) { "History is deepened by at least one commit: $by" }
        return fetching(remote, network, Deepening(by = by), progress, reflog = "fetch --deepen=$by $remote")
    }

    private suspend fun fetching(
        remote: String,
        network: GitNetwork?,
        deepening: Deepening,
        progress: ((TransferProgress) -> Unit)?,
        prune: Boolean? = null,
        pruneTags: Boolean? = null,
        tags: Boolean = false,
        force: Boolean = false,
        person: Person? = null,
        reflog: String = "fetch $remote",
    ): FetchResult {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val current = index.currentConfig()
        // As git reads them: the option, then the remote's own setting, then the repository's.
        val pruning = prune ?: current.boolean("remote.$remote.prune") ?: current.boolean("fetch.prune") ?: false
        val pruningTags = pruneTags ?: current.boolean("remote.$remote.prunetags") ?: current.boolean("fetch.prunetags") ?: false
        val url = config["remote.$remote.url"] ?: notFound("The repository has no remote $remote")
        val specs = config.all("remote.$remote.fetch").mapNotNull { it?.let(RefSpec::parse) }
        if (specs.isEmpty()) notFound("The remote $remote names no branches to fetch")
        val reachable = network ?: unreachable("The repository was opened without a GitNetwork to fetch with")
        val filter = if (promisor == remote) config["remote.$remote.partialclonefilter"] ?: PARTIAL_FILTER else null
        val target = object : FetchTarget {
            override val storage = writable
            override val commonDirectory = this@Repository.commonDirectory
            override val objects = this@Repository.objects
            override val limits = this@Repository.limits
            override suspend fun current(name: String): ObjectId? = references.find(name)?.takeIf { it.name == name }?.id
            override suspend fun tips(): Collection<ObjectId> = references.all().map { it.id }
            override suspend fun leadsTo(ancestor: ObjectId, descendant: ObjectId): Boolean =
                ancestor == descendant || history.from(descendant).firstOrNull { it.id == ancestor } != null
            override suspend fun direct(): Map<String, ObjectId> = references.all().filter { it.symbolicTarget == null }.associate { it.name to it.id }
            override suspend fun remove(name: String) = recording.updates().delete(name)
            override suspend fun log(name: String, before: ObjectId?, after: ObjectId, message: String) {
                val who = person ?: recording.configuredPerson() ?: return
                recording.updates().log(name, before, after, who, message)
            }
        }
        val rules = FetchRules(prune = pruning, tags = tags || pruningTags, force = force, reflog = reflog)
        return FetchResult(com.oddlyclever.kgit.internal.fetch(target, reachable, url, specs, filter, deepening, progress, rules)).also { housekeeping.afterWrite() }
    }

    /**
     * Pushes to the remote [remote], as `git push` does: each of [pushes] sends what the server needs of it and asks the
     * server to move, make or delete the reference; with none given, the branch `HEAD` leads to, to the same name there.
     * The server's own rules, such as a hook or a protected branch, may refuse any of them, and the result says so for
     * each, in the server's words.
     *
     * A push that would leave commits on the server behind, or move a tag there, is refused before anything is sent,
     * unless [Push.force] asks for it; and then only while the server still has what this repository last fetched from
     * there, as `git push --force-with-lease` does, so that work someone else pushed meanwhile is never discarded
     * unseen. A reference the server has that is not here at all is refused as [PushStatus.FetchFirst].
     *
     * What is sent is what the server lacks, found from what it says it has: the new commits, and the files and folders
     * they bring, each stored as a delta of a similar one where that is smaller, of another sent or, in a thin pack, of
     * the server's own copy of the same file, unless the server says it takes no thin packs. A partial clone fetches a file it is to send and does not hold, as reading it would; a shallow clone
     * pushes what it has above where its history stops, as git does. Where a bitmap index is beside one of the
     * repository's packs, as housekeeping writes in a bare repository, what the server has is counted from it rather than
     * by walking its history, and exactly what it lacks is sent; without one, a little it already has may be sent again,
     * as git sends it. Afterwards the remote branches here, such as
     * `origin/main`, follow what the server took. Pushing speaks version 0 of git's protocol, which is the only version
     * git pushes with over HTTP.
     *
     * Cancelling it, or a failure, leaves the repository as it was, but for a file a partial clone fetched to send.
     * Whether the server took what was sent before then is its own matter, as with git.
     *
     * ```kotlin
     * repository.push(Push.branch("main"), Push.tag("v1.0"), atomic = true)        // both, or neither
     * repository.push(Push.branch("topic"), pushOptions = listOf("ci.skip"))       // as `git push -o ci.skip`
     * ```
     *
     * @param atomic whether every reference is to be updated or none, as `git push --atomic` asks: a reference refused
     *   here sends nothing for the rest, which are [PushStatus.AtomicPushFailed], and the server refuses them all where
     *   it refuses one.
     * @param pushOptions strings for the server, as `git push -o` sends them, such as a host's options for opening a
     *   merge request or skipping its checks; `push.pushOption` from the configuration unless given, as git reads it.
     *   None may hold a line break.
     * @param signed whether to send git's push certificate, signed by [signer], as `git push --signed` does:
     *   `push.gpgSign` unless given, and [SignedPush.Never] when that is not set either.
     * @param person who pushes, and when, for a signed push's certificate: `user.name` and `user.email` now unless given.
     * @param network how to reach the remote: the one the repository was opened with unless given.
     * @param progress told as objects are sent.
     * @return what became of each reference, in the order asked.
     * @throws GitException [GitFailure.NotFound] when there is no such remote or a push's source names nothing,
     *   [GitFailure.Unsupported] when the storage cannot be written, the remote is not one kgit can push to, or the
     *   server does not report what it did with each reference, or does not offer atomic pushes or push options when
     *   they are asked for, or takes no certificate for a push signed [SignedPush.Always], before anything is sent, [GitFailure.Refused] when the server refuses the whole
     *   push, such as a pack it could not take, or when `HEAD` is on no branch with commits and no push is given,
     *   [GitFailure.Network] and [GitFailure.Credentials] for what the server or the connection did, and
     *   [GitFailure.Damaged] for an answer git would not give.
     */
    suspend fun push(
        vararg pushes: Push,
        remote: String = "origin",
        atomic: Boolean = false,
        pushOptions: List<String>? = null,
        signed: SignedPush? = null,
        person: Person? = null,
        network: GitNetwork? = this.network,
        progress: ((PushProgress) -> Unit)? = null,
    ): PushResult {
        // As git reads push.gpgSign: a boolean, or if-asked.
        val signing = signed ?: SignedPush.of(config["push.gpgsign"]) ?: SignedPush.Never
        val certificate = if (signing == SignedPush.Never) null else {
            if (recording.signer == null) refused("A signed push is asked for, and no signer was given: set Repository.signer")
            // The time is the push's, as git stamps its certificate with the time it is made.
            val pusher = person ?: recording.configuredPerson() ?: refused("A signed push names its pusher: give a person, or set user.name and user.email")
            PushCertificate(signing == SignedPush.Always, pusher, recording.signingKeyId(pusher)) { text -> recording.signature(text, pusher) }
        }
        // As git reads push.pushOption: each value one option, and an empty one clearing those before it.
        val options = pushOptions ?: config.all("push.pushoption").fold(emptyList()) { kept, value -> if (value.isNullOrEmpty()) emptyList() else kept + value }
        require(options.none { '\n' in it || '\r' in it }) { "A push option cannot hold a line break" }
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val url = config["remote.$remote.pushurl"] ?: config["remote.$remote.url"] ?: notFound("The repository has no remote $remote")
        val reachable = network ?: unreachable("The repository was opened without a GitNetwork to push with")
        val asked = pushes.toList().ifEmpty {
            when (val head = references.head()) {
                is Head.Branch -> listOf(Push.branch(head.shortName))
                else -> refused("HEAD is on no branch with commits, so give what to push")
            }
        }
        require(asked.map { it.destination }.toSet().size == asked.size) { "Each reference is pushed once: ${asked.joinToString()}" }
        val specs = config.all("remote.$remote.fetch").mapNotNull { it?.let(RefSpec::parse) }
        val source = object : PushSource {
            override val storage = writable
            override val commonDirectory = this@Repository.commonDirectory
            override val objects = this@Repository.objects
            override val limits = this@Repository.limits
            override suspend fun resolve(name: String): ObjectId = this@Repository.resolve(name)
            override suspend fun current(name: String): ObjectId? = references.find(name)?.takeIf { it.name == name }?.id
            override suspend fun leadsTo(ancestor: ObjectId, descendant: ObjectId): Boolean {
                val from = (objects.peel(descendant) as? Commit)?.id ?: return false
                val to = (objects.peel(ancestor) as? Commit)?.id ?: return false
                return to == from || history.from(from).firstOrNull { it.id == to } != null
            }
            override suspend fun updates() = recording.updates()
            override suspend fun person(): Person? = recording.configuredPerson()
        }
        // The objects as stored, never their replacements, as git's push sends them.
        return withContext(StoredObjects) {
            PushResult(
                com.oddlyclever.kgit.internal.push(source, reachable, url, specs, asked, progress, atomic, options, certificate) { references, items ->
                    if (index.filters.isEmpty()) return@push
                    val filtered = index.filtered(reachable)
                    val push = FilteredPush(remote, references) { largest -> filesSent(items, largest) }
                    for (filter in index.filters.values) filter.beforePush(filtered, push)
                },
            )
        }
    }

    /** The files among [items], which a push sends, of at most [largest] bytes. */
    private suspend fun filesSent(items: List<PackItem>, largest: Int): List<FilteredFile> = items.mapNotNull { item ->
        if (item.external || item.kind != ObjectKind.Blob) return@mapNotNull null
        // Where a pack says how large it is, that saves reading it.
        if (objects.stored(item.id)?.let { it.kind != null && it.size > largest } == true) return@mapNotNull null
        val contents = objects.readRaw(item.id).contents
        if (contents.size > largest) null else FilteredFile(item.path) { objects.readRaw(item.id).contents }
    }

    /**
     * Fetches the branch checked out's upstream and merges what it brought, or rebases onto it, as `git pull` does: the
     * remote and branch it follows are `branch.<name>.remote` and `branch.<name>.merge`, which a clone and
     * [Checkout.switchTo] of a remote branch set. The fetch is [fetch]'s and the merge is [Merges.merge]'s, with
     * [options], its message naming the branch and the remote's address as git's does.
     *
     * With [rebase], or else `branch.<name>.rebase` or `pull.rebase` set to `true`, `merges` or `interactive`, the branch's
     * own commits are rebased onto what was fetched instead, as `git pull --rebase` does: from where the branch forked
     * from its upstream, as the upstream's reflog shows it, so commits the upstream since rewrote are left out; `merges`
     * keeps the branch's merges, as `--rebase=merges` does, and `interactive` is taken as `true`, since there is no
     * editor. A branch with no commits of its own is moved forward instead, as git moves it. The result is then in
     * [PullResult.rebase], and [PullResult.merge] is null, unless it moved forward.
     *
     * @param remote the remote to fetch from, when it is not the one the branch follows.
     * @param rebase whether to rebase rather than merge, overriding the configuration: [PullRebase.Merges] keeps merges.
     * @param rebaseOptions how a rebase goes: its committer, conflict style and the rest.
     * @throws GitException [GitFailure.NotFound] when the branch follows nothing, or what it follows was not fetched;
     *   [GitFailure.Refused] when `HEAD` is not on a branch; and the failures of [fetch], [Merges.merge] and
     *   [Rebases.rebase].
     */
    suspend fun pull(
        remote: String? = null,
        options: MergeOptions = MergeOptions(),
        network: GitNetwork? = this.network,
        progress: ((TransferProgress) -> Unit)? = null,
        rebase: PullRebase? = null,
        rebaseOptions: RebaseOptions = RebaseOptions(committer = options.committer),
    ): PullResult {
        val branch = when (val head = references.head()) {
            is Head.Branch -> head.name
            is Head.Unborn -> head.name
            is Head.Detached -> refused("HEAD is not on a branch, so there is nothing to pull into")
        }.removePrefix("refs/heads/")
        val current = index.currentConfig()
        val from = remote ?: current["branch.$branch.remote"] ?: notFound("The branch $branch follows no remote branch, so there is nothing to pull")
        val wanted = current["branch.$branch.merge"] ?: notFound("The branch $branch follows no remote branch, so there is nothing to pull")
        val configured = (current["branch.$branch.rebase"] ?: current["pull.rebase"])?.lowercase()?.let { value ->
            when (value) {
                "true", "interactive", "i", "yes", "on", "1" -> PullRebase.Rebase
                "merges", "m" -> PullRebase.Merges
                else -> PullRebase.Merge
            }
        }
        val how = rebase ?: configured ?: PullRebase.Merge
        val tracking = current.all("remote.$from.fetch").mapNotNull { it?.let(RefSpec::parse) }.firstNotNullOfOrNull { it.map(wanted) }
        // Where the branch forked from its upstream, read before the fetch moves it, as git reads it.
        val forkPoint = if (how != PullRebase.Merge && tracking != null) forkPoint(tracking) else null
        // The reflog says `pull`, as git's fetch says when a pull runs it.
        val fetched = fetching(from, network, Deepening(), progress, reflog = if (remote == null) "pull" else "pull $remote")
        submodules.fetchInto(fetched, options.recurseSubmodules?.let { if (it) SubmoduleFetch.OnDemand else SubmoduleFetch.No }, network)
        tracking ?: notFound("$wanted is not one of the branches the remote $from fetches")
        val id = references.find(tracking)?.takeIf { it.name == tracking }?.id ?: notFound("$wanted was not fetched from $from")
        if (how != PullRebase.Merge) {
            // git names a pull that rebases by how it was asked to: by its option, or by its configuration alone.
            val action = when {
                rebase == null -> "pull"
                rebase == PullRebase.Merges -> "pull --rebase=merges"
                else -> "pull --rebase"
            }
            val head = (references.head() as? Head.Branch)?.id
            if (head == null || merges.mergeBases(head, id) == listOf(head)) {
                // Nothing of its own to rebase: moved forward, as git moves it.
                val forward = MergeOptions(fastForward = FastForward.Only, committer = options.committer)
                return PullResult(fetched, merges.merging(id, id.toString(), "", action, forward))
            }
            val upstream = forkPoint?.takeIf { merges.mergeBases(head, it) == listOf(it) } ?: id
            val shaped = if (how == PullRebase.Merges) RebaseOptions(
                committer = rebaseOptions.committer, empty = rebaseOptions.empty, conflictStyle = rebaseOptions.conflictStyle,
                directoryRenames = rebaseOptions.directoryRenames, resolver = rebaseOptions.resolver, rebaseMerges = true,
                autosquash = rebaseOptions.autosquash, updateRefs = rebaseOptions.updateRefs, exec = rebaseOptions.exec,
            ) else rebaseOptions
            return PullResult(fetched, null, rebases.rebasing(upstream.toString(), id.toString(), null, shaped, action))
        }
        // As git names the remote in the message: its address without a password, a trailing slash or `.git`.
        val url = (current["remote.$from.url"] ?: from).replace(Regex("^([a-z][a-z0-9+.-]*://)[^/@]*@"), "$1").trimEnd('/').removeSuffix(".git")
        val what = "branch '${wanted.removePrefix("refs/heads/")}' of $url"
        return PullResult(fetched, merges.merging(id, id.toString(), what, "pull", options).also { merges.afterMerge(it, options.recurseSubmodules) })
    }

    /**
     * Where the branch checked out forked from [tracking], as `git merge-base --fork-point` finds it: the newest commit
     * the tracking branch's reflog names that the branch has, or null when it has none.
     */
    private suspend fun forkPoint(tracking: String): ObjectId? {
        val head = (references.head() as? Head.Branch)?.id ?: return null
        val path = "$commonDirectory/logs/$tracking"
        val named = storage.readWhole(path, limits)?.decodeToString()?.lines().orEmpty()
            .mapNotNull { line -> line.split(' ').getOrNull(1)?.let(ObjectId::parseOrNull) }
            .toMutableSet()
        references.find(tracking)?.takeIf { it.name == tracking }?.id?.let { named += it }
        val ours = named.filter { merges.mergeBases(head, it) == listOf(it) }
        return ours.firstOrNull { candidate -> ours.all { other -> other == candidate || merges.mergeBases(candidate, other) == listOf(other) } }
    }

    /** Fetches [id] from the partial clone's [remote]: true when it did, and an error when it cannot. */
    private suspend fun fetchLeftOut(remote: String, ids: List<ObjectId>): Boolean {
        val first = ids.first()
        val writable = storage as? WritableGitStorage ?: unsupported("Object $first is not here, and the repository's storage cannot be written to fetch it")
        val url = config["remote.$remote.url"] ?: damaged("The repository is a partial clone of $remote, which it has no address for")
        val reachable = network ?: unreachable("Object $first is not on this device, and the repository was opened without a GitNetwork to fetch it with")
        fetching.withLock {
            // Another read may have fetched some meanwhile.
            val still = ids.filter { !objects.contains(it) }
            if (still.isNotEmpty()) fetchMissing(writable, "$commonDirectory/objects", reachable, url, still, limits)
        }
        return true
    }

    /**
     * The object [name] stands for, as `git rev-parse --verify` reads it. A name is a whole id, a reference by its whole
     * or short name, such as `main`, `v1.0`, `origin/main` or `HEAD`, the beginning of an id, or `git describe`'s
     * `v1.0-3-gabc1234`; `@` is `HEAD`. After it, git's revision notation:
     *
     * - `~n` for the n-th first parent and `^n` for the n-th parent, `~` and `^` for the first, `^0` for the commit
     *   itself, chained in any order, as in `HEAD~2^2`.
     * - `^{commit}`, `^{tree}`, `^{blob}`, `^{tag}`, `^{object}`, and `^{}` for what a tag names in the end.
     * - `^{/text}` for the youngest commit reachable from the name whose message matches, and `:/text` for the youngest
     *   reachable from any reference. A leading `!-` looks for one that does not match, and `!!` stands for a `!`. The
     *   pattern is a regular expression in Kotlin's dialect, which agrees with git's for ordinary patterns, and `.`
     *   matches a line break as git's does.
     * - `name@{n}` for the value a reference had n changes ago, by its reflog; `@{n}` for the branch checked out, and
     *   `@{-n}` for the branch checked out n times before this one. `stash@{n}` is a stash.
     * - `@{upstream}` or `@{u}`, after a branch or alone for the branch checked out: the branch it follows; and
     *   `@{push}`, the remote-tracking branch a push of it would update, by `push.default` and the push settings.
     * - `name@{date}` for the value a reference had then, by its reflog: `@{yesterday}`, `@{2.hours.ago}`,
     *   `@{1 week ago}`, `@{2023-11-14 12:00}`, `@{noon}`, `@{last friday}`, `@{march 3 10am}` and git's other common
     *   forms, read against [now]. A time with no
     *   zone is taken as UTC, where git takes it as local time; a word kgit does not know fails, where git may pass over it.
     * - `rev:path` for the file or directory at a path in a commit or tree, and `:path` or `:n:path` for the index's
     *   entry at stage 0 or n. A path is from the top of the working tree; `./` and `../` are taken from there.
     *
     * ```kotlin
     * val grandparent = repository.resolve("HEAD~2")
     * val released = repository.resolve("v1.0^{commit}")
     * val readme = repository.resolve("main:docs/README.md")
     * ```
     *
     * An object `git replace` replaced is read as its replacement, unless the repository was opened not to, as git reads
     * it.
     *
     * Not read, and refused as [GitFailure.Unsupported] by name: what stands for several commits, `a..b`, `a...b`, `^!`,
     * `^@` and `^-n`, and `^name`.
     *
     * @throws GitException [GitFailure.NotFound] when nothing is called that or the notation leads nowhere, such as a
     *   parent a commit does not have; [GitFailure.Ambiguous] when more than one object's id begins that way; and
     *   [GitFailure.Unsupported] for the forms above.
     */
    suspend fun resolve(name: String, now: Instant = Clock.System.now()): ObjectId = revisions.resolve(name, now)

    /** Lets go of the files kept open and the memory held. Reading afterwards opens them again. */
    suspend fun close(): Unit = objects.close()

    override fun toString(): String = "Repository($gitDirectory)"

    companion object {
        private const val MOST_SHOWN = 200

        /** Where `git replace` keeps its replacements, each named by the id of the object it replaces. */
        private const val REPLACE = "refs/replace/"

        /** A `.git` file is one line with a path. */
        private const val MOST_GIT_FILE = 16 * 1024

        /**
         * Opens the repository at [path]: a directory with its files checked out, a bare repository, or git's own
         * directory itself. One checked out elsewhere, as a worktree or a submodule, has a `.git` file that says where
         * git's files are, which is followed.
         *
         * @param storage where [path] is: the device's files unless given. A browser must give one.
         * @param limits how much the repository may cost to read.
         * @param network how to reach the server, for [fetch] and, in a partial clone, to fetch a file's contents when
         *   it is first read. Without one, such a read fails with [GitFailure.Network].
         * @param replaceObjects whether an object `git replace` replaced is read as its replacement, as git reads it
         *   unless told `--no-replace-objects` or `core.useReplaceRefs` is false. Packing, pushing and housekeeping always
         *   use the objects as stored, as git's do. Replacements are read at most once a second, so one made meanwhile is
         *   seen within a second.
         * @param filters what does the work of the filters `.gitattributes` names, which git would run programs for, each
         *   under a name of its own: `kgit-lfs`'s for Git LFS. They serve the submodules and linked worktrees kgit opens
         *   from this repository too. A file under a filter not given is refused where it would be stored; see
         *   [skippedFilters].
         * @throws GitException [GitFailure.NotARepository] when there is none, and [GitFailure.Unsupported] when there
         *   is one that uses something kgit does not know, such as SHA-256 object names, which the message names.
         */
        suspend fun open(
            path: String,
            storage: GitStorage = diskStorage(),
            limits: GitLimits = GitLimits(),
            network: GitNetwork? = null,
            replaceObjects: Boolean = true,
            filters: List<GitFilter> = emptyList(),
        ): Repository = (at(storage.realPath(path) ?: nothingAt(path), storage, limits, network) ?: nothingAt(path)).also {
            it.replaceObjects = replaceObjects
            it.index.filters = named(filters)
        }

        /**
         * Opens the repository that [path] is in: the first one found at [path] or going up from it. [path] may be a
         * file. The parameters and failures are those of [open].
         */
        suspend fun find(
            path: String,
            storage: GitStorage = diskStorage(),
            limits: GitLimits = GitLimits(),
            network: GitNetwork? = null,
            replaceObjects: Boolean = true,
            filters: List<GitFilter> = emptyList(),
        ): Repository {
            var here: String? = storage.realPath(path) ?: nothingAt(path)
            while (here != null) {
                at(here, storage, limits, network)?.let { found ->
                    found.replaceObjects = replaceObjects
                    found.index.filters = named(filters)
                    return found
                }
                here = Paths.parent(here)
            }
            throw GitException(GitFailure.NotARepository, "$path is not inside a git repository")
        }

        /**
         * Clones the repository at [url] into [path], as `git clone --no-checkout` does: the repository with its history
         * and its remote branches, the branch the server has checked out as its own, and no files checked out.
         *
         * ```kotlin
         * val repository = Repository.clone(
         *     "https://example.com/acme/notes.git", "/home/someone/notes", network,
         *     options = CloneOptions(contents = Contents.WhenOpened),
         * ) { println(it) }
         * ```
         *
         * [path] must be a new or empty directory. Cancelling it, or a failure, leaves no repository there: the
         * directory as it was, or none. The objects are written as they arrive, so a large repository need not fit in
         * memory, but each object is held whole while it is checked, up to [GitLimits.maxObjectBytes].
         *
         * Every object received is checked against its id, with collision detection, and the pack against what was asked
         * for: a server that sends anything else is refused.
         *
         * With [CloneOptions.submodules] and [CloneOptions.checkout], the submodules are cloned and checked out as well,
         * all the way down, and fail as [Submodules.update] does; the repository itself is kept then, as git keeps it.
         *
         * @param url the repository's address: `https://`, one of SSH's, `ssh://` or `git@example.com:acme/notes.git`,
         *   when [GitNetwork.ssh] is given, or `http://` only for this machine. It is written in the
         *   repository's configuration as git writes it, so it must not hold a password; give credentials through
         *   [network].
         * @param network how to reach the server, kept for [fetch] and for a partial clone's reads.
         * @param storage where [path] is: the device's files unless given.
         * @param options whole, partial, shallow or one branch, and the rest of what git's options say.
         * @param limits how much the server's answer and the repository may cost.
         * @param filters what does the work of the filters `.gitattributes` names, as for [open], and from the first
         *   checkout on.
         * @param progress told as objects arrive.
         * @throws GitException [GitFailure.Storage] when [path] is not an empty directory or cannot be written,
         *   [GitFailure.Unsupported] when the address or the server is not one kgit can clone from, such as a server
         *   without partial clones when [Contents.WhenOpened] was asked for, or without shallow clones when a
         *   [CloneOptions.depth] was. A server that speaks only version 0 or 1 of git's protocol is cloned from with
         *   version 0, as git falls back; one that offers version 2 is cloned from with that.
         *   [GitFailure.NotFound] when [CloneOptions.branch] is not on the server, [GitFailure.Network],
         *   [GitFailure.Refused] and [GitFailure.Credentials] for what the server or the connection did, and
         *   [GitFailure.Damaged] or [GitFailure.TooLarge] for what it sent.
         */
        suspend fun clone(
            url: String,
            path: String,
            network: GitNetwork,
            storage: WritableGitStorage = diskStorage(),
            options: CloneOptions = CloneOptions(),
            limits: GitLimits = GitLimits(),
            filters: List<GitFilter> = emptyList(),
            progress: ((TransferProgress) -> Unit)? = null,
        ): Repository {
            named(filters)
            com.oddlyclever.kgit.internal.clone(url, path, network, storage, options, limits, progress)
            val repository = open(path, storage, limits, network, filters = filters)
            if (options.checkout && !options.bare) {
                when (val head = repository.references.head()) {
                    is Head.Branch -> repository.checkout.switchTo(head.name.removePrefix("refs/heads/"))
                    is Head.Detached -> repository.checkout.switchTo(head.id.toString())
                    is Head.Unborn -> {}
                }
                if (options.submodules) {
                    repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true, person = options.person), progress = progress?.let { told -> { _: String, p: TransferProgress -> told(p) } })
                }
            }
            return repository
        }

        private fun named(filters: List<GitFilter>): Map<String, GitFilter> {
            require(filters.map { it.name }.toSet().size == filters.size) { "Two filters have the same name: ${filters.joinToString { it.name }}" }
            return filters.associateBy { it.name }
        }

        private fun nothingAt(path: String): Nothing = throw GitException(GitFailure.NotARepository, "There is no git repository at $path")

        /** The repository whose top is [directory], or null when it is the top of none. */
        private suspend fun at(directory: String, storage: GitStorage, limits: GitLimits, network: GitNetwork?): Repository? {
            val dotGit = storage.realPath(Paths.resolve(directory, ".git"))
            if (dotGit != null) {
                if (storage.kind(dotGit) == StorageKind.File) {
                    val said = storage.readStart(dotGit, MOST_GIT_FILE).orEmpty()
                    if (!said.startsWith("gitdir:")) throw GitException(GitFailure.NotARepository, "$dotGit does not say where the repository is")
                    val elsewhere = said.removePrefix("gitdir:").trim().let { storage.realPath(Paths.resolve(directory, it)) }
                    return elsewhere?.let { opened(it, directory, storage, limits, network) }
                        ?: throw GitException(GitFailure.NotARepository, "$dotGit leads to a repository that is not there")
                }
                opened(dotGit, directory, storage, limits, network)?.let { return it }
            }
            return opened(directory, null, storage, limits, network)
        }

        /** The repository whose own files are in [gitDirectory], found from [from] if not there itself; null if it is none. */
        private suspend fun opened(gitDirectory: String, from: String?, storage: GitStorage, limits: GitLimits, network: GitNetwork?): Repository? {
            val linkedTo = storage.readStart("$gitDirectory/commondir", MOST_GIT_FILE)?.trim()
            val common = if (linkedTo == null) gitDirectory else storage.realPath(Paths.resolve(gitDirectory, linkedTo)) ?: return null
            if (storage.realPath("$common/objects") == null || storage.realPath("$common/refs") == null || storage.realPath("$gitDirectory/HEAD") == null) return null

            val config = storage.readWhole("$common/config", limits)?.let { Config.read(it.decodeToString()) } ?: Config.empty
            refuseUnknown(config)
            val own = if (config.boolean("extensions.worktreeconfig") == true) {
                storage.readWhole("$gitDirectory/config.worktree", limits)?.let { Config.read(it.decodeToString()) }
            } else {
                null
            }
            return Repository(storage, limits, gitDirectory, common, workingTree(gitDirectory, from, linkedTo != null, config, own, storage), config, network)
        }

        private suspend fun workingTree(gitDirectory: String, from: String?, linked: Boolean, config: Config, own: Config?, storage: GitStorage): String? {
            if (linked) {
                // The main working tree's settings do not speak for a linked one, which is wherever its `.git` file is.
                val dotGit = storage.readStart("$gitDirectory/gitdir", MOST_GIT_FILE)?.trim()?.let { Paths.resolve(gitDirectory, it) }
                return from ?: dotGit?.let(Paths::parent)?.let { storage.realPath(it) }
            }
            val set = own?.get("core.worktree") ?: config["core.worktree"]
            if (set != null) return Paths.resolve(gitDirectory, set).let { storage.realPath(it) ?: it }
            if ((own?.boolean("core.bare") ?: config.boolean("core.bare")) == true) return null
            return from ?: if (Paths.name(gitDirectory) == ".git") Paths.parent(gitDirectory) else null
        }

        /** Extensions that change nothing about reading, or that this reads. */
        private val knownExtensions = setOf("noop", "preciousobjects", "worktreeconfig", "relativeworktrees", "partialclone")

        /** Those git honours whatever version the repository says it is. */
        private val alwaysExtensions = setOf("noop", "preciousobjects", "partialclone", "worktreeconfig")

        private fun refuseUnknown(config: Config) {
            val version = config["core.repositoryformatversion"]?.let { it.toIntOrNull() ?: unsupported("The repository has format version \"${it.take(MOST_SHOWN)}\"") } ?: 0
            if (version !in 0..1) unsupported("The repository has format version $version, and kgit reads 0 and 1")
            for (key in config.keys) {
                val name = key.removePrefix("extensions.")
                if (name == key) continue
                val value = config[key]
                when {
                    name == "objectformat" && value?.lowercase() == "sha1" -> {}
                    name == "refstorage" && value?.lowercase() == "files" -> {}
                    name == "objectformat" -> unsupported("The repository names its objects with ${value?.take(MOST_SHOWN)}, and kgit reads SHA-1")
                    name in knownExtensions -> {}
                    // A repository of version 0 was made before extensions, and git passes over any it does not know there.
                    version == 0 && name !in alwaysExtensions && name != "refstorage" && name != "compatobjectformat" -> {}
                    else -> unsupported("The repository uses the extension $name${if (value.isNullOrEmpty()) "" else " = ${value.take(MOST_SHOWN)}"}, which kgit does not know")
                }
            }
        }
    }
}
