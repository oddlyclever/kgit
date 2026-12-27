package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.Contents
import com.oddlyclever.kgit.Depth
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.ReferenceUpdate
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.TransferProgress
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.UpdateKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.notFound
import com.oddlyclever.kgit.unsupported
import com.oddlyclever.kgit.unwritable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** What a partial clone leaves out: the files' contents. */
internal const val PARTIAL_FILTER = "blob:none"

/**
 * Clones [url] into [path]; see `Repository.clone`. Leaves nothing behind if it fails or is cancelled.
 *
 * With [separateGitDirectory], git's own files go there rather than into `path/.git`, as `git clone --separate-git-dir`
 * puts them and as a submodule keeps them: [path] gets a `.git` file that says where they are, and their configuration
 * says where [path] is, each by a relative path, as git writes them. It must be new or empty, as [path] must.
 */
internal suspend fun clone(
    url: String,
    path: String,
    network: GitNetwork,
    storage: WritableGitStorage,
    options: CloneOptions,
    limits: GitLimits,
    progress: ((TransferProgress) -> Unit)?,
    separateGitDirectory: String? = null,
) {
    Connection.checkAddress(url)
    options.branch?.let { if (!RefNames.isWellFormed("refs/heads/$it")) unsupported("\"$it\" cannot name a branch") }
    val existed = when (storage.kind(path)) {
        null -> false
        StorageKind.Directory -> if (storage.list(path).isEmpty()) true else unwritable(path, "it is not empty, and a clone needs a new or empty directory")
        else -> unwritable(path, "something that is not a directory is there")
    }
    val separateExisted = when (separateGitDirectory?.let { storage.kind(it) }) {
        null -> false
        StorageKind.Directory -> if (storage.list(separateGitDirectory).isEmpty()) true else unwritable(separateGitDirectory, "it is not empty, and a clone needs a new or empty directory")
        else -> unwritable(separateGitDirectory, "something that is not a directory is there")
    }
    val gitDirectory = separateGitDirectory ?: if (options.bare) path else "$path/.git"
    try {
        storage.makeDirectory(path)
        val worktree = separateGitDirectory?.let { Paths.relative(it, path) }
        Connection.with(network, url, limits) { connection -> cloneWith(connection, url, gitDirectory, storage, options, limits, progress, worktree) }
        // The `.git` file last: until it is there, nothing takes the working tree for a repository.
        if (separateGitDirectory != null) storage.replace("$path/.git", "gitdir: ${Paths.relative(path, separateGitDirectory)}\n".encodeToByteArray())
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            bestEffort {
                if (existed) storage.list(path).forEach { storage.removeAll("$path/$it") } else storage.removeAll(path)
            }
            if (separateGitDirectory != null) {
                bestEffort {
                    if (separateExisted) storage.list(separateGitDirectory).forEach { storage.removeAll("$separateGitDirectory/$it") } else storage.removeAll(separateGitDirectory)
                }
            }
        }
        throw e
    }
}

private suspend fun cloneWith(
    connection: Connection,
    url: String,
    gitDirectory: String,
    storage: WritableGitStorage,
    options: CloneOptions,
    limits: GitLimits,
    progress: ((TransferProgress) -> Unit)?,
    worktree: String?,
) {
    val remote = options.remote
    val listed = connection.references(listOf("HEAD", "refs/heads/", "refs/tags/"))
    val head = listed.firstOrNull { it.name == "HEAD" }
    val branches = listed.filter { it.name.startsWith("refs/heads/") && it.id != null }
    val tags = listed.filter { it.name.startsWith("refs/tags/") && it.id != null }
    val branch: String? = when {
        options.branch != null -> "refs/heads/${options.branch}".also { wanted -> if (branches.none { it.name == wanted }) notFound("The server has no branch ${options.branch}") }
        else -> head?.symbolicTarget
    }
    val partial = when (options.contents) {
        Contents.All -> false
        Contents.WhenOpened -> if (connection.filters) true else unsupported("The server does not offer partial clones: it cannot leave out the files' contents")
        Contents.WhenOpenedIfOffered -> connection.filters
    }

    val fetchedBranches = if (options.singleBranch) branches.filter { it.name == branch } else branches
    val wantedTags = if (options.singleBranch) emptyList() else tags
    // A remote whose HEAD is a commit and no branch is cloned at that commit.
    val detached = head?.id?.takeIf { head.symbolicTarget == null && options.branch == null }
    val wants = (fetchedBranches.mapNotNull { it.id } + wantedTags.mapNotNull { it.id } + listOfNotNull(detached)).distinct()

    for (directory in listOf("objects/pack", "objects/info", "refs/heads", "refs/tags")) storage.makeDirectory("$gitDirectory/$directory")
    val objects = "$gitDirectory/objects"
    var received: ReceivedPack? = null
    var shallow: Set<ObjectId> = emptySet()
    if (wants.isNotEmpty()) {
        val request = FetchRequest(wants, filter = if (partial) PARTIAL_FILTER else null, includeTags = options.singleBranch, deepen = deepening(options.depth, shallow = false, by = null))
        val fetched = connection.fetch(request) { pack -> ReceivedPack.receive(pack, storage, "$objects/pack", limits, progress) }
        received = fetched.value
        shallow = fetched.shallow
    }
    // A single branch has the tags of its history, which came with it.
    val keptTags: List<RemoteReference>
    try {
        received?.let { checkConnected(it, wants, partial, null, shallow, emptySet()) }
        keptTags = if (options.singleBranch) tags.filter { tag -> received?.contains(tag.id!!) == true } else wantedTags
        received?.install(promisor = partial)
    } catch (e: Throwable) {
        received?.discard()
        throw e
    }
    Shallow.write(storage, gitDirectory, shallow)
    val packed = LinkedHashMap<String, Pair<ObjectId, ObjectId?>>()
    for (reference in fetchedBranches) packed["refs/remotes/$remote/${reference.name.removePrefix("refs/heads/")}"] = reference.id!! to null
    for (tag in keptTags) packed[tag.name] = tag.id!! to tag.peeled
    storage.writePacked(gitDirectory, packed)

    // What the storage can hold, which git records once, as it is made.
    val (executable, links) = if (options.bare) true to true else probe(storage, gitDirectory)
    val config = ConfigWriter().apply {
        section("core")
        value("repositoryformatversion", if (partial) "1" else "0")
        value("filemode", executable.toString())
        value("bare", if (options.bare) "true" else "false")
        if (!links) value("symlinks", "false")
        if (!options.bare) value("logallrefupdates", "true")
        if (worktree != null) value("worktree", worktree)
        // Every submodule is to be in use, as `git clone --recurse-submodules` says it.
        if (options.submodules && options.checkout && !options.bare) {
            section("submodule")
            value("active", ".")
        }
        section("remote", remote)
        value("url", url)
        value("fetch", if (options.singleBranch && branch != null) "+$branch:refs/remotes/$remote/${branch.removePrefix("refs/heads/")}" else "+refs/heads/*:refs/remotes/$remote/*")
        if (partial) {
            value("promisor", "true")
            value("partialclonefilter", PARTIAL_FILTER)
            section("extensions")
            value("partialclone", remote)
        }
        if (branch != null && !options.bare) {
            section("branch", branch.removePrefix("refs/heads/"))
            value("remote", remote)
            value("merge", branch)
        }
    }
    storage.replace("$gitDirectory/config", config.bytes())

    val branchId = branch?.let { name -> branches.firstOrNull { it.name == name }?.id }
    if (branchId != null) storage.writeReference(gitDirectory, branch, branchId)
    if (head?.symbolicTarget != null && fetchedBranches.any { it.name == head.symbolicTarget }) {
        storage.writeSymbolic(gitDirectory, "refs/remotes/$remote/HEAD", "refs/remotes/$remote/${head.symbolicTarget.removePrefix("refs/heads/")}")
    }
    // The first line of each reflog git begins as it clones, when there is someone to name in it.
    val person = options.person
    val headId = detached ?: branchId
    if (person != null && !options.bare && headId != null) {
        val logs = RefUpdates(storage, gitDirectory, gitDirectory, limits, logAll = true)
        val message = "clone: from $url"
        if (branch != null && branchId != null) logs.log(branch, null, branchId, person, message)
        if (head?.symbolicTarget != null && fetchedBranches.any { it.name == head.symbolicTarget }) {
            logs.log("refs/remotes/$remote/HEAD", null, branches.first { it.name == head.symbolicTarget }.id!!, person, message)
        }
        logs.log("HEAD", null, headId, person, message)
    }
    // HEAD last: until it is there, nothing takes the directory for a repository.
    when {
        detached != null -> storage.replace("$gitDirectory/HEAD", "$detached\n".encodeToByteArray())
        else -> storage.writeSymbolic(gitDirectory, "HEAD", branch ?: "refs/heads/main")
    }
}

/** Whether [storage] keeps the executable bit, and whether it holds symbolic links, tried in [directory] as git tries them. */
private suspend fun probe(storage: WritableGitStorage, directory: String): Pair<Boolean, Boolean> {
    val file = "$directory/probe-${kotlin.random.Random.nextLong().toULong().toString(16)}"
    storage.create(file).close()
    val executable = try {
        storage.setExecutable(file, true) && storage.stat(file)?.executable == true
    } finally {
        bestEffort { storage.remove(file) }
    }
    val link = "$file-link"
    val links = storage.makeLink(link, "probe")
    if (links) bestEffort { storage.remove(link) }
    return executable to links
}

/** A rule for which of the server's references a fetch follows, and what it calls them here: git's refspec, one `*` at most at each end. */
internal class RefSpec(val source: String, val destination: String, val force: Boolean) {
    private val wild = source.endsWith("/*") && destination.endsWith("/*")

    /** The prefix of the server's names this asks for. */
    val prefix: String get() = if (wild) source.removeSuffix("*") else source

    /** What the server's [name] is called here, or null when this does not take it. */
    fun map(name: String): String? = when {
        !wild -> if (name == source) destination else null
        name.startsWith(source.removeSuffix("*")) -> destination.removeSuffix("*") + name.removePrefix(source.removeSuffix("*"))
        else -> null
    }

    /** What the server calls the reference [name] here would be fetched from, or null when this does not make it. */
    fun reverse(name: String): String? = when {
        !wild -> if (name == destination) source else null
        name.startsWith(destination.removeSuffix("*")) && name.length > destination.length - 1 ->
            source.removeSuffix("*") + name.removePrefix(destination.removeSuffix("*"))
        else -> null
    }

    companion object {
        /** The rule [text], or null for one this does not follow: a negative one, or one with a `*` elsewhere than at the end. */
        fun parse(text: String): RefSpec? {
            val force = text.startsWith('+')
            val rule = text.removePrefix("+")
            if (rule.startsWith('^') || ':' !in rule) return null
            val source = rule.substringBefore(':')
            val destination = rule.substringAfter(':')
            if (source.count { it == '*' } != destination.count { it == '*' }) return null
            if ('*' in source && !(source.endsWith("/*") && destination.endsWith("/*") && source.count { it == '*' } == 1)) return null
            if (!RefNames.isWellFormed(source.replace("*", "x")) || !RefNames.isWellFormed(destination.replace("*", "x"))) return null
            return RefSpec(source, destination, force)
        }
    }
}

/** What a fetch needs of the repository it fetches into. */
internal interface FetchTarget {
    val storage: WritableGitStorage
    val commonDirectory: String
    val objects: ObjectDatabase
    val limits: GitLimits

    /** What [name] names here now, or null. */
    suspend fun current(name: String): ObjectId?

    /** Every object the repository's references name, to tell the server what it need not send. */
    suspend fun tips(): Collection<ObjectId>

    /** Whether [ancestor] is [descendant] or comes before it in its history. */
    suspend fun leadsTo(ancestor: ObjectId, descendant: ObjectId): Boolean

    /** Every reference here that names an object itself, by its whole name: those a prune may remove. */
    suspend fun direct(): Map<String, ObjectId> = emptyMap()

    /** Removes the reference [name], its reflog with it. */
    suspend fun remove(name: String) {}

    /** Adds a line to [name]'s reflog, where the repository keeps one and knows who to record. */
    suspend fun log(name: String, before: ObjectId?, after: ObjectId, message: String) {}
}

/** How a fetch treats references beyond fetching them; see `Repository.fetch`. */
internal class FetchRules(
    /** Whether to remove the references the rules map to that the server no longer has. */
    val prune: Boolean = false,
    /** Whether to take every tag under its own name, as `--tags` and `--prune-tags` do. */
    val tags: Boolean = false,
    /** Whether every rule may move a reference anywhere, as `--force` lets them. */
    val force: Boolean = false,
    /** What the reflog lines begin with, as git's `fetch origin` or `pull`. */
    val reflog: String = "fetch",
)

/** What a fetch does to where a repository's history stops: keep it, cut it at [depth], or go [by] commits further back. */
internal class Deepening(val depth: Depth? = null, val by: Int? = null) {
    init {
        require(depth == null || by == null) { "A fetch either cuts history at a depth or deepens it, not both" }
        require(by == null || by >= 1) { "History is deepened by at least one commit: $by" }
    }
}

/** git's lines that ask for [depth], or [by] commits more, in a repository that is [shallow] or not; none to leave it as it is. */
private fun deepening(depth: Depth?, shallow: Boolean, by: Int?): List<String> = when {
    by != null -> if (shallow) listOf("deepen $by", "deepen-relative") else emptyList()
    depth is Depth.Commits -> listOf("deepen ${depth.commits}")
    depth is Depth.Since -> listOf("deepen-since ${depth.since.epochSeconds}")
    // git's own way to ask for everything: a depth no history reaches.
    depth == Depth.Whole -> if (shallow) listOf("deepen $WHOLE") else emptyList()
    else -> emptyList()
}

private const val WHOLE = 0x7fffffff

/** Fetches what is new from [url] by [specs]; see `Repository.fetch`. */
internal suspend fun fetch(
    target: FetchTarget,
    network: GitNetwork,
    url: String,
    specs: List<RefSpec>,
    filter: String?,
    deepening: Deepening,
    progress: ((TransferProgress) -> Unit)?,
    rules: FetchRules = FetchRules(),
): List<ReferenceUpdate> = Connection.with(network, url, target.limits) { connection ->
    val cut = Shallow.read(target.storage, target.commonDirectory, target.limits)
    val deepen = deepening(deepening.depth, cut.isNotEmpty(), deepening.by)
    // `--tags` and `--prune-tags` add the tags' own rule after the remote's, and `--force` makes every rule forcing.
    val specs = (specs + listOfNotNull(TAGS.takeIf { rules.tags })).map { if (rules.force && !it.force) RefSpec(it.source, it.destination, true) else it }
    val listed = connection.references((specs.map { it.prefix } + "refs/tags/").distinct())
    val planned = ArrayList<Triple<String, RemoteReference, Boolean>>()
    for (reference in listed) {
        if (reference.id == null) continue
        val spec = specs.firstOrNull { it.map(reference.name) != null } ?: continue
        planned += Triple(spec.map(reference.name)!!, reference, spec.force)
    }
    val taken = planned.mapTo(HashSet()) { it.first }
    // Tags follow what is fetched, as git's do: those whose object is here, or arrives, and that are not here yet.
    val tags = listed.filter { it.name.startsWith("refs/tags/") && it.id != null && it.name !in taken }
    val objects = target.objects
    val wants = LinkedHashSet<ObjectId>()
    // Deepening asks again for what is here, as git does, for the server to send what lies before it.
    for ((_, reference, _) in planned) if (deepen.isNotEmpty() || !objects.contains(reference.id!!)) wants += reference.id!!
    for (tag in tags) if (!objects.contains(tag.id!!) && objects.contains(tag.peeled ?: tag.id)) wants += tag.id

    var received: ReceivedPack? = null
    var fetched: Fetched<ReceivedPack>? = null
    if (wants.isNotEmpty()) {
        val haves = target.tips().filter { objects.contains(it) }.distinct().take(MOST_HAVES)
        fetched = connection.fetch(FetchRequest(wants, haves, filter, includeTags = true, shallow = cut, deepen = deepen)) { pack ->
            ReceivedPack.receive(pack, target.storage, "${target.commonDirectory}/objects/pack", target.limits, progress)
        }
        received = fetched.value
    }
    val shallow = if (fetched == null) cut else cut + fetched.shallow - fetched.unshallow
    // The tags that came with what was asked for, learnt before the pack is moved where its index is no longer.
    val arrived = HashSet<ObjectId>()
    try {
        received?.let { checkConnected(it, wants, filter != null, objects, shallow, fetched!!.unshallow.intersect(cut)) }
        for (tag in tags) if (received?.contains(tag.id!!) == true) arrived += tag.id
        received?.install(promisor = filter != null)
    } catch (e: Throwable) {
        received?.discard()
        throw e
    }
    // Where history stops before any reference moves, as no reference may lead past what is here.
    if (shallow != cut) Shallow.write(target.storage, target.commonDirectory, shallow)

    suspend fun here(id: ObjectId) = id in arrived || objects.contains(id)
    val updates = ArrayList<ReferenceUpdate>()
    // What the server no longer has goes first, as git prunes before it updates, so a name freed can be taken again.
    if (rules.prune) {
        val advertised = listed.mapTo(HashSet()) { it.name }
        for ((name, id) in target.direct().entries.sortedBy { it.key }) {
            val sources = specs.mapNotNull { it.reverse(name) }
            if (sources.isEmpty() || sources.any { it in advertised }) continue
            target.remove(name)
            updates += ReferenceUpdate(name, id, null, UpdateKind.Pruned)
        }
    }
    for ((name, reference, force) in planned) {
        val before = target.current(name)
        val after = reference.id!!
        if (before == after) continue
        val isTag = name.startsWith("refs/tags/")
        val kind = when {
            before == null -> UpdateKind.Created
            // A tag does not move unless the rule that takes it says it may.
            isTag -> if (force) UpdateKind.Forced else UpdateKind.Refused
            objects.contains(before) && target.leadsTo(before, after) -> UpdateKind.FastForward
            force -> UpdateKind.Forced
            else -> UpdateKind.Refused
        }
        val reason = if (kind != UpdateKind.Refused) null else if (isTag) CLOBBER else NOT_FORWARD
        updates += ReferenceUpdate(name, before, after, kind, reason)
    }
    for (tag in tags) {
        val before = target.current(tag.name)
        if (before == tag.id) continue
        if (before != null) updates += ReferenceUpdate(tag.name, before, tag.id!!, UpdateKind.Refused, CLOBBER)
        else if (here(tag.id!!)) updates += ReferenceUpdate(tag.name, null, tag.id, UpdateKind.Created)
    }
    // A name another reference is in the way of, as `fresh` is of `fresh/inner`, is refused alone, as git refuses it,
    // and the rest are made.
    val existing = target.direct().keys + updates.filter { it.kind != UpdateKind.Refused && it.after != null }.map { it.name }
    for ((i, update) in updates.withIndex()) {
        if (update.after == null || update.kind == UpdateKind.Refused) continue
        val inTheWay = existing.any { other -> other != update.name && (other.startsWith("${update.name}/") || update.name.startsWith("$other/")) }
        if (inTheWay) updates[i] = ReferenceUpdate(update.name, update.before, update.after, UpdateKind.Refused, BLOCKED)
    }
    // References last, so that none names an object not stored.
    for (update in updates) {
        val after = update.after ?: continue
        if (update.kind == UpdateKind.Refused) continue
        target.storage.writeReference(target.commonDirectory, update.name, after)
        val tag = update.name.startsWith("refs/tags/")
        val what = when (update.kind) {
            UpdateKind.Created -> if (tag) "storing tag" else "storing head"
            UpdateKind.FastForward -> "fast-forward"
            else -> if (tag) "updating tag" else "forced-update"
        }
        target.log(update.name, update.before, after, "${rules.reflog}: $what")
    }
    updates
}

/** The tags' own rule, which `--tags` and `--prune-tags` add. */
private val TAGS = RefSpec("refs/tags/*", "refs/tags/*", force = false)

/** Why a tag the server moved was not moved here, in git's words. */
private const val CLOBBER = "would clobber existing tag"

/** Why a reference was not made where another is in the way, in git's words. */
private const val BLOCKED = "unable to update local ref"

/** Why a branch was not moved back, in git's words. */
private const val NOT_FORWARD = "non-fast-forward"

private const val MOST_HAVES = 256

/**
 * Refuses a pack that leaves out what it should hold: every object reachable from [tips] must be in it or already in
 * [existing], but for files' contents in a partial clone, which the server keeps, and what lies before the commits
 * history now stops at, [shallow]. Where it stopped before at [unshallowed] and goes on now, what lies before them must
 * have come too.
 */
private suspend fun checkConnected(
    received: ReceivedPack,
    tips: Collection<ObjectId>,
    partial: Boolean,
    existing: ObjectDatabase?,
    shallow: Set<ObjectId>,
    unshallowed: Set<ObjectId>,
) {
    val seen = HashSet<ObjectId>()
    val waiting = ArrayDeque(tips)
    suspend fun elsewhere(id: ObjectId) = existing?.contains(id) == true
    suspend fun commit(id: ObjectId): Commit? = received.read(id)?.let { raw -> if (raw.kind == ObjectKind.Commit) Commit.read(id, raw.contents) else null }
        ?: if (elsewhere(id)) existing!!.read(id) as? Commit else null
    for (id in shallow) if (commit(id) == null) damaged("The server says history stops at $id, which is not a commit here")
    for (id in unshallowed) if (id !in shallow) waiting += (commit(id) ?: damaged("The server says history goes on past $id, which is not a commit here")).parents
    while (waiting.isNotEmpty()) {
        val id = waiting.removeLast()
        if (!seen.add(id)) continue
        val raw = received.read(id)
        if (raw == null) {
            if (elsewhere(id)) continue
            damaged("The server did not send object $id, which what it sent needs")
        }
        when (raw.kind) {
            ObjectKind.Commit -> Commit.read(id, raw.contents).let { commit ->
                waiting += commit.tree
                if (id !in shallow) waiting += commit.parents
            }
            ObjectKind.Tree -> for (entry in Tree.read(id, raw.contents).entries) when (entry.mode) {
                FileMode.Directory -> waiting += entry.id
                FileMode.Submodule -> {}
                else -> if (!received.contains(entry.id) && !partial && !elsewhere(entry.id)) damaged("The server did not send object ${entry.id}, which what it sent needs")
            }
            ObjectKind.Tag -> waiting += Tag.read(id, raw.contents).target
            ObjectKind.Blob -> {}
        }
    }
}

/** Fetches the objects [ids], which a partial clone left out, from [url] in one request, and stores them. */
internal suspend fun fetchMissing(storage: WritableGitStorage, objectsDirectory: String, network: GitNetwork, url: String, ids: List<ObjectId>, limits: GitLimits, promisor: Boolean = true) {
    Connection.with(network, url, limits) { connection ->
        val received = connection.fetch(FetchRequest(ids)) { pack -> ReceivedPack.receive(pack, storage, "$objectsDirectory/pack", limits, null) }.value
        try {
            for (id in ids) if (!received.contains(id)) damaged("The server was asked for object $id and did not send it")
            received.install(promisor = promisor)
        } catch (e: Throwable) {
            received.discard()
            throw e
        }
    }
}
