package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.MergeFiles
import com.oddlyclever.kgit.internal.Sequencer
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.RefNames
import com.oddlyclever.kgit.internal.RefUpdates
import com.oddlyclever.kgit.internal.readStart
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.replace
import com.oddlyclever.kgit.internal.withoutSection
import com.oddlyclever.kgit.internal.writeSymbolic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The parts of a repository that committing, branches and tags share. */
internal class Recording(
    val storage: GitStorage,
    val gitDirectory: String,
    val commonDirectory: String,
    val bare: Boolean,
    val limits: GitLimits,
    val objects: ObjectDatabase,
    val references: References,
    val index: Index,
    /** Run after a commit is made, for housekeeping where the application allows it. */
    val afterWrite: suspend () -> Unit = {},
) {
    /** Changes to references, with `HEAD` and the other per-worktree names those of the worktree at [directory]. */
    suspend fun updates(directory: String = gitDirectory): RefUpdates {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val config = index.currentConfig()
        return RefUpdates(writable, directory, commonDirectory, limits, config.boolean("core.logallrefupdates") ?: !bare)
    }

    /** Signs commits and tags where asked; see `Repository.signer`. */
    var signer: Signer? = null

    /** Checks signatures; see `Repository.verifier`. */
    var verifier: Verifier? = null

    /**
     * [text], a commit or tag as written, signed by [signer] and the signature placed by [place], when [wanted] or else
     * the setting [setting] asks for it, as git decides; [text] itself otherwise. The format is `gpg.format`'s and the
     * key `user.signingKey`, or for OpenPGP and X.509 without one [who]'s name and email, as git chooses it.
     */
    suspend fun signed(text: String, wanted: Boolean?, setting: String, who: Person, place: (String, String) -> String): String {
        val config = index.currentConfig()
        if (!(wanted ?: config.boolean(setting) ?: false)) return text
        if (signer == null) refused("Signing is asked for, by ${if (wanted == true) "the call" else setting}, and no signer was given: set Repository.signer")
        return place(text, signature(text, who))
    }

    /** The id a signed push names its pusher by: the signer's for the key, or else the key itself, as git names it. */
    suspend fun signingKeyId(who: Person): String {
        val config = index.currentConfig()
        val format = SignatureFormat.of(config["gpg.format"])
        val key = config["user.signingkey"] ?: if (format == SignatureFormat.Ssh) null else "${who.name} <${who.email}>"
        return signer?.keyId(format, key) ?: key ?: "${who.name} <${who.email}>"
    }

    /** The signature [signer] gives for [text], in `gpg.format` with `user.signingKey` or [who], as git asks for one. */
    suspend fun signature(text: String, who: Person): String {
        val config = index.currentConfig()
        val signing = signer ?: refused("Signing is asked for, and no signer was given: set Repository.signer")
        val format = SignatureFormat.of(config["gpg.format"])
        val key = config["user.signingkey"] ?: if (format == SignatureFormat.Ssh) null else "${who.name} <${who.email}>"
        val signature = signing.sign(SigningRequest(text.encodeToByteArray(), format, key))
        return if (signature.endsWith("\n")) signature else signature + "\n"
    }

    /** Who to record in a reflog for a change no person was given for: `user.name` and `user.email`, when set. */
    suspend fun configuredPerson(): Person? {
        val config = index.currentConfig()
        val name = config["user.name"] ?: return null
        val email = config["user.email"] ?: return null
        return Person(name, email, kotlin.time.Clock.System.now(), 0)
    }

    suspend fun writable(): WritableGitStorage = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")

    fun checkName(kind: String, name: String) {
        if (!RefNames.isWellFormed("refs/$kind/$name") || name.startsWith('-') || name == "HEAD") refused("\"$name\" cannot name a ${kind.removeSuffix("s").replace("head", "branch")}")
    }
}

/**
 * Making commits, as `git commit` does. See [Repository.commits].
 *
 * ```kotlin
 * val me = Person("A. Author", "author@example.com", Clock.System.now())
 * repository.index.stage("notes/today.md")
 * val commit = repository.commits.create("Add today's notes", author = me)
 * repository.commits.create("Add today's notes, and yesterday's", committer = me, amend = true)   // the author stays
 * ```
 */
class Commits internal constructor(private val recording: Recording) {
    /**
     * Commits what is staged, and moves the branch `HEAD` leads to onto it: the branch's first commit when it has none
     * yet, or `HEAD` itself when it is detached. Returns the commit.
     *
     * The message is stored as it is given, with a newline added at its end when it has none, as `git commit-tree`
     * stores it: tidy it first if it needs tidying. The same tree, parents, people, times and message give the commit
     * git would make, with the same id.
     *
     * While a merge is in progress, git's or [Merges.merge]'s, the commit finishes it: the commits being merged are its
     * further parents, as `git commit` makes them, it is made even if it changes nothing, and the merge's state is
     * cleared. Every conflict must be resolved first, by staging each path. While a cherry-pick or revert is stopped,
     * the commit is the one it stopped at, as `git commit` makes it then: a cherry-pick's keeps the picked commit's
     * author unless one is given; [Picks.proceed] then carries on with the rest.
     *
     * The branch moves only from the commit it was at when this began, under git's lock; another program that moved it
     * meanwhile is a [GitFailure.Conflict], and nothing is changed but an object that nothing names. Where git keeps a
     * reflog, the commit is recorded in it as `git commit` records it. Where [Housekeeping.automatic] allows it,
     * housekeeping may run afterwards.
     *
     * @param author who wrote the change, and when: needed for a new commit; when amending, the last commit's author
     *   unless given, as `git commit --amend` keeps it, and during a cherry-pick, the picked commit's.
     * @param committer who made the commit, and when; [author] unless given.
     * @param amend whether to replace the last commit, with its parents, as `git commit --amend` does.
     * @param allowEmpty whether to make a commit that changes nothing, which git refuses unless told to.
     * @param sign whether to sign it with [Repository.signer], as `git commit -S` does: `commit.gpgSign` unless given.
     *   The signature is the `gpgsig` header, as git writes it.
     * @throws GitException [GitFailure.Refused] when nothing is staged that the last commit does not have, unless
     *   [allowEmpty] or a merge is being finished, or when amending during a merge, or when it is to be signed and no
     *   signer was given; [GitFailure.Conflict] when a
     *   conflict is not resolved, or the branch moved meanwhile; [GitFailure.NotFound] when amending and there is no
     *   commit yet; and the failures of reading the repository.
     */
    suspend fun create(message: String, author: Person? = null, committer: Person? = null, amend: Boolean = false, allowEmpty: Boolean = false, sign: Boolean? = null): Commit =
        make(message, author, committer, amend, allowEmpty, reflog = null, sign = sign)

    /**
     * [create], with [reflog] in place of the reflog line `git commit` writes, when given. Merges, cherry-picks, reverts
     * and rebases make their commits here, so each is signed by `commit.gpgSign`, as git's are.
     */
    internal suspend fun make(message: String, author: Person?, committer: Person?, amend: Boolean, allowEmpty: Boolean, reflog: String?, withoutHead: Boolean = false, sign: Boolean? = null): Commit =
        withContext(Dispatchers.Default) {
            val r = recording
            r.index.writing.withLock {
                val merging = MergeFiles(r.storage, r.gitDirectory, r.limits).heads()
                if (amend && merging.isNotEmpty()) refused("A merge is in progress, and is finished by a commit, not amended")
                // A cherry-pick or revert stopped: this commit is the one it stopped at, as `git commit` makes it.
                val picking = Sequencer(r.storage, r.gitDirectory, r.limits).stopped()
                val picked = picking?.takeIf { (_, reverting) -> !reverting }?.let { (id, _) -> r.objects.commit(id) }
                val entries = r.index.read().entries
                val conflicted = entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
                if (conflicted.isNotEmpty()) conflict("These have conflicts that are not resolved: ${conflicted.joinToString(", ")}")
                val tree = writeTree(entries.filter { it.stage == 0 && !it.intentToAdd })
                val head = r.references.head()
                val current: ObjectId? = when (head) {
                    is Head.Branch -> head.id
                    is Head.Detached -> head.id
                    is Head.Unborn -> null
                }
                val amended = if (amend) r.objects.commit(current ?: notFound("There is no commit yet to amend")) else null
                val parents = when {
                    amended != null -> amended.parents
                    // A merge of branches that already have this one records only them, as git's does.
                    withoutHead -> merging
                    current != null -> listOf(current) + merging
                    else -> merging
                }
                val writer = author ?: amended?.author ?: picked?.author ?: committer ?: throw IllegalArgumentException("A new commit needs an author")
                val maker = committer ?: author ?: writer
                if (!amend && !allowEmpty && merging.isEmpty()) {
                    val before = current?.let { r.objects.commit(it).tree } ?: EMPTY_TREE
                    if (before == tree) refused("Nothing is staged that ${if (current == null) "an empty tree" else "the last commit"} does not have")
                }
                val text = buildString {
                    append("tree $tree\n")
                    parents.forEach { append("parent $it\n") }
                    append("author ${writer.line()}\n")
                    append("committer ${maker.line()}\n")
                    append('\n')
                    append(message)
                    if (!message.endsWith("\n")) append('\n')
                }
                val written = r.signed(text, sign, "commit.gpgsign", maker, SignedObjects::signCommit)
                val id = r.objects.insert(ObjectKind.Commit, written.encodeToByteArray())
                val commit = r.objects.commit(id)
                val subject = commit.subject
                val what = when {
                    reflog != null -> reflog
                    amend -> "commit (amend): $subject"
                    merging.isNotEmpty() -> "commit (merge): $subject"
                    picked != null -> "commit (cherry-pick): $subject"
                    current == null -> "commit (initial): $subject"
                    else -> "commit: $subject"
                }
                val updates = r.updates()
                when (head) {
                    is Head.Branch -> {
                        updates.update(head.name, current, id, maker to what)
                        updates.log("HEAD", current, id, maker, what)
                    }
                    is Head.Unborn -> {
                        updates.update(head.name, null, id, maker to what)
                        updates.log("HEAD", null, id, maker, what)
                    }
                    is Head.Detached -> updates.update("HEAD", current, id, maker to what)
                }
                MergeFiles(r.storage, r.gitDirectory, r.limits).clear(r.writable())
                if (picking != null) Sequencer(r.storage, r.gitDirectory, r.limits).clearStopped(r.writable())
                commit
            }
        }.also { recording.afterWrite() }

    /** Writes the trees of [entries], as git writes them, and returns the top one. */
    private suspend fun writeTree(entries: List<RawEntry>): ObjectId {
        class Node {
            val files = ArrayList<Pair<String, RawEntry>>()
            val directories = LinkedHashMap<String, Node>()
        }
        val top = Node()
        for (entry in entries) {
            val parts = entry.pathText.split('/')
            var node = top
            for (part in parts.dropLast(1)) node = node.directories.getOrPut(part) { Node() }
            node.files += parts.last() to entry
        }
        suspend fun write(node: Node): ObjectId {
            // git's order: by name, a directory's name read as if a / followed it.
            val items = ArrayList<Triple<ByteArray, String, ObjectId>>()
            for ((name, entry) in node.files) items += Triple(name.encodeToByteArray(), modeText(entry.fileMode), entry.id)
            for ((name, child) in node.directories) items += Triple(name.encodeToByteArray(), "40000", write(child))
            items.sortWith { a, b -> RawEntry.compareBytes(key(a), key(b)) }
            val out = ArrayList<Byte>()
            for ((name, mode, id) in items) {
                out.addAll(mode.encodeToByteArray().toList())
                out += ' '.code.toByte()
                out.addAll(name.toList())
                out += 0
                out.addAll(id.toByteArray().toList())
            }
            return recording.objects.insert(ObjectKind.Tree, out.toByteArray())
        }
        return write(top)
    }

    private fun key(item: Triple<ByteArray, String, ObjectId>): ByteArray = if (item.second == "40000") item.first + '/'.code.toByte() else item.first

    private fun modeText(mode: FileMode) = when (mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "40000"
    }

    private companion object {
        val EMPTY_TREE = ObjectId.parse("4b825dc642cb6eb9a060e54bf8d69288fbee4904")
    }
}

/**
 * Making, renaming and removing branches, as `git branch` does. See [Repository.branches]; reading them is
 * [References.branches].
 */
class Branches internal constructor(
    private val recording: Recording,
    /** The repository's worktrees, the main one first; see [Worktrees.list]. */
    private val worktrees: suspend () -> List<Worktree>,
) {
    /**
     * Makes the branch [name] at [at], `HEAD`'s commit unless given, as `git branch` does.
     *
     * @param force whether to move a branch of that name that is there already, as `git branch --force`; never one a
     *   worktree has checked out or is rebasing, this one's or another's, as git never moves it.
     * @throws GitException [GitFailure.Refused] for a name git would not take, a branch that is there already, or one a
     *   worktree has checked out or is rebasing; [GitFailure.NotFound] when there is no commit to make it at.
     */
    suspend fun create(name: String, at: ObjectId? = null, force: Boolean = false): Reference = withContext(Dispatchers.Default) {
        val r = recording
        r.checkName("heads", name)
        val full = "refs/heads/$name"
        val head = r.references.head()
        val commit = r.objects.commit(at ?: when (head) {
            is Head.Branch -> head.id
            is Head.Detached -> head.id
            is Head.Unborn -> notFound("There is no commit yet to make a branch at")
        }).id
        val updates = r.updates()
        val before = updates.current(full)
        if (before != null && !force) refused("The branch $name is there already")
        if (before != null) usedBy(full)?.let { refused("$name is checked out in the worktree at ${it.path}, and git does not move it this way") }
        val who = r.configuredPerson()
        // As git words it: the branch checked out when none was given, or what was given.
        val start = at?.toString() ?: if (head is Head.Branch) head.name.removePrefix("refs/heads/") else "HEAD"
        updates.update(full, before, commit, who?.let { it to (if (before == null) "branch: Created from $start" else "branch: Reset to $start") })
        Reference(full, commit, null)
    }

    /**
     * Renames the branch [from] to [to], with its configuration and its reflog, as `git branch --move` does. Every
     * worktree that has it checked out, this one or another, has its `HEAD` moved with it, and the move recorded in
     * that `HEAD`'s reflog.
     *
     * @throws GitException [GitFailure.NotFound] when there is no such branch; [GitFailure.Refused] for a name git would
     *   not take, one taken unless [force], one taken that a worktree has checked out even with [force], or a branch a
     *   worktree is rebasing.
     */
    suspend fun rename(from: String, to: String, force: Boolean = false): Reference = withContext(Dispatchers.Default) {
        val r = recording
        r.checkName("heads", to)
        val old = "refs/heads/$from"
        val new = "refs/heads/$to"
        val updates = r.updates()
        val id = updates.current(old) ?: notFound("There is no branch $from")
        val taken = updates.current(new)
        if (taken != null && !force) refused("The branch $to is there already")
        if (taken != null && new != old) usedBy(new)?.let { refused("$to is checked out in the worktree at ${it.path}, and git does not move it this way") }
        val all = uses()
        all.firstOrNull { it.rebasing == old }?.let { refused("$from is being rebased in the worktree at ${it.path}") }
        val moving = all.filter { it.head == old }
        if (taken != null) updates.delete(new)
        updates.moveLog(old, new)
        val who = r.configuredPerson()
        val said = "Branch: renamed $old to $new"
        updates.update(new, null, id, null)
        // git records the rename in the branch's own reflog as a move from where it was to the same place.
        if (who != null) updates.log(new, id, id, who, said)
        val writable = r.writable()
        val config = r.storage.readWhole("${r.commonDirectory}/config", r.limits)?.decodeToString().orEmpty()
        writable.replace("${r.commonDirectory}/config", withoutSection(config, "branch", from, renamed = to).encodeToByteArray())
        updates.delete(old)
        for (use in moving) {
            writable.writeSymbolic(use.directory, "HEAD", new)
            // git records the move in each such HEAD's reflog as a branch made anew.
            if (who != null) r.updates(use.directory).log("HEAD", null, id, who, said)
        }
        Reference(new, id, null)
    }

    /**
     * Removes the branch [name], its configuration and its reflog, as `git branch --delete` does. One whose commits
     * `HEAD` does not have is refused unless [force], as they would be left for git to collect. One a worktree has
     * checked out or is rebasing, this one or another, is refused even with [force], as git refuses it; a bare
     * repository's own `HEAD` does not count.
     *
     * @throws GitException [GitFailure.NotFound] when there is no such branch; [GitFailure.Refused] for a branch a
     *   worktree has checked out or is rebasing, or one not merged.
     */
    suspend fun delete(name: String, force: Boolean = false): Unit = withContext(Dispatchers.Default) {
        val r = recording
        val full = "refs/heads/$name"
        val updates = r.updates()
        val id = updates.current(full) ?: notFound("There is no branch $name")
        val head = r.references.head()
        usedBy(full)?.let { refused("$name is checked out in the worktree at ${it.path}") }
        if (!force) {
            val at = when (head) {
                is Head.Branch -> head.id
                is Head.Detached -> head.id
                is Head.Unborn -> null
            }
            val merged = at != null && reaches(at, id)
            if (!merged) refused("$name has commits HEAD does not have; delete it with force to lose them")
        }
        updates.delete(full)
        val config = r.storage.readWhole("${r.commonDirectory}/config", r.limits)?.decodeToString().orEmpty()
        r.writable().replace("${r.commonDirectory}/config", withoutSection(config, "branch", name).encodeToByteArray())
    }

    /** What one worktree has checked out, and the branch it is rebasing, by their full names. */
    private class Use(val path: String, val directory: String, val bare: Boolean, val head: String?, val rebasing: String?)

    /** What each worktree has checked out and is rebasing, the main one first. */
    private suspend fun uses(): List<Use> = worktrees().map { worktree ->
        val r = recording
        val directory = worktree.name?.let { "${r.commonDirectory}/worktrees/$it" } ?: r.commonDirectory
        val head = when (val at = worktree.head) {
            is Head.Branch -> at.name
            is Head.Unborn -> at.name
            else -> null
        }
        val rebasing = listOf("rebase-merge", "rebase-apply").firstNotNullOfOrNull { state ->
            r.storage.readStart("$directory/$state/head-name", 4096)?.trim()?.takeIf { it.startsWith("refs/heads/") }
        }
        Use(worktree.path, directory, worktree.isBare, head, rebasing)
    }

    /**
     * The worktree that has [full] checked out or is rebasing it, as git looks for one before it deletes or moves a
     * branch; a bare repository's `HEAD` is not a worktree's, as git does not count it.
     */
    private suspend fun usedBy(full: String): Use? = uses().firstOrNull { !it.bare && (it.head == full || it.rebasing == full) }

    private suspend fun reaches(from: ObjectId, wanted: ObjectId): Boolean {
        val seen = HashSet<ObjectId>()
        val waiting = ArrayDeque(listOf(from))
        while (waiting.isNotEmpty()) {
            val id = waiting.removeLast()
            if (id == wanted) return true
            if (!seen.add(id)) continue
            if (!recording.objects.contains(id)) continue
            waiting += recording.objects.commit(id).parents
        }
        return false
    }
}

/** Making and removing tags, as `git tag` does. See [Repository.tags]; reading them is [References.tags]. */
class Tags internal constructor(private val recording: Recording) {
    /**
     * Makes the tag [name] at [target], as `git tag` does: lightweight, naming [target] itself, or with a [message], an
     * annotated tag object that records [tagger] and the message. The same inputs give git's id.
     *
     * @param force whether to move a tag of that name that is there already, as `git tag --force`.
     * @param sign whether to sign an annotated tag with [Repository.signer], as `git tag -s` does: `tag.gpgSign` unless
     *   given. The signature follows the message, as git writes it. A lightweight tag is never signed.
     * @throws GitException [GitFailure.Refused] for a name git would not take, a tag that is there already, a signed
     *   tag with no message, or one to be signed with no signer given;
     *   [GitFailure.NotFound] when [target] is not here.
     */
    suspend fun create(name: String, target: ObjectId, message: String? = null, tagger: Person? = null, force: Boolean = false, sign: Boolean? = null): Reference =
        withContext(Dispatchers.Default) {
            val r = recording
            r.checkName("tags", name)
            val full = "refs/tags/$name"
            val updates = r.updates()
            val before = updates.current(full)
            if (before != null && !force) refused("The tag $name is there already")
            val kind = r.objects.read(target).let {
                when (it) {
                    is Commit -> "commit"
                    is Tree -> "tree"
                    is Blob -> "blob"
                    is Tag -> "tag"
                }
            }
            if (message == null && sign == true) refused("A signed tag needs a message, as git's does")
            val id = if (message == null) {
                target
            } else {
                val who = tagger ?: r.configuredPerson() ?: refused("An annotated tag needs a tagger")
                val text = buildString {
                    append("object $target\ntype $kind\ntag $name\ntagger ${who.line()}\n\n")
                    append(message)
                    if (!message.endsWith("\n")) append('\n')
                }
                r.objects.insert(ObjectKind.Tag, r.signed(text, sign, "tag.gpgsign", who, SignedObjects::signTag).encodeToByteArray())
            }
            updates.update(full, before, id, null)
            Reference(full, id, null)
        }

    /**
     * Removes the tag [name], as `git tag --delete` does.
     *
     * @throws GitException [GitFailure.NotFound] when there is no such tag.
     */
    suspend fun delete(name: String): Unit = withContext(Dispatchers.Default) {
        val updates = recording.updates()
        updates.current("refs/tags/$name") ?: notFound("There is no tag $name")
        updates.delete("refs/tags/$name")
    }
}
