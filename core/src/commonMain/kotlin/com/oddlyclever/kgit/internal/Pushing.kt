package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Push
import com.oddlyclever.kgit.PushProgress
import com.oddlyclever.kgit.PushStatus
import com.oddlyclever.kgit.PushedReference
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.unsupported

/** What a push needs of the repository it pushes from. */
internal interface PushSource {
    val storage: WritableGitStorage
    val commonDirectory: String
    val objects: ObjectDatabase
    val limits: GitLimits

    /** The object [name] stands for, as `Repository.resolve` reads it. */
    suspend fun resolve(name: String): ObjectId

    /** What the reference [name] names here now, or null. */
    suspend fun current(name: String): ObjectId?

    /** Whether the commit [ancestor] is [descendant]'s, or comes before it in its history; false when either is no commit. */
    suspend fun leadsTo(ancestor: ObjectId, descendant: ObjectId): Boolean

    suspend fun updates(): RefUpdates

    /** Who to record in a remote branch's reflog, or null to record nothing. */
    suspend fun person(): Person?
}

/** What a push will do with one reference, decided before anything is sent. */
private class Planned(val push: Push, val before: ObjectId?, val after: ObjectId?, var status: PushStatus, var reason: String? = null) {
    val sends: Boolean get() = status in sending
}

private val sending = setOf(PushStatus.Created, PushStatus.FastForward, PushStatus.Forced, PushStatus.Deleted)

/**
 * Pushes [pushes] to [url]; see `Repository.push`. [tracking] are the remote's fetch rules, by which the references the
 * server took are followed here, as its remote branches. [before] is told the references to be changed and the objects to
 * be sent, before any is; what it throws ends the push there.
 */
internal suspend fun push(
    source: PushSource,
    network: GitNetwork,
    url: String,
    tracking: List<RefSpec>,
    pushes: List<Push>,
    progress: ((PushProgress) -> Unit)?,
    atomic: Boolean = false,
    options: List<String> = emptyList(),
    certificate: PushCertificate? = null,
    before: (suspend (references: List<String>, items: List<PackItem>) -> Unit)? = null,
): List<PushedReference> = Connection.with(network, url, source.limits, Service.ReceivePack) { connection ->
    // A signed push needs the server's nonce; one it insists on is refused where the server offers none, as git does.
    if (certificate != null && certificate.always && !connection.offers("push-cert")) unsupported("The server does not take signed pushes")
    val signing = certificate?.takeIf { connection.offers("push-cert") }
    // As git, refused before anything is sent where the server cannot do what is asked.
    if (atomic && !connection.offers("atomic")) unsupported("The server does not support atomic pushes")
    if (options.isNotEmpty() && !connection.offers("push-options")) unsupported("The server does not support push options")
    val server = connection.advertised.associate { it.name to it.id!! }
    fun trackedAs(name: String): String? = tracking.firstNotNullOfOrNull { it.map(name) }
    val objects = source.objects

    val planned = ArrayList<Planned>()
    for (push in pushes) {
        val before = server[push.destination]
        val after = push.source?.let { source.resolve(it) }
        // With force, the value last fetched is what the server must still have: given, or the remote branch here.
        val lease = if (!push.force) null else push.expected ?: trackedAs(push.destination)?.let { source.current(it) }
        val stale = push.force && before != lease
        // What git would refuse without force, in git's order: a tag there already, a commit not here, one left behind.
        val refusal = when {
            after == null || before == null || before == after -> null
            push.destination.startsWith("refs/tags/") -> PushStatus.AlreadyExists
            !objects.contains(before) -> PushStatus.FetchFirst
            !source.leadsTo(before, after) -> PushStatus.NotFastForward
            else -> null
        }
        val status = when {
            after == null -> when {
                before == null -> PushStatus.NothingToDelete
                stale -> PushStatus.Stale
                !connection.offers("delete-refs") -> PushStatus.RefusedByServer
                else -> PushStatus.Deleted
            }
            before == after -> PushStatus.UpToDate
            stale -> PushStatus.Stale
            before == null -> PushStatus.Created
            refusal == null -> PushStatus.FastForward
            push.force -> PushStatus.Forced
            else -> refusal
        }
        val reason = when (status) {
            PushStatus.NothingToDelete -> "the server has no ${push.destination}"
            PushStatus.Stale -> "the server has ${before ?: "nothing"} there, not ${lease ?: "nothing"} as expected"
            PushStatus.RefusedByServer -> "the server does not allow deleting references"
            PushStatus.AlreadyExists -> "the server has the tag already"
            PushStatus.FetchFirst -> "the server has $before, which is not here: fetch first"
            PushStatus.NotFastForward -> "the server has commits that would be left behind"
            else -> null
        }
        planned += Planned(push, before, after, status, reason)
    }

    // An atomic push sends nothing when any reference is refused here, and says so of the rest, as git does.
    if (atomic && planned.any { !it.sends && it.status != PushStatus.UpToDate }) {
        for (plan in planned) if (plan.sends) {
            plan.status = PushStatus.AtomicPushFailed
            plan.reason = "atomic push failed"
        }
    }

    val sent = planned.filter { it.sends }
    if (sent.isNotEmpty()) {
        val commands = sent.map { PushCommand(it.push.destination, it.before, it.after) }
        val tips = sent.mapNotNull { it.after }
        val shallow = Shallow.read(source.storage, source.commonDirectory, source.limits)
        // The pack is written as the request is sent, where a failure, or the application's cancelling through progress,
        // only ends the request: it is kept, to be what the push ends with.
        var interrupted: Throwable? = null
        val pack: (suspend (ByteSink) -> Unit)? = if (tips.isEmpty()) {
            null
        } else {
            // What the server has, of what is here, need not be sent.
            val known = (server.values + connection.alsoHas).filter { objects.contains(it) }
            // A server takes a thin pack, whose deltas may be of objects it has and the pack does not, unless it says not.
            val items = toSend(objects, tips, known, shallow, thin = !connection.offers("no-thin"))
            before?.invoke(sent.map { it.push.destination }, items)
            val write: suspend (ByteSink) -> Unit = { sink ->
                try {
                    writePack(objects, items, sink, progress, offsetDeltas = connection.offers("ofs-delta"))
                } catch (e: Unsent) {
                    // Not the pack's failure: the connection's, which says why itself.
                    throw e
                } catch (e: Throwable) {
                    interrupted = e
                    throw e
                }
            }
            write
        }
        val outcomes = try {
            connection.push(commands, shallow, pack, atomic, options, signing?.let { it to url })
        } catch (e: Throwable) {
            throw interrupted ?: e
        }
        for (plan in sent) {
            outcomes[plan.push.destination]?.let { reason ->
                plan.status = PushStatus.RefusedByServer
                plan.reason = reason
            }
        }
    }

    // The remote branches here follow what the server now has, as git's do.
    val updates = source.updates()
    val who = source.person()
    for (plan in planned) {
        if (!plan.sends && plan.status != PushStatus.UpToDate) continue
        val name = trackedAs(plan.push.destination) ?: continue
        val now = source.current(name)
        when (val after = plan.after) {
            null -> if (now != null) updates.delete(name)
            else -> if (now != after) updates.update(name, now, after, who?.let { it to "update by push" })
        }
    }
    planned.map { PushedReference(it.push.destination, it.before, it.after, it.status, it.reason) }
}

/**
 * The objects to send for [tips], when the server has [known]: the commits that lead to them from what it has, and the
 * trees and files those bring that the commits it has do not, each with the path it was reached by. History is not
 * followed past [shallow].
 *
 * With a bitmap index, and no [shallow] commits, exactly what [tips] reach and [known] do not is sent: what the server
 * has is counted from the bitmaps, not walked. Without one, every commit the server has is walked, but only the trees
 * of those at the edge of what is sent, so an object the server has from further back may be sent again, as git sends
 * it then.
 *
 * With [thin], the server's own copy of a file or folder at a path where one is sent is added too, as an external
 * item: not sent, but offered as a base the one sent may be a delta of.
 */
internal suspend fun toSend(
    objects: ObjectDatabase,
    tips: Collection<ObjectId>,
    known: Collection<ObjectId>,
    shallow: Set<ObjectId>,
    thin: Boolean = false,
): List<PackItem> {
    if (shallow.isEmpty()) {
        objects.bitmap()?.let { (pack, bitmap) ->
            try {
                return toSendWith(objects, bitmap, tips, known, thin)
            } catch (_: BitmapDamaged) {
                pack.bitmapDamaged()
            }
        }
    }
    // Everything the server's references lead to, as far as it is here.
    val oldCommits = HashSet<ObjectId>()
    val old = HashSet<ObjectId>()
    val oldTips = ArrayList<ObjectId>()
    val waiting = ArrayDeque(known)
    while (waiting.isNotEmpty()) {
        val id = waiting.removeLast()
        if (id in oldCommits || id in old || !objects.contains(id)) continue
        when (val found = objects.read(id)) {
            is Commit -> {
                oldCommits += id
                if (id in known) oldTips += id
                if (id !in shallow) waiting += found.parents
            }
            is Tag -> {
                old += id
                waiting += found.target
            }
            else -> old += id
        }
    }

    // The new commits and tags, and the commits the server has that they follow from.
    val commits = ArrayList<Commit>()
    val tags = ArrayList<ObjectId>()
    val trees = ArrayList<ObjectId>()
    val files = ArrayList<ObjectId>()
    val edges = LinkedHashSet<ObjectId>()
    val seen = HashSet<ObjectId>()
    waiting.addAll(tips)
    while (waiting.isNotEmpty()) {
        val id = waiting.removeLast()
        if (id in oldCommits) {
            edges += id
            continue
        }
        if (id in old || !seen.add(id)) continue
        when (val found = objects.read(id)) {
            is Commit -> {
                commits += found
                if (id !in shallow) waiting += found.parents
            }
            is Tag -> {
                tags += id
                waiting += found.target
            }
            is Tree -> trees += id
            else -> files += id
        }
    }

    // What the server's commits at the edge hold, it has: their trees and files are not sent again. Where each is, the
    // first place it was found, is kept for a thin pack.
    val oldAt = HashMap<String, Pair<ObjectId, ObjectKind>>()
    suspend fun markOld(tree: ObjectId, path: String) {
        if (!old.add(tree) || !objects.contains(tree)) return
        oldAt.getOrPut(path) { tree to ObjectKind.Tree }
        for (entry in (objects.read(tree) as? Tree ?: return).entries) {
            val at = if (path.isEmpty()) entry.name else "$path/${entry.name}"
            when (entry.mode) {
                FileMode.Directory -> markOld(entry.id, at)
                FileMode.Submodule -> {}
                else -> {
                    old += entry.id
                    oldAt.getOrPut(at) { entry.id to ObjectKind.Blob }
                }
            }
        }
    }
    for (edge in edges + oldTips.take(MOST_OLD_TIPS)) markOld((objects.read(edge) as Commit).tree, "")

    val out = LinkedHashMap<ObjectId, PackItem>()
    for (commit in commits) out[commit.id] = PackItem(commit.id, ObjectKind.Commit, "")
    for (tag in tags) out[tag] = PackItem(tag, ObjectKind.Tag, "")
    suspend fun add(tree: ObjectId, path: String) {
        if (tree in old || tree in out) return
        out[tree] = PackItem(tree, ObjectKind.Tree, path)
        for (entry in (objects.read(tree) as? Tree ?: return).entries) {
            val at = if (path.isEmpty()) entry.name else "$path/${entry.name}"
            when (entry.mode) {
                FileMode.Directory -> add(entry.id, at)
                // A submodule's commit is in another repository, and is never sent.
                FileMode.Submodule -> {}
                else -> if (entry.id !in old && entry.id !in out) out[entry.id] = PackItem(entry.id, ObjectKind.Blob, at)
            }
        }
    }
    for (commit in commits) add(commit.tree, "")
    for (tree in trees) add(tree, "")
    for (file in files) if (file !in old && file !in out) out[file] = PackItem(file, ObjectKind.Blob, "")
    val items = out.values.toMutableList()
    if (thin) {
        val offered = HashSet<ObjectId>()
        for (item in out.values) {
            if (item.path.isEmpty()) continue
            val (id, kind) = oldAt[item.path] ?: continue
            if (kind == item.kind && id !in out && objects.contains(id) && offered.add(id)) items += PackItem(id, kind, item.path, external = true)
        }
    }
    return items
}

/** [toSend], with what the server has counted from [bitmap]. */
private suspend fun toSendWith(
    objects: ObjectDatabase,
    bitmap: PackBitmap,
    tips: Collection<ObjectId>,
    known: Collection<ObjectId>,
    thin: Boolean,
): List<PackItem> {
    val present = known.filter { objects.contains(it) }
    val had = walkReachable(objects, bitmap.positions(), present, emptySet(), missingAllowed = true)
    fun has(id: ObjectId): Boolean {
        val position = bitmap.positionOf(id)
        return if (position >= 0) had.bits[position] else id in had.outside
    }

    val commits = ArrayList<Commit>()
    val tags = ArrayList<ObjectId>()
    val trees = ArrayList<ObjectId>()
    val files = ArrayList<ObjectId>()
    val edges = LinkedHashSet<ObjectId>()
    val seen = HashSet<ObjectId>()
    val waiting = ArrayDeque(tips)
    while (waiting.isNotEmpty()) {
        val id = waiting.removeLast()
        if (has(id)) {
            if (thin) edges += id
            continue
        }
        if (!seen.add(id)) continue
        when (val found = objects.read(id)) {
            is Commit -> {
                commits += found
                waiting += found.parents
            }
            is Tag -> {
                tags += id
                waiting += found.target
            }
            is Tree -> trees += id
            else -> files += id
        }
    }

    val out = LinkedHashMap<ObjectId, PackItem>()
    for (commit in commits) out[commit.id] = PackItem(commit.id, ObjectKind.Commit, "")
    for (tag in tags) out[tag] = PackItem(tag, ObjectKind.Tag, "")
    suspend fun add(tree: ObjectId, path: String) {
        if (has(tree) || tree in out) return
        out[tree] = PackItem(tree, ObjectKind.Tree, path)
        for (entry in (objects.read(tree) as? Tree ?: return).entries) {
            val at = if (path.isEmpty()) entry.name else "$path/${entry.name}"
            when (entry.mode) {
                FileMode.Directory -> add(entry.id, at)
                FileMode.Submodule -> {}
                else -> if (entry.id !in out && !has(entry.id)) out[entry.id] = PackItem(entry.id, ObjectKind.Blob, at)
            }
        }
    }
    for (commit in commits) add(commit.tree, "")
    for (tree in trees) add(tree, "")
    for (file in files) if (file !in out && !has(file)) out[file] = PackItem(file, ObjectKind.Blob, "")
    val items = out.values.toMutableList()
    if (thin) {
        // What the server has at the paths of what is sent, from the commits at the edge and a few it names.
        val oldAt = HashMap<String, Pair<ObjectId, ObjectKind>>()
        val looked = HashSet<ObjectId>()
        suspend fun look(tree: ObjectId, path: String) {
            if (!looked.add(tree) || !objects.contains(tree)) return
            oldAt.getOrPut(path) { tree to ObjectKind.Tree }
            for (entry in (objects.read(tree) as? Tree ?: return).entries) {
                val at = if (path.isEmpty()) entry.name else "$path/${entry.name}"
                when (entry.mode) {
                    FileMode.Directory -> look(entry.id, at)
                    FileMode.Submodule -> {}
                    else -> oldAt.getOrPut(at) { entry.id to ObjectKind.Blob }
                }
            }
        }
        val bases = edges.filter { objects.read(it) is Commit } + present.filter { objects.read(it) is Commit }.take(MOST_OLD_TIPS)
        for (base in bases) look((objects.read(base) as Commit).tree, "")
        val offered = HashSet<ObjectId>()
        for (item in out.values) {
            if (item.path.isEmpty()) continue
            val (id, kind) = oldAt[item.path] ?: continue
            if (kind == item.kind && id !in out && objects.contains(id) && offered.add(id)) items += PackItem(id, kind, item.path, external = true)
        }
    }
    return items
}

/** The server's references whose trees are taken as known, beyond the commits at the edge, at most. */
private const val MOST_OLD_TIPS = 64

/**
 * Writes [items] as a pack, in git's version 2 layout, with deltas as [PackWriter] chooses them: of each other, and of
 * the external items, which the server has, in a thin pack. A delta the repository's packs already store is sent as it
 * is where its base is sent too or is one of the external items, as git's push sends it. Bases inside the pack are
 * named by offset where [offsetDeltas], as a server that says `ofs-delta` reads them, and by id otherwise. A file of a
 * partial clone that is not here is fetched first, as reading it would.
 */
internal suspend fun writePack(
    objects: ObjectDatabase,
    items: List<PackItem>,
    sink: ByteSink,
    progress: ((PushProgress) -> Unit)?,
    offsetDeltas: Boolean = true,
) {
    val writer = PackWriter(objects, offsetDeltas = offsetDeltas)
    val count = items.count { !it.external }.toLong()
    writer.plan(items) { _, _ -> progress?.invoke(PushProgress(0, count, 0)) }
    writer.write(items, sink, progress = { done, total, bytes -> progress?.invoke(PushProgress(done, total, bytes)) })
}
