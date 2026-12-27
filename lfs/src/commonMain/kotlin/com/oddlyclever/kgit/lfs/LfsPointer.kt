package com.oddlyclever.kgit.lfs

/**
 * What git stores in place of a file that Git LFS keeps: which file it stands for, by the SHA-256 and the size of its
 * contents.
 */
class LfsPointer(
    /** The SHA-256 of the file's contents, 64 lower-case hexadecimal digits. */
    val oid: String,
    /** How many bytes the file has. */
    val size: Long,
) {
    init {
        require(oid.length == 64 && oid.all { it in '0'..'9' || it in 'a'..'f' }) { "\"$oid\" is not a SHA-256 in lower-case hexadecimal" }
        require(size >= 0) { "A file has no fewer than 0 bytes: $size" }
    }

    /** The pointer as `git-lfs` writes it, ending in a line feed. */
    val text: String get() = "version https://git-lfs.github.com/spec/v1\noid sha256:$oid\nsize $size\n"

    override fun equals(other: Any?): Boolean = other is LfsPointer && other.oid == oid && other.size == size

    override fun hashCode(): Int = oid.hashCode()

    override fun toString(): String = "LfsPointer($oid, $size bytes)"

    companion object {
        /** A pointer has fewer bytes than this, by LFS's specification. */
        internal const val MAX_BYTES = 1024

        private val versions = setOf(
            "https://git-lfs.github.com/spec/v1",
            // What LFS was called before it was released.
            "https://hawser.github.com/spec/v1",
            "http://git-media.io/v/2",
        )
        private val extension = Regex("ext-[0-9]-[A-Za-z0-9]+ sha256:[0-9a-f]{64}")

        /**
         * The pointer [contents] are, or null when they are none, by the rules `git-lfs` goes by: white space around it
         * and lines ending in CR LF are allowed, and nothing else that its specification does not name.
         */
        fun parse(contents: ByteArray): LfsPointer? = read(contents)?.first

        /** [parse], with whether an extension of LFS changed the file as well, which it takes a program to undo. */
        internal fun read(contents: ByteArray): Pair<LfsPointer, Boolean>? {
            if (contents.isEmpty() || contents.size >= MAX_BYTES) return null
            val lines = contents.decodeToString().trim().split('\n').map { it.removeSuffix("\r") }
            if (lines.size < 3 || !lines[0].startsWith("version ") || lines[0].removePrefix("version ") !in versions) return null
            val extensions = lines.subList(1, lines.size - 2)
            if (!extensions.all(extension::matches)) return null
            val oid = lines[lines.size - 2].takeIf { it.startsWith("oid sha256:") }?.removePrefix("oid sha256:") ?: return null
            if (oid.length != 64 || !oid.all { it in '0'..'9' || it in 'a'..'f' }) return null
            val digits = lines.last().takeIf { it.startsWith("size ") }?.removePrefix("size ") ?: return null
            if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
            return LfsPointer(oid, digits.toLongOrNull() ?: return null) to extensions.isNotEmpty()
        }
    }
}
