package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Headers
import com.oddlyclever.kgit.internal.TreeNames
import com.oddlyclever.kgit.internal.indexOf
import kotlin.time.Instant

/**
 * One object of a repository: a [Commit], [Tree], [Blob] or [Tag].
 *
 * An object never changes, so one read once is right for as long as it is kept.
 */
sealed class GitObject {
    /** The object's name, which is the hash of its contents. */
    abstract val id: ObjectId

    /** Objects with the same id are the same object. */
    final override fun equals(other: Any?): Boolean = other is GitObject && id == other.id

    final override fun hashCode(): Int = id.hashCode()
}

/** The four kinds of object git has. */
enum class ObjectKind(internal val text: String, internal val packType: Int) {
    Commit("commit", 1),
    Tree("tree", 2),
    Blob("blob", 3),
    Tag("tag", 4);

    internal companion object {
        fun ofText(text: String): ObjectKind? = entries.firstOrNull { it.text == text }
        fun ofPackType(type: Int): ObjectKind? = entries.firstOrNull { it.packType == type }
    }
}

/** A file's contents, and nothing about it: its name and mode are in the [Tree] that holds it. */
class Blob internal constructor(override val id: ObjectId, /** The contents. Yours to keep or change. */ val bytes: ByteArray) : GitObject() {
    /** The contents read as UTF-8, with a replacement character where they are not. */
    fun text(): String = bytes.decodeToString()

    override fun toString(): String = "Blob($id, ${bytes.size} bytes)"
}

/**
 * A commit: the files as they were, where they came from, and who said so.
 */
class Commit internal constructor(
    override val id: ObjectId,
    /** The [Tree] of its files. */
    val tree: ObjectId,
    /** The commits it follows, in git's order: none for a first commit, and the branch merged into first for a merge. */
    val parents: List<ObjectId>,
    /** Who wrote the change, and when. */
    val author: Person,
    /** Who made the commit, and when: not the author's when it was rebased or applied for them. */
    val committer: Person,
    /** The whole message, as it was written. */
    val message: String,
    /**
     * The encoding the commit was written in, as its `encoding` header names it, or null for UTF-8. Its message and names
     * are decoded from it, as `git log` shows them; see [encodingKnown].
     */
    val encoding: String? = null,
    /**
     * Whether this platform could decode [encoding]: the JVM's charsets, the browser's `TextDecoder`, iconv on Apple's
     * systems and Linux, and the common Windows code pages. Where it could not, or the bytes are not valid in it, the
     * text is read as UTF-8, with replacement characters for what is not, as git shows bytes it cannot convert.
     */
    val encodingKnown: Boolean = true,
) : GitObject() {
    /** The message's first paragraph on one line, as `git log --oneline` shows it. */
    val subject: String
        get() = message.lineSequence().map(String::trimEnd).dropWhile(String::isEmpty).takeWhile(String::isNotEmpty).joinToString(" ")

    override fun toString(): String = "Commit($id)"

    internal companion object {
        fun read(id: ObjectId, contents: ByteArray): Commit {
            val headers = Headers(contents)
            val tree = headers.id("tree") ?: damaged("Commit $id names no tree")
            val parents = buildList { while (true) add(headers.id("parent") ?: break) }
            val rest = headers.rest()
            if (rest.text("parent") != null) damaged("Commit $id has a parent that cannot be read")
            return Commit(
                id, tree, parents,
                author = Person.read(rest.text("author")),
                committer = Person.read(rest.text("committer")),
                message = rest.message,
                encoding = rest.encoding,
                encodingKnown = rest.encodingKnown,
            )
        }
    }
}

/** An annotated tag: a name given to an object, with a message and who gave it. A tag without those is only a [Reference]. */
class Tag internal constructor(
    override val id: ObjectId,
    /** The object it names, usually a commit. */
    val target: ObjectId,
    /** What [target] is. */
    val targetKind: ObjectKind,
    /** The tag's name as it was when it was made, such as `v1.0`. The reference that leads here may have another. */
    val name: String,
    /** Who made it and when, or null for one of the few early tags that do not say. */
    val tagger: Person?,
    /** The whole message, with a signature at its end if the tag is signed. */
    val message: String,
    /** The encoding the tag was written in, or null for UTF-8, as [Commit.encoding] says of a commit. */
    val encoding: String? = null,
    /** Whether this platform could decode [encoding], as [Commit.encodingKnown] says of a commit. */
    val encodingKnown: Boolean = true,
) : GitObject() {
    override fun toString(): String = "Tag($name, $id)"

    internal companion object {
        fun read(id: ObjectId, contents: ByteArray): Tag {
            val headers = Headers(contents)
            val target = headers.id("object") ?: damaged("Tag $id names no object")
            val rest = headers.rest()
            return Tag(
                id, target,
                targetKind = rest.text("type")?.let(ObjectKind::ofText) ?: damaged("Tag $id does not say what it names"),
                name = rest.text("tag") ?: damaged("Tag $id has no name"),
                tagger = rest.text("tagger")?.let(Person::read),
                message = rest.message,
                encoding = rest.encoding,
                encodingKnown = rest.encodingKnown,
            )
        }
    }
}

/**
 * A person and a moment, as a commit or a tag records them. git checks neither, so both are whatever the one who made it
 * had set, and prove nothing.
 */
class Person(
    /** The name. Empty when the commit has none. */
    val name: String,
    /** The email address. Empty when the commit has none. */
    val email: String,
    /** When, to the second. The start of 1970 when the commit does not say in a way git understands. */
    val at: Instant,
    /** How far that person's clock was ahead of UTC, in minutes: -300 for `-0500`. */
    val utcOffsetMinutes: Int = 0,
) {
    /** As git writes it in a commit or a tag: `Name <email> 1700000000 +0100`. A name or email git could not read back is refused. */
    internal fun line(): String {
        require(name.none { it == '<' || it == '>' || it == '\n' } && email.none { it == '<' || it == '>' || it == '\n' }) {
            "A name or an email git records holds no <, > or newline"
        }
        val sign = if (utcOffsetMinutes < 0) '-' else '+'
        val minutes = kotlin.math.abs(utcOffsetMinutes)
        return "$name <$email> ${at.epochSeconds} $sign${(minutes / 60).toString().padStart(2, '0')}${(minutes % 60).toString().padStart(2, '0')}"
    }

    override fun equals(other: Any?): Boolean =
        other is Person && name == other.name && email == other.email && at == other.at && utcOffsetMinutes == other.utcOffsetMinutes

    override fun hashCode(): Int = name.hashCode() * 31 + at.hashCode()

    /** `Name <email>`. */
    override fun toString(): String = "$name <$email>"

    internal companion object {
        /** Old repositories hold lines that are not quite right, which git reads as far as it can; so does this. */
        fun read(line: String?): Person {
            if (line == null) return Person("", "", Instant.fromEpochSeconds(0), 0)
            val open = line.indexOf('<')
            val close = line.indexOf('>', startIndex = maxOf(open, 0))
            if (open < 0 || close < 0) return Person(line.trim(), "", Instant.fromEpochSeconds(0), 0)
            // After the last '>', since an address may hold one by mistake.
            val rest = line.substring(line.lastIndexOf('>') + 1).trim().split(' ')
            val seconds = rest[0].toLongOrNull() ?: 0
            val zone = rest.getOrNull(1)?.toIntOrNull()?.takeIf { it in -9999..9999 } ?: 0
            return Person(
                name = line.substring(0, open).trim(),
                email = line.substring(open + 1, close),
                at = Instant.fromEpochSeconds(seconds),
                utcOffsetMinutes = zone / 100 * 60 + zone % 100,
            )
        }
    }
}

/** A directory as it was in a commit: its entries, in git's order. */
class Tree internal constructor(override val id: ObjectId, /** What is in it. */ val entries: List<TreeEntry>) : GitObject() {
    /** The entry named [name], or null. */
    fun entry(name: String): TreeEntry? = name.encodeToByteArray().let { wanted -> entries.firstOrNull { it.nameBytes.contentEquals(wanted) } }

    override fun toString(): String = "Tree($id, ${entries.size} entries)"

    internal companion object {
        fun read(id: ObjectId, contents: ByteArray): Tree {
            val entries = ArrayList<TreeEntry>()
            var at = 0
            while (at < contents.size) {
                val space = contents.indexOf(' ', at)
                val end = if (space < 0) -1 else contents.indexOf('\u0000', space + 1)
                if (end < 0 || end + ObjectId.SIZE >= contents.size) damaged("Tree $id is cut short")
                val mode = FileMode.read(contents, at, space) ?: damaged("Tree $id has an entry with a mode that cannot be")
                val name = contents.copyOfRange(space + 1, end)
                TreeNames.objectionTo(name)?.let { damaged("Tree $id has an entry named $it") }
                entries += TreeEntry(name, mode, ObjectId.fromBytes(contents, end + 1))
                at = end + 1 + ObjectId.SIZE
            }
            return Tree(id, entries)
        }
    }
}

/**
 * One name in a [Tree].
 *
 * A name that could lead out of the directory it is in, or into `.git`, never gets this far: reading its tree fails with
 * [GitFailure.Damaged]. A name is not otherwise checked, so one may be no name for a file on some system.
 */
class TreeEntry internal constructor(
    internal val nameBytes: ByteArray,
    /** What kind of thing it names. */
    val mode: FileMode,
    /** The [Blob] or [Tree] of its contents, or for a [FileMode.Submodule] a commit of another repository. */
    val id: ObjectId,
) {
    /** The name, one part of a path. git keeps bytes and not text; any that are not UTF-8 are replacement characters here. */
    val name: String by lazy { nameBytes.decodeToString() }

    override fun equals(other: Any?): Boolean =
        other is TreeEntry && mode == other.mode && id == other.id && nameBytes.contentEquals(other.nameBytes)

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "TreeEntry($mode, $name, $id)"
}

/** What a [TreeEntry] names. These are all git records: it keeps no owner, no date and no other permission. */
enum class FileMode {
    /** An ordinary file. */
    File,

    /** A file that can be run. */
    Executable,

    /** A symbolic link. Its [Blob] is the path it leads to, which may be anywhere; kgit never follows it. */
    SymbolicLink,

    /** A directory, whose id is a [Tree]. */
    Directory,

    /** Another repository at this path, whose id is a commit there and not an object here. */
    Submodule;

    internal companion object {
        /** The mode written in octal from [from] until [to], as git reads it: by its kind, and whether the owner may run it. */
        fun read(bytes: ByteArray, from: Int, to: Int): FileMode? {
            if (to == from || to - from > 7) return null
            var mode = 0
            for (i in from until to) {
                val digit = bytes[i] - '0'.code
                if (digit !in 0..7) return null
                mode = mode * 8 + digit
            }
            return when (mode shr 12) {
                0b1000 -> if (mode and 0b001_000_000 != 0) Executable else File
                0b1010 -> SymbolicLink
                0b0100 -> Directory
                0b1110 -> Submodule
                else -> null
            }
        }
    }
}
