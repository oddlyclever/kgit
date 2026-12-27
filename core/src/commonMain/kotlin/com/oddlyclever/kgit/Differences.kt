package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Attributes
import com.oddlyclever.kgit.internal.FunctionLines
import com.oddlyclever.kgit.internal.LineDiff
import com.oddlyclever.kgit.internal.PosixRegex
import com.oddlyclever.kgit.internal.Similarity
import com.oddlyclever.kgit.internal.WordDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What changed between two commits, a commit and the index, or the index and the working tree: which files, and for
 * text which lines, as `git diff` finds them. See [Repository.differences].
 *
 * ```kotlin
 * val changed = repository.differences.between(parent, commit)
 * for (file in changed) {
 *     println("${file.kind} ${file.newPath ?: file.oldPath}")
 *     repository.differences.lines(file).hunks.forEach { hunk -> hunk.lines.forEach { println(it) } }
 * }
 * val patch = repository.differences.patch(repository.differences.unstaged())   // what git diff prints
 * ```
 *
 * The result is data to draw in an application's own design. Renames are found as git finds them by default: the same
 * contents first, then contents at least half the same. Copies are found when asked, or where `diff.renames` is `copies`,
 * as git's `-C` and `-C -C` find them: see [CopyDetection]. Text is compared line by line with
 * a [DiffAlgorithm], the one asked for or else the repository's `diff.algorithm`, and slid with git's indent heuristic,
 * so the hunks are the ones `git diff` shows with that algorithm in nearly every file. Where they differ, the same
 * change is placed differently: a moved line taken from the other end, or, on a large file that changed throughout,
 * git's and kgit's shortcuts settling on different edits of about the same length.
 */
class Differences internal constructor(
    private val storage: GitStorage,
    private val workTree: String?,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val index: Index,
) {
    /**
     * The files that differ from [old] to [new], each a commit or a tree; [old] null for none, as for a first commit.
     *
     * @param paths only files at or below these paths; every file when empty.
     * @param renames whether to look for renames.
     * @param copies where to look for copies; null for the repository's `diff.renames`, which looks among the files that
     *   changed when it is `copies`, and nowhere otherwise.
     * @param similarity how much of a file must be the same, in percent, for a rename or a copy that is not exact, as
     *   git's `-M<n>` and `-C<n>`; 50 by default, as git's.
     */
    suspend fun between(
        old: ObjectId?,
        new: ObjectId,
        paths: List<String> = emptyList(),
        renames: Boolean = true,
        copies: CopyDetection? = null,
        similarity: Int = DEFAULT_SIMILARITY,
    ): List<FileDifference> =
        withContext(Dispatchers.Default) {
            compare(old?.let { tree(it) }.orEmpty(), tree(new), paths, renames, copies, similarity)
        }

    /**
     * What is staged: `HEAD` against the index, as `git diff --cached`. A path with a conflict is left out. The
     * parameters are those of [between].
     */
    suspend fun staged(
        paths: List<String> = emptyList(),
        renames: Boolean = true,
        copies: CopyDetection? = null,
        similarity: Int = DEFAULT_SIMILARITY,
    ): List<FileDifference> = withContext(Dispatchers.Default) {
        val entries = index.read().entries.filter { it.stage == 0 && !it.intentToAdd }
        val head = index.headFiles().mapValues { (_, file) -> Side(file.first, file.second) { stored(file.first, file.second) } }
        compare(head, entries.associate { it.pathText to Side(it.fileMode, it.id) { stored(it.fileMode, it.id) } }, paths, renames, copies, similarity)
    }

    /**
     * What is changed and not staged: the index against the working tree, as `git diff`. Files git does not track are
     * left out, and so is a path with a conflict. A file whose size or times changed and whose contents did not is not
     * a difference. A submodule differs when another commit is checked out in it, or what it tracks has changes of its
     * own, which [FileDifference.dirty] says and a patch shows as `-dirty`; untracked files in it alone are no
     * difference, as git shows none. The parameters are those of [between].
     */
    suspend fun unstaged(
        paths: List<String> = emptyList(),
        renames: Boolean = true,
        copies: CopyDetection? = null,
        similarity: Int = DEFAULT_SIMILARITY,
    ): List<FileDifference> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to compare")
        val rules = index.rules(tree, StatusOptions())
        val stamp = storage.stat(location(tree, ".git/index"))?.modified ?: 0
        val before = HashMap<String, Side>()
        val after = HashMap<String, Side>()
        for (entry in index.read().entries) {
            if (entry.stage != 0 || entry.skipWorktree || entry.assumeValid) continue
            val path = entry.pathText
            if (paths.isNotEmpty() && paths.none { within(path, it) }) continue
            if (!entry.intentToAdd) before[path] = Side(entry.fileMode, entry.id) { stored(entry.fileMode, entry.id) }
            if (!entry.intentToAdd && entry.fileMode != FileMode.Submodule && rules.statClean(path, entry, stamp)) {
                after[path] = before.getValue(path)
                continue
            }
            if (entry.fileMode == FileMode.Submodule) {
                // The commit checked out in it, with `-dirty` where what it tracks changed, as git shows it.
                val inside = index.submoduleChanges(tree, path, entry.id)
                after[path] = if (inside != null && (inside.newCommits || inside.modifiedContent)) {
                    val shown = "Subproject commit ${inside.checkedOut}${if (inside.modifiedContent) "-dirty" else ""}\n".encodeToByteArray()
                    Side(FileMode.Submodule, inside.checkedOut, inside.modifiedContent) { shown }
                } else {
                    before.getValue(path)
                }
                continue
            }
            val (mode, contents) = rules.current(path, entry) ?: continue
            after[path] = Side(mode, objects.idOf(ObjectKind.Blob, contents)) { contents }
        }
        compare(before, after, emptyList(), renames, copies, similarity)
    }

    /**
     * The lines that changed in [difference], in hunks with [context] lines around each change, as `git diff` shows them.
     * A file that is binary, as git judges it, or larger than [largest] bytes on either side, has no hunks.
     *
     * A file whose `.gitattributes` names a `diff=<driver>` is compared as git compares it with that driver: its
     * `diff.<driver>.binary`, and the lines its `xfuncname` or `funcname`, or git's built-in patterns for the driver's
     * name, find for each hunk's [Hunk.function]. Where git would run the driver's `textconv` or `command` as a program,
     * kgit runs none: the [TextConverter] [drivers] has for that name converts each side, and with none the file is
     * compared as without the driver, which [LineDifference.missingDriver] says.
     *
     * @param algorithm how to find the changed lines; null for the repository's `diff.algorithm`, and [DiffAlgorithm.Myers]
     *   when it sets none or one kgit does not know.
     */
    suspend fun lines(
        difference: FileDifference,
        context: Int = 3,
        largest: Long = limits.maxObjectBytes.toLong(),
        algorithm: DiffAlgorithm? = null,
        drivers: DiffDrivers = DiffDrivers(),
    ): LineDifference =
        withContext(Dispatchers.Default) {
            require(context >= 0) { "Context is a number of lines: $context" }
            val path = difference.newPath ?: difference.oldPath!!
            val driver = driverFor(path, drivers)
            var old = difference.old?.contents?.invoke() ?: ByteArray(0)
            var new = difference.new?.contents?.invoke() ?: ByteArray(0)
            if (old.size > largest || new.size > largest) return@withContext LineDifference(binary = false, tooLarge = true, hunks = emptyList(), missingDriver = driver.missing)
            if (driver.converter != null) {
                if (difference.old != null) old = driver.converter.convert(difference.oldPath!!, old)
                if (difference.new != null) new = driver.converter.convert(path, new)
            } else if (driver.binary ?: binary(old, new)) {
                return@withContext LineDifference(binary = true, tooLarge = false, hunks = emptyList(), missingDriver = driver.missing)
            }
            LineDifference(false, false, hunks(LineDiff(old, new, algorithm ?: configuredAlgorithm()), context, driver.functions), driver.missing)
        }

    /**
     * The words that changed in [difference], hunk by hunk, as `git diff --word-diff=porcelain` tells them: each run of
     * changed lines cut into words, by [regex] or else at white space, and the words compared. Between the changes is
     * the new side's text, so a change in white space alone shows none. The hunks are those of [lines], with the same
     * parameters.
     *
     * @param regex what a word is, as git's `--word-diff-regex`: null for the `diff.<driver>.wordRegex` of the file's
     *   driver, then the repository's `diff.wordRegex`, and with neither, anything between white space. A POSIX
     *   extended expression, as git takes it.
     */
    suspend fun words(
        difference: FileDifference,
        context: Int = 3,
        largest: Long = limits.maxObjectBytes.toLong(),
        algorithm: DiffAlgorithm? = null,
        regex: String? = null,
        drivers: DiffDrivers = DiffDrivers(),
    ): WordDifference = withContext(Dispatchers.Default) {
        val lines = lines(difference, context, largest, algorithm, drivers)
        val path = difference.newPath ?: difference.oldPath!!
        val config = index.currentConfig()
        val spec = regex ?: driverName(path)?.let { config["diff.$it.wordregex"] } ?: config["diff.wordregex"]
        val words = spec?.let { Regex(PosixRegex.translate(it)) }
        val hunks = lines.hunks.map { hunk ->
            val parts = ArrayList<WordPart>()
            var i = 0
            val all = hunk.lines
            while (i < all.size) {
                val line = all[i]
                // Every line ends with a line break here, the last of a file without a newline too, and a line in both
                // files is told whole, empty or not, as git tells them.
                if (line.kind == LineKind.Context) {
                    parts += WordPart(WordKind.Context, line.text)
                    parts += WordPart(WordKind.LineBreak, "")
                    i++
                    continue
                }
                val removed = StringBuilder()
                val added = StringBuilder()
                while (i < all.size && all[i].kind != LineKind.Context) {
                    val target = if (all[i].kind == LineKind.Removed) removed else added
                    target.append(all[i].text).append('\n')
                    i++
                }
                parts += WordDiff.parts(removed.toString(), added.toString(), words)
                // A run whose new side ends mid-line, as one only removed does, still ends its line.
                if (parts.lastOrNull()?.kind != WordKind.LineBreak) parts += WordPart(WordKind.LineBreak, "")
            }
            WordHunk(hunk.oldStart, hunk.oldCount, hunk.newStart, hunk.newCount, hunk.function, parts)
        }
        WordDifference(lines.binary, lines.tooLarge, hunks, lines.missingDriver)
    }

    /** What the file's `diff=<driver>` in `.gitattributes` asks for, as kgit can give it. */
    private class Driver(val functions: FunctionLines?, val binary: Boolean?, val converter: TextConverter?, val missing: String?)

    /** The name of the driver `.gitattributes` gives [path] with `diff=<name>`; null for none, or `diff` set or unset alone. */
    private suspend fun driverName(path: String): String? {
        val tree = workTree ?: return null
        return Attributes(storage, tree, commonDirectory, limits, false).of(path)["diff"]?.takeIf { it != Attributes.SET && it != Attributes.UNSET }
    }

    private suspend fun driverFor(path: String, drivers: DiffDrivers): Driver {
        val tree = workTree ?: return Driver(null, null, null, null)
        val attribute = Attributes(storage, tree, commonDirectory, limits, false).of(path)["diff"]
        when (attribute) {
            null -> return Driver(null, null, null, null)
            Attributes.SET -> return Driver(null, false, null, null)
            Attributes.UNSET -> return Driver(null, true, null, null)
        }
        val name = attribute!!
        val config = index.currentConfig()
        val functions = config["diff.$name.xfuncname"]?.let { FunctionLines.of(it) }
            ?: config["diff.$name.funcname"]?.let { FunctionLines.of(it, basic = true) }
            ?: FunctionLines.builtIn(name)
        val converter = drivers.textconv[name]
        val runs = config["diff.$name.textconv"] != null || config["diff.$name.command"] != null
        return Driver(functions, config.boolean("diff.$name.binary"), converter, if (converter == null && runs) name else null)
    }

    /** The algorithm the repository's `diff.algorithm` names, as git reads it; Myers for none or one not known. */
    private suspend fun configuredAlgorithm(): DiffAlgorithm = when (index.currentConfig()["diff.algorithm"]?.lowercase()) {
        "minimal" -> DiffAlgorithm.Minimal
        "histogram" -> DiffAlgorithm.Histogram
        "patience" -> DiffAlgorithm.Patience
        else -> DiffAlgorithm.Myers
    }

    /**
     * [differences] as a patch in git's format, which `git apply` takes: a header for each file, its mode and rename
     * lines, and its hunks; a binary file named and not given. Ids in its `index` lines are as long as git makes them:
     * `core.abbrev` when set, and otherwise a length that grows with the repository, at least 7, longer where another
     * object's id begins the same way.
     *
     * @param algorithm how to find the changed lines, as for [lines].
     */
    suspend fun patch(
        differences: List<FileDifference>,
        context: Int = 3,
        algorithm: DiffAlgorithm? = null,
        drivers: DiffDrivers = DiffDrivers(),
    ): String = withContext(Dispatchers.Default) {
        val chosen = algorithm ?: configuredAlgorithm()
        buildString {
            for (difference in differences) {
                // git writes a change of kind as the file removed and then the new one added.
                if (difference.kind == DifferenceKind.TypeChanged) {
                    file(FileDifference(DifferenceKind.Removed, difference.oldPath, null, difference.old, null, 0), context, chosen, drivers)
                    file(FileDifference(DifferenceKind.Added, null, difference.newPath, null, difference.new, 0), context, chosen, drivers)
                } else {
                    file(difference, context, chosen, drivers)
                }
            }
        }
    }

    private suspend fun StringBuilder.file(d: FileDifference, context: Int, algorithm: DiffAlgorithm, drivers: DiffDrivers) {
        val oldPath = d.oldPath ?: d.newPath!!
        val newPath = d.newPath ?: d.oldPath!!
        append("diff --git ${quote("a/$oldPath")} ${quote("b/$newPath")}\n")
        val oldMode = d.old?.mode
        val newMode = d.new?.mode
        when (d.kind) {
            DifferenceKind.Added -> append("new file mode ${octal(newMode!!)}\n")
            DifferenceKind.Removed -> append("deleted file mode ${octal(oldMode!!)}\n")
            else -> if (oldMode != newMode) append("old mode ${octal(oldMode!!)}\nnew mode ${octal(newMode!!)}\n")
        }
        if (d.kind == DifferenceKind.Renamed || d.kind == DifferenceKind.Copied) {
            val word = if (d.kind == DifferenceKind.Renamed) "rename" else "copy"
            append("similarity index ${d.similarity}%\n")
            append("$word from ${quote(oldPath)}\n")
            append("$word to ${quote(newPath)}\n")
        }
        val oldId = d.old?.id
        val newId = d.new?.id
        if (oldId != newId) {
            append("index ${abbreviate(oldId)}..${abbreviate(newId)}")
            if (oldMode != null && oldMode == newMode) append(" ${octal(oldMode)}")
            append('\n')
        }
        if (oldId == newId && !d.dirty) return
        val result = lines(d, context, Long.MAX_VALUE, algorithm, drivers)
        val from = if (d.old == null) "/dev/null" else quote("a/$oldPath")
        val to = if (d.new == null) "/dev/null" else quote("b/$newPath")
        if (result.binary) {
            append("Binary files $from and $to differ\n")
            return
        }
        if (result.hunks.isEmpty()) return
        append("--- $from\n+++ $to\n")
        for (hunk in result.hunks) {
            append(hunk.header).append('\n')
            for (line in hunk.lines) {
                append(
                    when (line.kind) {
                        LineKind.Context -> ' '
                        LineKind.Removed -> '-'
                        LineKind.Added -> '+'
                    },
                )
                append(line.text).append('\n')
                if (!line.endsWithNewline) append("\\ No newline at end of file\n")
            }
        }
    }

    private suspend fun abbreviate(id: ObjectId?): String = objects.abbreviate(id, index.currentConfig()["core.abbrev"])

    private fun octal(mode: FileMode): String = when (mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "040000"
    }

    /** A path as git writes it in a patch: in quotes, with escapes, when it holds what a terminal would not show. */
    private fun quote(path: String): String {
        val bytes = path.encodeToByteArray()
        if (bytes.none { (it.toInt() and 0xff) < 0x20 || it.toInt() == '"'.code || it.toInt() == '\\'.code || (it.toInt() and 0xff) >= 0x7f }) return path
        return buildString {
            append('"')
            for (b in bytes) {
                val c = b.toInt() and 0xff
                when {
                    c == '"'.code -> append("\\\"")
                    c == '\\'.code -> append("\\\\")
                    c == '\t'.code -> append("\\t")
                    c == '\n'.code -> append("\\n")
                    c == 7 -> append("\\a")
                    c == 8 -> append("\\b")
                    c == 11 -> append("\\v")
                    c == 12 -> append("\\f")
                    c == 13 -> append("\\r")
                    c < 0x20 || c >= 0x7f -> append('\\').append(c.toString(8).padStart(3, '0'))
                    else -> append(c.toChar())
                }
            }
            append('"')
        }
    }

    /** Whether git takes [old] or [new] for binary by its contents: a NUL in its first few thousand bytes. */
    private fun binary(old: ByteArray, new: ByteArray): Boolean {
        fun hasNul(bytes: ByteArray) = (0 until minOf(bytes.size, FIRST_FEW_BYTES)).any { bytes[it] == 0.toByte() }
        return hasNul(old) || hasNul(new)
    }

    private fun hunks(diff: LineDiff, context: Int, functions: FunctionLines?): List<Hunk> {
        val changes = diff.changes()
        val hunks = ArrayList<Hunk>()
        var i = 0
        while (i < changes.size) {
            var last = i
            while (last + 1 < changes.size && changes[last + 1].start1 - (changes[last].start1 + changes[last].count1) <= 2 * context) last++
            val first = changes[i]
            val end = changes[last]
            val s1 = maxOf(first.start1 - context, 0)
            val s2 = first.start2 - (first.start1 - s1)
            val after = minOf(context, diff.lines1.size - (end.start1 + end.count1), diff.lines2.size - (end.start2 + end.count2))
            val e1 = end.start1 + end.count1 + after
            val e2 = end.start2 + end.count2 + after
            val lines = ArrayList<DiffLine>()
            var a = s1
            var b = s2
            for (c in changes.subList(i, last + 1)) {
                while (a < c.start1) {
                    lines += DiffLine.of(LineKind.Context, diff.lines1[a])
                    a++
                    b++
                }
                repeat(c.count1) { lines += DiffLine.of(LineKind.Removed, diff.lines1[a++]) }
                repeat(c.count2) { lines += DiffLine.of(LineKind.Added, diff.lines2[b++]) }
            }
            while (a < e1) {
                lines += DiffLine.of(LineKind.Context, diff.lines1[a])
                a++
            }
            hunks += Hunk(
                oldStart = if (e1 == s1) s1 else s1 + 1, oldCount = e1 - s1,
                newStart = if (e2 == s2) s2 else s2 + 1, newCount = e2 - s2,
                function = function(diff.lines1, s1, functions), lines = lines,
            )
            i = last + 1
        }
        return hunks
    }

    /**
     * The line git shows after a hunk's header: the last before it that [functions] finds, or, with none, that begins
     * with a letter, `_` or `$`.
     */
    private fun function(lines: List<ByteArray>, start: Int, functions: FunctionLines?): String? {
        if (functions != null) {
            for (i in start - 1 downTo 0) functions.shown(lines[i].decodeToString())?.let { return it }
            return null
        }
        for (i in start - 1 downTo 0) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val c = line[0].toInt() and 0xff
            if (c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c == '_'.code || c == '$'.code) {
                var length = minOf(line.size, 80)
                while (length > 0 && (line[length - 1].toInt() and 0xff).let { it == ' '.code || it in 9..13 }) length--
                return line.decodeToString(0, length)
            }
        }
        return null
    }

    private class Side(val mode: FileMode, val id: ObjectId, val dirty: Boolean = false, val contents: suspend () -> ByteArray)

    private suspend fun stored(mode: FileMode, id: ObjectId): ByteArray =
        if (mode == FileMode.Submodule) "Subproject commit $id\n".encodeToByteArray() else (objects.read(id) as? Blob)?.bytes ?: damaged("$id is not a file's contents")

    private suspend fun tree(id: ObjectId): Map<String, Side> {
        val files = HashMap<String, Side>()
        suspend fun walk(tree: Tree, prefix: String) {
            for (entry in tree.entries) {
                if (entry.mode == FileMode.Directory) walk(objects.tree(entry.id), "$prefix${entry.name}/")
                else files["$prefix${entry.name}"] = Side(entry.mode, entry.id) { stored(entry.mode, entry.id) }
            }
        }
        walk(objects.tree(id), "")
        return files
    }

    private fun within(path: String, wanted: String): Boolean {
        val w = wanted.trim('/')
        return w.isEmpty() || path == w || path.startsWith("$w/")
    }

    private fun kindOf(mode: FileMode): Int = when (mode) {
        FileMode.File, FileMode.Executable -> 0
        FileMode.SymbolicLink -> 1
        else -> 2
    }

    private suspend fun compare(
        old: Map<String, Side>,
        new: Map<String, Side>,
        paths: List<String>,
        renames: Boolean,
        copies: CopyDetection?,
        similarity: Int,
    ): List<FileDifference> {
        require(similarity in 0..100) { "Similarity is a percentage: $similarity" }
        val found = ArrayList<FileDifference>()
        // Files the same on both sides, which `-C -C` takes copies from.
        val unchanged = ArrayList<FileDifference>()
        for (path in (old.keys + new.keys).sorted()) {
            if (paths.isNotEmpty() && paths.none { within(path, it) }) continue
            val a = old[path]
            val b = new[path]
            when {
                a == null -> found += difference(DifferenceKind.Added, null, File(path, b!!), 0)
                b == null -> found += difference(DifferenceKind.Removed, File(path, a), null, 0)
                a.mode == b.mode && a.id == b.id && !b.dirty -> unchanged += difference(DifferenceKind.Modified, File(path, a), File(path, b), 0)
                kindOf(a.mode) != kindOf(b.mode) -> found += difference(DifferenceKind.TypeChanged, File(path, a), File(path, b), 0)
                else -> found += difference(DifferenceKind.Modified, File(path, a), File(path, b), 0)
            }
        }
        val looking = copies ?: configuredCopies()
        return if (renames || looking != CopyDetection.None) withRenames(found, unchanged, looking, similarity * Similarity.WHOLE / 100) else found
    }

    /** Where the repository's `diff.renames` says to look for copies: among changed files for `copies`, nowhere otherwise. */
    private suspend fun configuredCopies(): CopyDetection = when (index.currentConfig()["diff.renames"]?.lowercase()) {
        "copies", "copy" -> CopyDetection.Changed
        else -> CopyDetection.None
    }

    private class File(val path: String, side: Side) {
        val mode = side.mode
        val id = side.id
        val dirty = side.dirty
        val contents = side.contents
    }

    private fun difference(kind: DifferenceKind, old: File?, new: File?, similarity: Int) = FileDifference(
        kind, old?.path, new?.path, old?.let { FileDifference.Side(it.mode, it.id, it.contents) }, new?.let { FileDifference.Side(it.mode, it.id, it.contents, it.dirty) }, similarity,
    )

    /** A file renames and copies may come from: one removed, or with copies one changed or the same on both sides. */
    private class Source(val path: String, val side: FileDifference.Side, val removed: FileDifference?, val unchanged: Boolean) {
        var uses = 0
    }

    /**
     * Pairs files added with files they came from, as git's rename detection does. The same contents first, a source not
     * yet used and of the same name preferred; then contents at least [least] the same, the most alike first, each
     * source used once for a rename and, with copies, any number of times more. A removed file used several times is
     * renamed to the last of them, by path, and copied to the others; one that is still there is only ever copied.
     */
    private suspend fun withRenames(
        found: List<FileDifference>,
        unchanged: List<FileDifference>,
        copies: CopyDetection,
        least: Int,
    ): List<FileDifference> {
        val candidates = buildList {
            for (d in found) when {
                d.kind == DifferenceKind.Removed && d.old!!.mode != FileMode.Submodule -> add(d)
                d.kind == DifferenceKind.Modified && copies != CopyDetection.None && d.old!!.mode != FileMode.Submodule -> add(d)
            }
            if (copies == CopyDetection.All) addAll(unchanged.filter { it.old!!.mode != FileMode.Submodule })
        }.sortedBy { it.oldPath }
        val same = unchanged.toSet()
        var sources = candidates.map { Source(it.oldPath!!, it.old!!, it.takeIf { d -> d.kind == DifferenceKind.Removed }, it in same) }
        val added = found.filter { it.kind == DifferenceKind.Added && it.new!!.mode != FileMode.Submodule }
        if (sources.isEmpty() || added.isEmpty()) return found
        val pairs = HashMap<FileDifference, Pair<Source, Int>>()
        // The same contents first: an unused source, then one of the same name, preferred.
        for (to in added) {
            var best: Source? = null
            var bestScore = -1
            for (from in sources) {
                if (from.side.id != to.new!!.id || kindOf(from.side.mode) != kindOf(to.new.mode)) continue
                if (from.uses > 0 && copies == CopyDetection.None) continue
                val score = (if (from.uses == 0) 1 else 0) + (if (from.path.substringAfterLast('/') == to.newPath!!.substringAfterLast('/')) 1 else 0)
                if (score > bestScore) {
                    best = from
                    bestScore = score
                }
            }
            if (best != null) {
                pairs[to] = best to Similarity.WHOLE
                best.uses++
            }
        }
        // Then contents at least [least] the same, the most alike first; past git's limit, unchanged files are not
        // looked through, and then none are.
        val left = added.filter { it !in pairs }
        if (copies == CopyDetection.All && sources.size.toLong() * left.size > RENAME_LIMIT * RENAME_LIMIT) {
            sources = sources.filter { !it.unchanged }
        }
        if (left.isNotEmpty() && sources.size.toLong() * left.size <= RENAME_LIMIT * RENAME_LIMIT) {
            val texts = HashMap<Any, Pair<Int, Map<Similarity.Piece, Int>>>()
            suspend fun piecesOf(key: Any, side: FileDifference.Side): Pair<Int, Map<Similarity.Piece, Int>> = texts.getOrPut(key) {
                val bytes = side.contents()
                val text = (0 until minOf(bytes.size, FIRST_FEW_BYTES)).none { bytes[it] == 0.toByte() }
                bytes.size to Similarity.pieces(bytes, text)
            }
            val scored = ArrayList<Triple<Int, Source, FileDifference>>()
            for (to in left) {
                if (to.new!!.mode == FileMode.SymbolicLink) continue
                val (toSize, toPieces) = piecesOf(to, to.new)
                for (from in sources) {
                    if (from.side.mode == FileMode.SymbolicLink) continue
                    val (fromSize, fromPieces) = piecesOf(from, from.side)
                    val score = Similarity.score(fromSize, toSize, { fromPieces }, { toPieces }, least)
                    if (score >= least) scored += Triple(score, from, to)
                }
            }
            scored.sortWith(compareByDescending<Triple<Int, Source, FileDifference>> { it.first }.thenBy { it.third.newPath }.thenBy { it.second.path })
            // Renames, each source once; then, with copies, the rest from any source.
            for (copying in listOf(false, true)) {
                if (copying && copies == CopyDetection.None) break
                for ((score, from, to) in scored) {
                    if (to in pairs || (!copying && from.uses > 0)) continue
                    pairs[to] = from to score
                    from.uses++
                }
            }
        }
        val result = ArrayList<FileDifference>()
        val gone = pairs.values.mapNotNull { it.first.removed }.toSet()
        for (d in found) {
            if (d in gone) continue
            val pair = pairs[d]
            if (pair == null) {
                result += d
                continue
            }
            val (from, score) = pair
            val renamed = from.removed != null && --from.uses == 0
            val kind = if (renamed) DifferenceKind.Renamed else DifferenceKind.Copied
            result += FileDifference(kind, from.path, d.newPath, from.side, d.new, score * 100 / Similarity.WHOLE)
        }
        return result
    }


    private companion object {
        /** How much of a file git reads to decide whether it is binary. */
        const val FIRST_FEW_BYTES = 8000

        /** git's default `diff.renameLimit`: more files than this on each side, and only identical contents are renames. */
        const val RENAME_LIMIT = 1000L

        /** How much of a file must be the same for a rename or copy that is not exact, as git's default. */
        const val DEFAULT_SIMILARITY = 50
    }
}

/** A file that differs; see [Differences]. */
class FileDifference internal constructor(
    val kind: DifferenceKind,
    /** Where it was, or null when it is [DifferenceKind.Added]; for [DifferenceKind.Copied], the file it was copied from. */
    val oldPath: String?,
    /** Where it is, or null when it is [DifferenceKind.Removed]. */
    val newPath: String?,
    internal val old: Side?,
    internal val new: Side?,
    /**
     * For [DifferenceKind.Renamed] and [DifferenceKind.Copied], how much of it is the same, in percent; 100 for the same
     * contents. 0 otherwise.
     */
    val similarity: Int,
) {
    internal class Side(val mode: FileMode, val id: ObjectId, val contents: suspend () -> ByteArray, val dirty: Boolean = false)

    /**
     * For a submodule in the working tree, whether what it tracks has changes of its own besides the commit checked
     * out, which git shows as `-dirty` after the commit, and which make it differ even at the commit recorded.
     */
    val dirty: Boolean get() = new?.dirty == true

    val oldMode: FileMode? get() = old?.mode
    val newMode: FileMode? get() = new?.mode
    val oldId: ObjectId? get() = old?.id

    /** The new side's id; for a file of the working tree, the id it would have if it were staged. */
    val newId: ObjectId? get() = new?.id

    override fun toString(): String = when (kind) {
        DifferenceKind.Renamed -> "R$similarity $oldPath -> $newPath"
        DifferenceKind.Copied -> "C$similarity $oldPath -> $newPath"
        else -> "${kind.name.first()} ${newPath ?: oldPath}"
    }
}

/** How a file differs. */
enum class DifferenceKind {
    Added,
    Modified,
    Removed,

    /** Moved, and perhaps changed: [FileDifference.similarity] says how much is the same. */
    Renamed,

    /**
     * Copied from another file, which is still there or was also renamed, and perhaps changed: [FileDifference.oldPath]
     * is where from, and [FileDifference.similarity] how much is the same. Found only when copies are looked for.
     */
    Copied,

    /** It became something of another kind: a file a symbolic link, or a link a submodule. */
    TypeChanged,
}

/** Where [Differences] looks for the files an added one was copied from, as git's `-C` options choose. */
enum class CopyDetection {
    /** Nowhere: renames only, as git does by default. */
    None,

    /** Among the files changed or removed, as `git diff -C` and `diff.renames = copies`. */
    Changed,

    /** Among every file, the same ones too, as `git diff -C -C` and `--find-copies-harder`: slower on a large tree. */
    All,
}

/**
 * How [Differences] finds the lines that changed in a file. git's `diff.algorithm` names the same choices, and the
 * hunks are the ones `git diff` shows with each in nearly every file.
 */
enum class DiffAlgorithm {
    /**
     * git's default: the shortest edit, by Myers' algorithm, but for two shortcuts. A line that occurs very often on the
     * other side is not matched where most lines around it changed, and when a file changed throughout makes the search
     * costly, an edit near the shortest is taken, in time close to linear. `myers` or `default` in `diff.algorithm`.
     */
    Myers,

    /** Always the shortest edit, however long the search takes: `git diff --minimal`, or `minimal` in `diff.algorithm`. */
    Minimal,

    /**
     * Anchored on the rarest lines the two sides share, which keeps a function or paragraph whole where the shortest
     * edit would match it on braces or blank lines: `git diff --histogram`, the diff git's own merge uses, and
     * `histogram` in `diff.algorithm`.
     */
    Histogram,

    /**
     * Anchored on the lines that occur exactly once on each side, in the order both keep them, which keeps moved blocks
     * of distinct lines whole: `git diff --patience`, and `patience` in `diff.algorithm`. Written for kgit from the
     * algorithm's description.
     */
    Patience,
}

/** The lines that changed in a file; see [Differences.lines]. */
class LineDifference internal constructor(
    /** Whether git takes the file for binary, by a NUL in its first 8000 bytes or by `.gitattributes`: it has no lines. */
    val binary: Boolean,
    /** Whether it was larger than asked to compare: it has no lines. */
    val tooLarge: Boolean,
    val hunks: List<Hunk>,
    /**
     * The `diff=<driver>` git would have run a `textconv` or `command` program for, which no [TextConverter] was given
     * for: the file was compared as it is, as git compares it without the driver. Null otherwise.
     */
    val missingDriver: String? = null,
)

/**
 * What an application supplies for the `diff=<driver>` drivers of `.gitattributes` that git would run as programs, which
 * kgit never does. See [Differences.lines].
 */
class DiffDrivers(
    /** By driver name, what turns a file's bytes into the text to compare, where git runs the driver's `textconv`. */
    val textconv: Map<String, TextConverter> = emptyMap(),
)

/** Turns a file's contents into the text to compare, as a `textconv` program would; see [DiffDrivers]. */
fun interface TextConverter {
    /** The text for the file at [path], whose contents are [bytes]. */
    suspend fun convert(path: String, bytes: ByteArray): ByteArray
}

/** The words that changed in a file; see [Differences.words]. */
class WordDifference internal constructor(
    /** Whether git takes the file for binary: it has no words. */
    val binary: Boolean,
    /** Whether it was larger than asked to compare: it has no words. */
    val tooLarge: Boolean,
    val hunks: List<WordHunk>,
    /** As [LineDifference.missingDriver]. */
    val missingDriver: String? = null,
)

/** A hunk of a [WordDifference]: where it is, as a [Hunk] says, and its text in parts. */
class WordHunk internal constructor(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    /** As [Hunk.function]. */
    val function: String?,
    /** The hunk's text, in order: what is in both, what was removed and added, and where each line ends. */
    val parts: List<WordPart>,
) {
    /** The header as git writes it, as [Hunk.header]. */
    val header: String get() = Hunk(oldStart, oldCount, newStart, newCount, function, emptyList()).header

    /**
     * The hunk as `git diff --word-diff=porcelain` writes it, after its header: a line for each part, ` `, `-` or `+`
     * and its text, and `~` where a line ends.
     */
    val porcelain: String
        get() = buildString {
            for (part in parts) {
                when (part.kind) {
                    WordKind.Context -> append(' ').append(part.text)
                    WordKind.Removed -> append('-').append(part.text)
                    WordKind.Added -> append('+').append(part.text)
                    WordKind.LineBreak -> append('~')
                }
                append('\n')
            }
        }

    override fun toString(): String = header
}

/** A piece of a [WordHunk]'s text. */
class WordPart internal constructor(
    val kind: WordKind,
    /** The text, which never holds a newline; empty for [WordKind.LineBreak]. */
    val text: String,
) {
    override fun toString(): String = "$kind ${text}"
}

/** Whether a [WordPart] is in both files, only the old, only the new, or the end of a line. */
enum class WordKind {
    Context,
    Removed,
    Added,
    LineBreak,
}

/** A run of changes with the lines around them, as a patch shows it. */
class Hunk internal constructor(
    /** The first line of the hunk in the old file, counted from 1; or the line before, when [oldCount] is 0. */
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    /** The line git shows beside the header: the last before the hunk that starts a definition, as git guesses it. */
    val function: String?,
    val lines: List<DiffLine>,
) {
    /** The header as git writes it: `@@ -1,3 +1,4 @@`, with [function] after it. */
    val header: String
        get() = buildString {
            append("@@ -").append(oldStart)
            if (oldCount != 1) append(',').append(oldCount)
            append(" +").append(newStart)
            if (newCount != 1) append(',').append(newCount)
            append(" @@")
            if (function != null) append(' ').append(function)
        }

    override fun toString(): String = header
}

/** One line of a [Hunk]. */
class DiffLine internal constructor(
    val kind: LineKind,
    /** Without its newline. git keeps bytes; any that are not UTF-8 are replacement characters here. */
    val text: String,
    /** False for a last line that has no newline. */
    val endsWithNewline: Boolean,
) {
    override fun toString(): String = when (kind) {
        LineKind.Context -> " "
        LineKind.Removed -> "-"
        LineKind.Added -> "+"
    } + text

    internal companion object {
        fun of(kind: LineKind, line: ByteArray): DiffLine {
            val newline = line.isNotEmpty() && line.last() == '\n'.code.toByte()
            return DiffLine(kind, line.decodeToString(0, if (newline) line.size - 1 else line.size), newline)
        }
    }
}

/** Whether a [DiffLine] is in both files, only the old, or only the new. */
enum class LineKind {
    Context,
    Removed,
    Added,
}
