package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.RefNames
import com.oddlyclever.kgit.internal.readStart
import com.oddlyclever.kgit.internal.readWhole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A repository's names for its objects: branches, the branches of other repositories as last fetched, tags, and what is
 * checked out. See [Repository.references].
 *
 * Each call reads the repository as it is at that moment, so a branch that git or another program moved is seen.
 * References are read from both places git keeps them, one to a file and packed together.
 *
 * A name that git itself would not accept is passed over, as git does, and so is a symbolic reference to one that is
 * gone. A file that should hold a reference and does not is a [GitFailure.Damaged].
 */
class References internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
) {
    /**
     * What is checked out.
     *
     * @throws GitException [GitFailure.Damaged] if the repository does not say.
     */
    suspend fun head(): Head = withContext(Dispatchers.Default) {
        when (val value = loose("HEAD") ?: damaged("The repository has no HEAD")) {
            is Value.Direct -> Head.Detached(value.id)
            is Value.Symbolic -> follow(value.name)?.let { Head.Branch(value.name, it) } ?: Head.Unborn(value.name)
        }
    }

    /** The repository's own branches, by name. */
    suspend fun branches(): List<Reference> = below(Reference.BRANCHES)

    /**
     * The branches of other repositories as they were when last fetched, by name, such as `origin/main`. `origin/HEAD`
     * is among them where it is known: the one that repository has checked out.
     */
    suspend fun remoteBranches(): List<Reference> = below(Reference.REMOTES)

    /** The tags, by name. An annotated one leads to a [Tag], and [ObjectDatabase.commit] follows that to the commit. */
    suspend fun tags(): List<Reference> = below(Reference.TAGS)

    /** Every reference there is, by name, those git keeps for itself such as `refs/stash` among them. `HEAD` is not one of these. */
    suspend fun all(): List<Reference> = below("refs/")

    /**
     * The reference [name], or null when there is none. The whole name, `refs/heads/main`, or the short one, `main`,
     * looked for as git does: as it is, then below `refs`, among the tags, the branches, and the remote branches.
     */
    suspend fun find(name: String): Reference? = withContext(Dispatchers.Default) {
        val packed = lazyPacked()
        for (whole in listOf(name, "refs/$name", "refs/tags/$name", "refs/heads/$name", "refs/remotes/$name", "refs/remotes/$name/HEAD")) {
            if (RefNames.isValid(whole)) return@withContext reference(whole, packed) ?: continue
        }
        null
    }

    private sealed interface Value {
        class Direct(val id: ObjectId) : Value
        class Symbolic(val name: String) : Value
    }

    /** The packed references, read once for each call that needs them, and not before. */
    private inner class Packed {
        private var read: Map<String, ObjectId>? = null
        suspend fun all(): Map<String, ObjectId> = read ?: readPacked().also { read = it }
    }

    private fun lazyPacked() = Packed()

    private suspend fun below(prefix: String): List<Reference> = withContext(Dispatchers.Default) {
        val packed = lazyPacked()
        val names = packed.all().keys.filterTo(mutableSetOf()) { it.startsWith(prefix) }
        val directory = prefix.trimEnd('/')
        list(commonDirectory, directory, names)
        if (gitDirectory != commonDirectory) list(gitDirectory, directory, names) { RefNames.isPerWorktree(it) }
        names.sortedWith(RefNames.order).mapNotNull { reference(it, packed) }
    }

    private suspend fun list(root: String, directory: String, into: MutableSet<String>, depth: Int = 0, wanted: (String) -> Boolean = { true }) {
        if (depth > MOST_DIRECTORIES) tooLarge("$directory is more than $MOST_DIRECTORIES directories deep")
        for (entry in storage.list("$root/$directory")) {
            val name = "$directory/$entry"
            if (!RefNames.isWellFormed(name)) continue
            when (storage.kind("$root/$name")) {
                StorageKind.Directory -> list(root, name, into, depth + 1, wanted)
                StorageKind.File -> if (wanted(name)) into += name
                StorageKind.SymbolicLink -> linked(name)
                StorageKind.Other, null -> {}
            }
        }
    }

    private suspend fun reference(name: String, packed: Packed): Reference? {
        val value = loose(name) ?: packed.all()[name]?.let(Value::Direct) ?: return null
        return when (value) {
            is Value.Direct -> Reference(name, value.id, null)
            is Value.Symbolic -> follow(value.name, packed)?.let { Reference(name, it, value.name) }
        }
    }

    /** The object a chain of symbolic references ends at, or null when the last of them is not there. */
    private suspend fun follow(name: String, packed: Packed = lazyPacked()): ObjectId? {
        var here = name
        repeat(MOST_SYMBOLIC) {
            when (val value = loose(here) ?: packed.all()[here]?.let(Value::Direct) ?: return null) {
                is Value.Direct -> return value.id
                is Value.Symbolic -> here = value.name
            }
        }
        damaged("$name leads through more than $MOST_SYMBOLIC references, or round in a circle")
    }

    /** The reference in a file of its own, or null when there is no such file. [name] has been checked to be one. */
    private suspend fun loose(name: String): Value? {
        val root = if (RefNames.isPerWorktree(name)) gitDirectory else commonDirectory
        // Each part, since a directory on the way that is a link leads out of the repository as well as the file would.
        var at = root
        for ((i, part) in name.split('/').withIndex()) {
            at = Paths.resolve(at, part)
            when (storage.kind(at)) {
                StorageKind.File, StorageKind.Directory -> {}
                // `refs` itself may be one: several checkouts sharing a repository have been made that way.
                StorageKind.SymbolicLink -> if (i > 0 || part != "refs") linked(name)
                StorageKind.Other, null -> return null
            }
        }
        val text = storage.readStart(at, MOST_REFERENCE) ?: return null
        if (text.startsWith("ref:")) {
            val target = text.substring(4).trim()
            if (!RefNames.isValid(target)) damaged("$name leads to something that is not a reference")
            return Value.Symbolic(target)
        }
        // FETCH_HEAD says more after the id, so what follows a space is not looked at.
        if (text.length > ObjectId.DIGITS && !text[ObjectId.DIGITS].isWhitespace()) damaged("$name does not hold an object id")
        return Value.Direct(ObjectId.parseOrNull(text.take(ObjectId.DIGITS)) ?: damaged("$name does not hold an object id"))
    }

    private suspend fun readPacked(): Map<String, ObjectId> {
        val text = storage.readWhole("$commonDirectory/packed-refs", limits)?.decodeToString() ?: return emptyMap()
        return buildMap {
            for (line in text.lineSequence()) {
                // '#' says how the file was written, and '^' what the tag above it finally names, which the tag says too.
                if (line.isEmpty() || line[0] == '#' || line[0] == '^') continue
                val id = ObjectId.parseOrNull(line.take(ObjectId.DIGITS))
                if (id == null || line.getOrNull(ObjectId.DIGITS) != ' ') damaged("packed-refs has a line that is not a reference")
                val name = line.substring(ObjectId.DIGITS + 1)
                if (RefNames.isValid(name)) put(name, id)
            }
        }
    }

    private fun linked(name: String): Nothing = unsupported("$name is, or is inside, a symbolic link, which kgit does not follow")

    private companion object {
        const val MOST_SYMBOLIC = 5
        const val MOST_DIRECTORIES = 64

        /** Enough for any name a file system takes. */
        const val MOST_REFERENCE = 8 * 1024
    }
}

/** A name for an object: a branch, a remote branch, a tag, or one of git's own. */
class Reference internal constructor(
    /** The whole name, such as `refs/heads/main`. */
    val name: String,
    /** What it names now: a commit, for a branch; for an annotated tag, the [Tag]. */
    val id: ObjectId,
    /** The whole name of the reference this one follows, when it is symbolic as `origin/HEAD` is; null for most. */
    val symbolicTarget: String?,
) {
    /** The name as people say it: `main`, `origin/main` or `v1.0`. */
    val shortName: String
        get() = listOf(BRANCHES, TAGS, REMOTES, "refs/").firstOrNull(name::startsWith)?.let(name::removePrefix) ?: name

    override fun equals(other: Any?): Boolean =
        other is Reference && name == other.name && id == other.id && symbolicTarget == other.symbolicTarget

    override fun hashCode(): Int = name.hashCode()

    override fun toString(): String = "$name $id"

    internal companion object {
        const val BRANCHES = "refs/heads/"
        const val REMOTES = "refs/remotes/"
        const val TAGS = "refs/tags/"
    }
}

/** What a repository has checked out; see [References.head]. */
sealed interface Head {
    /** A branch, and the commit it is at. */
    class Branch internal constructor(
        /** The branch's whole name, such as `refs/heads/main`. */
        val name: String,
        /** The commit it is at. */
        val id: ObjectId,
    ) : Head {
        /** The name as people say it, such as `main`. */
        val shortName: String get() = name.removePrefix(Reference.BRANCHES)
        override fun toString(): String = "$name $id"
    }

    /** A branch with no commit yet, as in a repository that was just made. */
    class Unborn internal constructor(
        /** The whole name the branch will have, such as `refs/heads/main`. */
        val name: String,
    ) : Head {
        /** The name as people say it, such as `main`. */
        val shortName: String get() = name.removePrefix(Reference.BRANCHES)
        override fun toString(): String = "$name, with no commit yet"
    }

    /** A commit and no branch, as after checking out a tag. */
    class Detached internal constructor(/** The commit. */ val id: ObjectId) : Head {
        override fun toString(): String = "detached at $id"
    }
}
