package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitObject
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.Index
import com.oddlyclever.kgit.isHexDigit
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.References
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.notFound
import com.oddlyclever.kgit.unsupported
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Reads git's revision notation, as gitrevisions(7) describes it, for the forms that name one object: a name, then
 * `~n`, `^n` and `^{...}` after it, `@{...}` for reflogs and upstreams, `:/text` and `rev:path`.
 *
 * Written from the documentation and checked against `git rev-parse --verify`, which it follows where the two differ.
 */
internal class Revisions(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val index: Index,
) {
    /** The object [text] names, with dates in `@{...}` read against [now]. */
    suspend fun resolve(text: String, now: Instant): ObjectId = withContext(ReadAt(now.epochSeconds)) { resolveNow(text) }

    private suspend fun resolveNow(text: String): ObjectId {
        if (text.length > MOST_TEXT) notFound("A revision is at most $MOST_TEXT characters")
        refuseMany(text)
        if (text.startsWith(":/")) return search(allStarts(), text.substring(2), text)
        if (text.startsWith(":")) return inIndex(text)
        val colon = pathColon(text)
        if (colon >= 0) return atPath(text.substring(0, colon), text.substring(colon + 1), text)
        return revision(text, 0)
    }

    /** Forms that stand for more than one commit, which a caller asking for one cannot use. */
    private fun refuseMany(text: String) {
        if (text.startsWith(":")) return
        val bare = text.substringBefore(':')
        when {
            bare.startsWith("^") -> unsupported("\"${shown(text)}\" leaves commits out, and one commit is asked for here")
            bare.endsWith("^!") || bare.endsWith("^@") || Regex("""\^-\d*$""").containsMatchIn(bare) ->
                unsupported("\"${shown(text)}\" stands for several commits, and only one is asked for here")
            ".." in bare && !bare.contains("^{/") ->
                unsupported("\"${shown(text)}\" is a range of commits, and only one is asked for here")
        }
    }

    /** The first `:` outside braces, where a revision ends and a path begins, or -1. */
    private fun pathColon(text: String): Int {
        var depth = 0
        for ((i, c) in text.withIndex()) when {
            c == '{' -> depth++
            c == '}' && depth > 0 -> depth--
            c == ':' && depth == 0 -> return i
        }
        return -1
    }

    /** A revision without a path, read from its end, as git reads it. */
    private suspend fun revision(text: String, depth: Int): ObjectId {
        if (depth > MOST_STEPS) notFound("\"${shown(text)}\" has more than $MOST_STEPS steps")
        if (text.isEmpty()) notFound("A revision cannot be empty")
        onion(text)?.let { (base, inside) -> return peeled(revision(base, depth + 1), inside, text) }
        var digitsAt = text.length
        while (digitsAt > 0 && text[digitsAt - 1].isDigit()) digitsAt--
        if (digitsAt > 0 && (text[digitsAt - 1] == '~' || text[digitsAt - 1] == '^')) {
            val digits = text.substring(digitsAt)
            if (digits.length > 9) notFound("\"${shown(text)}\" counts further than any history goes")
            val n = if (digits.isEmpty()) 1 else digits.toInt()
            val base = text.substring(0, digitsAt - 1)
            if (base.isEmpty()) notFound("Nothing in the repository is called \"${shown(text)}\"")
            val from = revision(base, depth + 1)
            return if (text[digitsAt - 1] == '~') ancestor(from, n, text) else parent(from, n, text)
        }
        return named(text)
    }

    /** `base^{inside}`, split at the last `^{`, when [text] ends that way. */
    private fun onion(text: String): Pair<String, String>? {
        if (text.length < 4 || !text.endsWith('}')) return null
        var at = text.length - 1
        while (at > 0 && !(text[at] == '{' && text[at - 1] == '^')) at--
        if (at <= 0) return null
        return text.substring(0, at - 1) to text.substring(at + 1, text.length - 1)
    }

    private suspend fun peeled(id: ObjectId, inside: String, text: String): ObjectId = when {
        inside.startsWith("/") -> search(listOf(commitOf(id, text)), inside.substring(1), text)
        inside == "" -> peelTags(id).id
        inside == "object" -> objects.read(id).id
        inside == "tag" -> (objects.read(id) as? Tag ?: notFound("${shown(text)}: $id is not a tag")).id
        inside == "commit" -> commitOf(id, text).id
        inside == "tree" -> treeOf(id, text).id
        inside == "blob" -> (peelTags(id) as? Blob ?: notFound("${shown(text)}: $id does not name a file")).id
        else -> notFound("\"${shown(text)}\" asks for ^{$inside}, which is not a kind of object")
    }

    private suspend fun peelTags(id: ObjectId): GitObject {
        var found = objects.read(id)
        var depth = 0
        while (found is Tag) {
            if (depth++ == limits.maxTagDepth) notFound("Tag $id names a tag more than ${limits.maxTagDepth} times over")
            found = objects.read(found.target)
        }
        return found
    }

    private suspend fun commitOf(id: ObjectId, text: String): Commit =
        peelTags(id) as? Commit ?: notFound("${shown(text)}: $id is not a commit")

    private suspend fun treeOf(id: ObjectId, text: String): Tree = when (val found = peelTags(id)) {
        is Tree -> found
        is Commit -> objects.read(found.tree) as? Tree ?: notFound("${shown(text)}: commit $id has no tree")
        else -> notFound("${shown(text)}: $id is not a tree")
    }

    private suspend fun ancestor(from: ObjectId, n: Int, text: String): ObjectId {
        var commit = commitOf(from, text)
        repeat(n) {
            val first = commit.parents.firstOrNull() ?: notFound("${shown(text)}: ${commit.id} has no parent")
            commit = objects.commit(first)
        }
        return commit.id
    }

    private suspend fun parent(from: ObjectId, n: Int, text: String): ObjectId {
        val commit = commitOf(from, text)
        if (n == 0) return commit.id
        return commit.parents.getOrNull(n - 1) ?: notFound("${shown(text)}: ${commit.id} has no parent $n")
    }

    /** A name with no `~`, `^` or path after it: an id, a reference, a reflog entry, an upstream, or an id's beginning. */
    private suspend fun named(text: String): ObjectId {
        ObjectId.parseOrNull(text)?.let { return it }
        if (text == "@") return named("HEAD")
        val brace = reflogBrace(text)
        if (brace >= 0) return braced(text.substring(0, brace), text.substring(brace + 2, text.length - 1), text)
        references.find(text)?.let { return it.id }
        if (text.length >= 4 && text.all(Char::isHexDigit)) return objects.find(text.lowercase())
        describe(text)?.let { return it }
        notFound("Nothing in the repository is called \"${shown(text)}\"")
    }

    /** Where the last `@{` begins in [text], when it ends with `}`, or -1. */
    private fun reflogBrace(text: String): Int {
        if (!text.endsWith('}')) return -1
        for (at in text.length - 3 downTo 0) if (text[at] == '@' && text[at + 1] == '{') return at
        return -1
    }

    /** `name@{inside}`: an upstream, a reflog entry, or the n-th branch checked out before. */
    private suspend fun braced(name: String, inside: String, text: String): ObjectId {
        val lower = inside.lowercase()
        if (lower == "u" || lower == "upstream") return upstream(name, text)
        if (lower == "push") return push(name, text)
        val number = inside.toIntOrNull() ?: if (inside.isNotEmpty() && inside.all(Char::isDigit)) notFound("\"${shown(text)}\" counts further than any reflog goes") else null
        val at = if (number == null) {
            val now = currentCoroutineContext()[ReadAt]?.seconds ?: Clock.System.now().epochSeconds
            ApproxDate.parse(inside, now) ?: notFound("\"${shown(text)}\": \"${shown(inside)}\" is not a date kgit reads")
        } else {
            null
        }
        if (number != null && number < 0) {
            if (name.isNotEmpty()) notFound("Nothing in the repository is called \"${shown(text)}\"")
            return revision(previousCheckout(-number, text), 1)
        }
        val log = when {
            name.isEmpty() -> when (val head = references.head()) {
                is Head.Branch -> head.name
                is Head.Unborn -> notFound("${shown(text)}: the branch ${head.shortName} has no commit yet")
                is Head.Detached -> "HEAD"
            }
            name == "@" || name == "HEAD" -> "HEAD"
            else -> reflogOf(name) ?: notFound("Nothing in the repository is called \"${shown(text)}\"")
        }
        return if (at != null) entryAt(log, at, text) else entry(log, number!!, text)
    }

    /**
     * `name@{date}`: the value [name] had at [at], seconds since 1970, as git reads its reflog: the newest entry made then
     * or before. Before the oldest entry, what the oldest replaced, or else what it made, as git gives with a warning.
     */
    private suspend fun entryAt(name: String, at: Long, text: String): ObjectId {
        val lines = reflog(name)
        if (lines.isNullOrEmpty()) notFound("${shown(text)}: ${name.removePrefix("refs/heads/")} has no reflog")
        lines.lastOrNull { it.time <= at }?.let { return it.new }
        val oldest = lines.first()
        return oldest.old.takeUnless { it == ZERO } ?: oldest.new
    }

    /**
     * `name@{push}`: the remote-tracking branch a push of [name] would update, as git works it out: the remote from
     * `branch.<name>.pushRemote`, `remote.pushDefault` or the branch's own remote; the branch there from the remote's push
     * refspecs or else `push.default`; and the remote-tracking branch that maps to. `upstream` is the branch's upstream,
     * and `simple`, the default, is that only where it is also the branch of the same name.
     */
    private suspend fun push(name: String, text: String): ObjectId {
        val branch = branchOf(name, text)
        val config = index.currentConfig()
        val remote = config["branch.$branch.pushremote"] ?: config["remote.pushdefault"] ?: config["branch.$branch.remote"] ?: "origin"
        val local = "refs/heads/$branch"
        fun tracking(destination: String) = config.all("remote.$remote.fetch").mapNotNull { it?.let(RefSpec::parse) }.firstNotNullOfOrNull { it.map(destination) }
            ?: notFound("${shown(text)}: the push destination $destination on $remote has no remote-tracking branch")
        val explicit = config.all("remote.$remote.push").mapNotNull { it?.let(RefSpec::parse) }
        val wanted = when {
            explicit.isNotEmpty() -> tracking(explicit.firstNotNullOfOrNull { it.map(local) } ?: notFound("${shown(text)}: the push refspecs of $remote do not push $branch"))
            config.boolean("remote.$remote.mirror") == true -> tracking(local)
            else -> when (val mode = config["push.default"]?.lowercase() ?: "simple") {
                "nothing" -> notFound("${shown(text)}: push.default is nothing, so a push has no destination")
                "matching", "current" -> tracking(local)
                "upstream", "tracking" -> upstreamOf(branch, text)
                "simple" -> {
                    val upstream = upstreamOf(branch, text)
                    val current = tracking(local)
                    if (upstream != current) notFound("${shown(text)}: cannot resolve 'simple' push to a single destination")
                    current
                }
                else -> notFound("${shown(text)}: push.default is $mode, which git does not know")
            }
        }
        return references.find(wanted)?.takeIf { it.name == wanted }?.id ?: notFound("${shown(text)}: the remote-tracking branch $wanted does not exist")
    }

    /** The whole name of the reference [name] means, as git looks for a reflog: the first of its places that has one, or else that exists. */
    private suspend fun reflogOf(name: String): String? {
        val candidates = listOf(name, "refs/$name", "refs/tags/$name", "refs/heads/$name", "refs/remotes/$name", "refs/remotes/$name/HEAD")
            .filter { RefNames.isValid(it) || it == "HEAD" }
        candidates.firstOrNull { storage.kind(logPath(it)) != null }?.let { return it }
        return references.find(name)?.name
    }

    private fun logPath(name: String) = "${if (name == "HEAD" || !name.startsWith("refs/")) gitDirectory else commonDirectory}/logs/$name"

    /** The entries of [name]'s reflog, oldest first, or null when it has none. */
    private suspend fun reflog(name: String): List<LogLine>? {
        val bytes = storage.readWhole(logPath(name), limits) ?: return null
        return bytes.decodeToString().split('\n').filter { it.isNotEmpty() }.mapNotNull(LogLine::parse)
    }

    /** `name@{n}`: the value [name] had n changes ago, as git reads its reflog. */
    private suspend fun entry(name: String, n: Int, text: String): ObjectId {
        val lines = reflog(name)
        if (lines.isNullOrEmpty()) notFound("${shown(text)}: ${name.removePrefix("refs/heads/")} has no reflog")
        if (n < lines.size) return lines[lines.size - 1 - n].new.takeUnless { it == ZERO } ?: notFound("${shown(text)}: that entry records no value")
        if (n == lines.size) {
            val old = lines.first().old
            if (old != ZERO) return old
        }
        notFound("${shown(text)}: the reflog of ${name.removePrefix("refs/heads/")} has only ${lines.size} entries")
    }

    /** The branch, or commit, checked out [n] times before, from `HEAD`'s reflog. */
    private suspend fun previousCheckout(n: Int, text: String): String {
        val lines = reflog("HEAD").orEmpty()
        var seen = 0
        for (line in lines.asReversed()) {
            val moving = MOVING.matchEntire(line.message) ?: continue
            if (++seen == n) return moving.groupValues[1]
        }
        notFound("${shown(text)}: fewer than $n branches were checked out before this one")
    }

    /** `name@{upstream}`: the branch [name] follows, by its configuration. */
    private suspend fun upstream(name: String, text: String): ObjectId {
        val tracking = upstreamOf(branchOf(name, text), text)
        return references.find(tracking)?.takeIf { it.name == tracking }?.id
            ?: notFound("${shown(text)}: the upstream branch $tracking does not exist")
    }

    /** The branch [name] means before `@{...}`: the one checked out when it is empty, `@` or `HEAD`. */
    private suspend fun branchOf(name: String, text: String): String = when {
        name.isEmpty() || name == "@" || name == "HEAD" -> when (val head = references.head()) {
            is Head.Branch -> head.shortName
            is Head.Unborn -> head.shortName
            is Head.Detached -> notFound("${shown(text)}: HEAD does not point to a branch")
        }
        else -> references.find("refs/heads/$name")?.name?.removePrefix("refs/heads/") ?: notFound("${shown(text)}: there is no branch $name")
    }

    /** The whole name of the reference [branch]'s upstream is kept under here: a remote-tracking branch, or a branch of this repository. */
    private suspend fun upstreamOf(branch: String, text: String): String {
        val config = index.currentConfig()
        val remote = config["branch.$branch.remote"]
        val merge = config["branch.$branch.merge"]
        if (remote == null || merge == null) notFound("${shown(text)}: no upstream is configured for the branch $branch")
        return if (remote == ".") merge else config.all("remote.$remote.fetch").mapNotNull { it?.let(RefSpec::parse) }.firstNotNullOfOrNull { it.map(merge) }
            ?: notFound("${shown(text)}: the upstream ${merge} is not stored as a remote-tracking branch")
    }

    /** `name-n-gabbrev`, as `git describe` writes it: the commit the abbreviation names. */
    private suspend fun describe(text: String): ObjectId? {
        val match = DESCRIBED.find(text) ?: return null
        val id = try {
            objects.find(match.groupValues[1].lowercase())
        } catch (e: com.oddlyclever.kgit.GitException) {
            if (e.failure == GitFailure.Ambiguous) throw e
            return null
        }
        return id.takeIf { objects.read(it) is Commit }
    }

    /** Every reference's commit and `HEAD`'s, for `:/`. */
    private suspend fun allStarts(): List<Commit> = buildList {
        val ids = LinkedHashSet<ObjectId>()
        when (val head = references.head()) {
            is Head.Branch -> ids += head.id
            is Head.Detached -> ids += head.id
            is Head.Unborn -> {}
        }
        for (reference in references.all()) ids += reference.id
        for (id in ids) (peelTags(id) as? Commit)?.let { add(it) }
    }

    /**
     * The youngest commit reachable from [starts] whose message [pattern] matches, as git searches: by commit time,
     * newest first. A leading `!-` looks for one it does not match, and `!!` stands for a `!`.
     */
    private suspend fun search(starts: List<Commit>, pattern: String, text: String): ObjectId {
        var negative = false
        val wanted = when {
            pattern.startsWith("!-") -> { negative = true; pattern.substring(2) }
            pattern.startsWith("!!") -> pattern.substring(1)
            pattern.startsWith("!") -> notFound("\"${shown(text)}\": only !- and !! may follow the / of a message search")
            else -> pattern
        }
        if (text.startsWith(":/") && pattern.isEmpty()) notFound("\":/\" needs something to look for")
        val regex = try {
            Regex(posixDots(wanted))
        } catch (e: IllegalArgumentException) {
            notFound("\"${shown(text)}\": ${shown(wanted)} is not a pattern kgit can read")
        }
        val queue = ArrayList<Commit>()
        val seen = HashSet<ObjectId>()
        for (start in starts.sortedByDescending { it.committer.at }) if (seen.add(start.id)) queue += start
        var visited = 0
        while (queue.isNotEmpty()) {
            val commit = queue.removeAt(0)
            if (++visited > limits.maxObjectCount) notFound("\"${shown(text)}\" looked through ${limits.maxObjectCount} commits without an answer")
            if (regex.containsMatchIn(commit.message) != negative) return commit.id
            for (parent in commit.parents) {
                if (!seen.add(parent)) continue
                val next = objects.commit(parent)
                val at = queue.indexOfFirst { it.committer.at < next.committer.at }
                if (at < 0) queue += next else queue.add(at, next)
            }
        }
        notFound("No commit's message matches \"${shown(wanted)}\"")
    }

    /** `:path` and `:n:path`: the index's entry at stage 0, or n. */
    private suspend fun inIndex(text: String): ObjectId {
        val stageMatch = Regex("^:([0-3]):").find(text)
        val stage = stageMatch?.groupValues?.get(1)?.toInt() ?: 0
        val path = normalised(if (stageMatch != null) text.substring(3) else text.substring(1), text)
        val entries = index.read().entries.filter { it.pathText == path }
        entries.firstOrNull { it.stage == stage }?.let { return it.id }
        if (entries.isNotEmpty()) notFound("${shown(text)}: $path is in the index, but not at stage $stage")
        notFound("${shown(text)}: $path is not in the index")
    }

    /** `rev:path`: the file or directory at [path] in the tree [rev] names. */
    private suspend fun atPath(rev: String, rawPath: String, text: String): ObjectId {
        val tree = treeOf(revision(rev, 0), text)
        val path = normalised(rawPath, text)
        if (path.isEmpty()) return tree.id
        var here = tree
        val parts = path.split('/')
        for ((i, part) in parts.withIndex()) {
            val entry = here.entry(part) ?: notFound("${shown(text)}: $path is not in ${shown(rev)}")
            if (i == parts.lastIndex) return entry.id
            if (entry.mode != FileMode.Directory) notFound("${shown(text)}: $path is not in ${shown(rev)}")
            here = objects.read(entry.id) as? Tree ?: notFound("${shown(text)}: $path is not in ${shown(rev)}")
        }
        notFound("${shown(text)}: $path is not in ${shown(rev)}")
    }

    /** [path] from the top of the working tree: `.` and `..` taken away, and a trailing `/`, as git takes them. */
    private fun normalised(path: String, text: String): String {
        if (!path.startsWith("./") && !path.startsWith("../") && path != "." && path != "..") return path.trimEnd('/')
        val parts = ArrayList<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> if (parts.isEmpty()) notFound("${shown(text)}: $path is outside the repository") else parts.removeAt(parts.lastIndex)
            else -> parts += part
        }
        return parts.joinToString("/")
    }

    private class LogLine(val old: ObjectId, val new: ObjectId, val time: Long, val message: String) {
        companion object {
            fun parse(line: String): LogLine? {
                if (line.length < 82) return null
                val old = ObjectId.parseOrNull(line.substring(0, 40)) ?: return null
                val new = ObjectId.parseOrNull(line.substring(41, 81)) ?: return null
                // `<who> <<email>> <seconds> <zone>`, then a tab and the message.
                val time = line.substring(82).substringBefore('\t').substringAfterLast('>').trim().split(' ').firstOrNull()?.toLongOrNull() ?: 0
                return LogLine(old, new, time, line.substringAfter('\t', ""))
            }
        }
    }

    companion object {
        private const val MOST_TEXT = 4096
        private const val MOST_STEPS = 1000
        private const val MOST_SHOWN = 200
        private val ZERO = ObjectId.parseOrNull("0".repeat(40))!!
        private val MOVING = Regex("^checkout: moving from (.+) to .+$")
        private val DESCRIBED = Regex("""-g([0-9a-fA-F]{4,40})$""")

        private fun shown(text: String) = text.take(MOST_SHOWN)

        /** [pattern] with each `.` outside brackets matching a line break as well, as a POSIX pattern's does. */
        internal fun posixDots(pattern: String): String = buildString {
            var escaped = false
            var bracket = false
            for (c in pattern) {
                when {
                    escaped -> { append(c); escaped = false }
                    c == '\\' -> { append(c); escaped = true }
                    bracket -> { append(c); if (c == ']') bracket = false }
                    c == '[' -> { append(c); bracket = true }
                    c == '.' -> append("[\\s\\S]")
                    else -> append(c)
                }
            }
        }
    }
}

/** The time dates in `@{...}` are read against, for one call to [Revisions.resolve]. */
private class ReadAt(val seconds: Long) : AbstractCoroutineContextElement(ReadAt) {
    companion object Key : CoroutineContext.Key<ReadAt>
}
