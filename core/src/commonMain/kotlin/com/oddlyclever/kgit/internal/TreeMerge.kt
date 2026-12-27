package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.ConflictStyle
import com.oddlyclever.kgit.DiffAlgorithm
import com.oddlyclever.kgit.DirectoryRenames
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.MergeDriver
import com.oddlyclever.kgit.MergeDriverInput
import com.oddlyclever.kgit.MergeFavor
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.damaged

/** A file in a tree: its mode and its contents' id. */
internal typealias TreeFile = Pair<FileMode, ObjectId>

/**
 * How a merge treats what both sides changed, from git's strategy options and `.gitattributes`: which side a conflict
 * takes, how lines compare, which algorithm finds the changed lines, whether and how alike renames are found, how each
 * side is renormalised, and which merge driver a path names. The defaults are git's own.
 */
internal class ContentSettings(
    val favor: MergeFavor? = null,
    val normalize: ((ByteArray) -> ByteArray)? = null,
    val algorithm: DiffAlgorithm = DiffAlgorithm.Histogram,
    val renames: Boolean = true,
    /** Out of [Similarity.WHOLE]. */
    val renameScore: Int = Similarity.RENAME,
    /** Each side's contents as the repository would store them now, for `renormalize`; null when not asked for. */
    val renormalize: (suspend (path: String, bytes: ByteArray) -> ByteArray)? = null,
    /** The attributes of a path that decide how it merges: `merge` and `conflict-marker-size`. */
    val attributes: (suspend (path: String) -> Map<String, String>)? = null,
    /** The application's merge drivers, by the name `merge=<name>` gives. */
    val drivers: Map<String, MergeDriver> = emptyMap(),
    /** `merge.default`, the driver for a path that names none. */
    val defaultDriver: String? = null,
    /** The drivers the configuration defines, `merge.<name>.driver`, each with its `recursive` driver if it names one. */
    val configuredDrivers: Map<String, String?> = emptyMap(),
)

/**
 * The files of two trees that each changed a common ancestor's, combined as git's default merge strategy combines
 * them: a file one side changed takes that side's version; a file both changed is merged line by line; a file renamed
 * on one side, found by the same measure as differences find renames, is merged with what the other side did to it
 * under its old name; and what cannot be combined is a conflict, recorded at the stages git records it at.
 *
 * A directory one side renamed takes with it what the other side added in it, or renamed into it, as git's
 * `merge.directoryRenames` has it, which [directoryRenames] says.
 *
 * [depth] is 0 for the merge a person asked for. Above that, the merge is of common ancestors into the one ancestor a
 * merge with several of them starts from, and a conflict is kept in the result as text with markers, or as the
 * ancestor's version, since there is nobody to resolve it.
 */
internal class TreeMerge(
    private val objects: ObjectDatabase,
    private val style: ConflictStyle,
    private val oursLabel: String,
    private val baseLabel: String?,
    private val theirsLabel: String,
    private val depth: Int = 0,
    private val directoryRenames: DirectoryRenames = DirectoryRenames.Conflict,
    private val settings: ContentSettings = ContentSettings(),
) {
    /** What the merge made. */
    class Outcome {
        /** Each file merged cleanly, by path. */
        val clean = HashMap<String, TreeFile>()

        /** Each path left in conflict: its common ancestor's, our and their version, each null where there is none. */
        val stages = HashMap<String, Array<TreeFile?>>()

        /** What the working tree holds at a path in conflict: text with markers, or one side's version. */
        val shown = HashMap<String, TreeFile>()

        /** git's one-line account of each conflict, in the order met. */
        val notes = ArrayList<String>()

        /** Paths a conflict was found at, with the kind of each. */
        val kinds = HashMap<String, String>()

        /** Whether the merge stops for a conflict that no path records, such as a directory renamed to several. */
        var unclean = false
    }

    /** A path one side added, or renamed to, that a directory the other side renamed took with it. */
    private class Moved(val original: String, val byOurs: Boolean)

    /** Where a renamed path came from, and each side's version of it. */
    private class Source(val from: String, val base: TreeFile, val ours: TreeFile, val theirs: TreeFile)

    /**
     * The directories one side renamed: each with the directory most of its files went to, and those whose files went
     * to several with none taking the most.
     */
    private class DirectoryMoves(val moves: Map<String, String>, val splits: Set<String>)

    suspend fun merge(base: Map<String, TreeFile>, oursGiven: Map<String, TreeFile>, theirsGiven: Map<String, TreeFile>): Outcome {
        val out = Outcome()
        inUse.clear()
        inUse += oursGiven.keys
        inUse += theirsGiven.keys
        var ours = oursGiven
        var theirs = theirsGiven
        var oursRenamed = renames(base, ours)
        var theirsRenamed = renames(base, theirs)
        val moved = HashMap<String, Moved>()
        if (directoryRenames != DirectoryRenames.Ignore) {
            val byOurs = directoryMoves(base, ours, oursRenamed)
            val byTheirs = directoryMoves(base, theirs, theirsRenamed)
            // A directory both sides renamed, or split, is left to the renames of its files.
            val both = (byOurs.moves.keys + byOurs.splits).intersect(byTheirs.moves.keys + byTheirs.splits)
            val oursDirs = DirectoryMoves(byOurs.moves - both, byOurs.splits - both)
            val theirsDirs = DirectoryMoves(byTheirs.moves - both, byTheirs.splits - both)
            val splitNoted = HashSet<String>()
            fun remap(side: Map<String, TreeFile>, renamed: Map<String, String>, dirs: DirectoryMoves, sideIsOurs: Boolean): Pair<Map<String, TreeFile>, Map<String, String>> {
                if (dirs.moves.isEmpty() && dirs.splits.isEmpty()) return side to renamed
                val result = HashMap<String, TreeFile>(side.size)
                val newNames = HashMap<String, String>()
                for ((path, file) in side) {
                    if (path in base) {
                        result[path] = file
                        continue
                    }
                    var target: String? = null
                    var dir = path.substringBeforeLast('/', "")
                    while (dir.isNotEmpty()) {
                        if (dir in dirs.splits) {
                            if (splitNoted.add(dir)) {
                                out.notes += "CONFLICT (directory rename split): Unclear where to rename $dir to; it was renamed to multiple other directories, with no destination getting a majority of the files."
                                out.unclean = true
                            }
                            break
                        }
                        val to = dirs.moves[dir]
                        if (to != null) {
                            target = to + path.substring(dir.length)
                            break
                        }
                        dir = dir.substringBeforeLast('/', "")
                    }
                    // A path this side has already, or one in base, stays where it is.
                    if (target == null || target in side || target in base || target in result) {
                        result[path] = file
                        continue
                    }
                    result[target] = file
                    newNames[path] = target
                    moved[target] = Moved(path, sideIsOurs)
                }
                return result to renamed.mapValues { (_, to) -> newNames[to] ?: to }
            }
            // What ours added goes where their directory renames take it, and the other way round.
            remap(ours, oursRenamed, theirsDirs, sideIsOurs = true).let { (files, renamed) -> ours = files; oursRenamed = renamed }
            remap(theirs, theirsRenamed, oursDirs, sideIsOurs = false).let { (files, renamed) -> theirs = files; theirsRenamed = renamed }
        }
        val sources = HashMap<String, Source>()
        val handled = HashSet<String>()
        for (path in base.keys.sorted()) {
            val b = base.getValue(path)
            val oPath = if (path in ours) path else oursRenamed[path]
            val tPath = if (path in theirs) path else theirsRenamed[path]
            oPath?.let(handled::add)
            tPath?.let(handled::add)
            val o = oPath?.let(ours::get)
            val t = tPath?.let(theirs::get)
            when {
                o == null && t == null -> {}
                o == null -> if (tPath == path && t == b) {
                    // Removed by us and untouched by them.
                } else {
                    removedAndChanged(out, tPath!!, b, null, t, path, removedBy = oursLabel, changedBy = theirsLabel)
                }
                t == null -> if (oPath == path && o == b) {
                    // Removed by them and untouched by us.
                } else {
                    removedAndChanged(out, oPath, b, o, null, path, removedBy = theirsLabel, changedBy = oursLabel)
                }
                oPath != path && tPath != path && oPath != tPath -> {
                    // Renamed to two different names.
                    if (depth > 0) {
                        out.clean[oPath] = o
                    } else {
                        out.stages[path] = arrayOf(b, null, null)
                        out.stages[oPath] = arrayOf(null, o, null)
                        out.stages[tPath] = arrayOf(null, null, t)
                        out.shown[oPath] = o
                        out.shown[tPath] = t
                        out.notes += "CONFLICT (rename/rename): $path renamed to $oPath in $oursLabel and to $tPath in $theirsLabel."
                        out.kinds[path] = "rename/rename"
                    }
                }
                else -> {
                    val target = if (oPath != path) oPath else tPath
                    if (target in moved) sources[target] = Source(path, b, o, t)
                    file(out, target, b, o, t, add = false, Triple(path, originalOf(moved, oPath, true), originalOf(moved, tPath, false)))
                }
            }
        }
        for (path in (ours.keys + theirs.keys).sorted()) {
            if (path in handled || path in base) continue
            handled += path
            val o = ours[path]
            val t = theirs[path]
            when {
                o == null -> out.clean[path] = t!!
                t == null -> out.clean[path] = o
                else -> file(out, path, null, o, t, add = true, Triple(path, originalOf(moved, path, true), originalOf(moved, path, false)))
            }
        }
        if (moved.isNotEmpty()) placeMoved(out, moved, sources)
        filesInTheWay(out, ours, theirs, base)
        return out
    }

    /** Every path either side has, so that a name set aside for a file is one neither uses. */
    private val inUse = HashSet<String>()

    /**
     * The name git gives [path] when it is set aside for [label]'s version, as git names it: `path~label`, with each `/`
     * in the label written `_`, so the label is one name in [path]'s directory and never leads anywhere else; and `_0`,
     * `_1` and so on after it while that name is in use.
     */
    private fun asideName(out: Outcome, path: String, label: String): String {
        val flat = label.map { if (it == '/' || it == '\u0000') '_' else it }.joinToString("")
        val start = "$path~$flat"
        var name = start
        var n = 0
        while (name in inUse || name in out.clean || name in out.stages) name = "${start}_${n++}"
        TreeNames.objectionToPath(name.encodeToByteArray())?.let { damaged("A file set aside would be named $it") }
        inUse += name
        return name
    }

    /**
     * A file the merge keeps where it keeps a directory too, one side's file where the other put files under the same
     * name: the file is set aside, as git sets it aside, to `path~label` for the side it came from, recorded there as
     * that side's, so the directory keeps the name. In the merge of common ancestors it is simply kept there.
     */
    private fun filesInTheWay(out: Outcome, ours: Map<String, TreeFile>, theirs: Map<String, TreeFile>, base: Map<String, TreeFile>) {
        val kept = (out.clean.keys + out.shown.keys).sorted()
        val directories = HashSet<String>()
        for (path in kept + out.stages.keys) {
            var dir = path.substringBeforeLast('/', "")
            while (dir.isNotEmpty() && directories.add(dir)) dir = dir.substringBeforeLast('/', "")
        }
        for (path in kept.filter { it in directories }) {
            val file = out.clean[path] ?: out.shown.getValue(path)
            val byOurs = ours[path] == file || theirs[path] != file
            val label = if (byOurs) oursLabel else theirsLabel
            val name = asideName(out, path, label)
            val stages = out.stages.remove(path)
            out.clean.remove(path)
            out.shown.remove(path)
            out.kinds.remove(path)
            if (depth > 0) {
                out.clean[name] = file
                continue
            }
            out.stages[name] = stages ?: if (byOurs) arrayOf(base[path], file, null) else arrayOf(base[path], null, file)
            out.shown[name] = file
            out.kinds[name] = "file/directory"
            out.notes += "CONFLICT (file/directory): directory in the way of $path from $label; moving it to $name instead."
        }
    }

    /**
     * What a directory rename moved: as git's `conflict` setting has it, each such path is a conflict at its new place,
     * for the person to confirm, holding only the side that put it there unless the other side changed it too; as
     * `true` has it, and in the merge of common ancestors, it is simply there.
     */
    private fun placeMoved(out: Outcome, moved: Map<String, Moved>, sources: Map<String, Source>) {
        for (target in moved.keys.sorted()) {
            val info = moved.getValue(target)
            val side = if (info.byOurs) oursLabel else theirsLabel
            val other = if (info.byOurs) theirsLabel else oursLabel
            val source = sources[target]
            // A file renamed into the directory that the other side changed under its old name is said to be renamed.
            val renamed = source != null && (if (info.byOurs) source.theirs else source.ours) != source.base
            val conflict = directoryRenames == DirectoryRenames.Conflict && depth == 0
            if (!conflict) {
                if (depth == 0) {
                    out.notes += if (renamed) "Path updated: ${source!!.from} renamed to ${info.original} in $side, inside a directory that was renamed in $other; moving it to $target."
                    else "Path updated: ${info.original} added in $side inside a directory that was renamed in $other; moving it to $target."
                }
                continue
            }
            out.notes += if (renamed) "CONFLICT (file location): ${source!!.from} renamed to ${info.original} in $side, inside a directory that was renamed in $other, suggesting it should perhaps be moved to $target."
            else "CONFLICT (file location): ${info.original} added in $side inside a directory that was renamed in $other, suggesting it should perhaps be moved to $target."
            if (target in out.stages) continue
            val merged = out.clean.remove(target) ?: continue
            out.stages[target] = when {
                renamed -> arrayOf(source!!.base, source.ours, source.theirs)
                info.byOurs -> arrayOf(null, merged, null)
                else -> arrayOf(null, null, merged)
            }
            out.shown[target] = merged
            out.kinds[target] = "file location"
        }
    }

    private suspend fun removedAndChanged(
        out: Outcome, path: String, base: TreeFile, ours: TreeFile?, theirs: TreeFile?, from: String, removedBy: String, changedBy: String,
    ) {
        val kept = ours ?: theirs!!
        if (depth > 0) {
            out.clean[path] = base
            return
        }
        // Changed only by renormalising, and removed on the other side: removed, as git's `renormalize` has it.
        val renormalize = settings.renormalize
        if (renormalize != null && path == from && base.first == kept.first && kind(base.first) == KIND_FILE &&
            renormalize(path, bytes(base.second)).contentEquals(renormalize(path, bytes(kept.second)))
        ) {
            return
        }
        out.stages[path] = arrayOf(base, ours, theirs)
        out.shown[path] = kept
        if (path != from) {
            out.notes += "CONFLICT (rename/delete): $from renamed to $path in $changedBy, but deleted in $removedBy."
            out.kinds[path] = "rename/delete"
        } else {
            out.notes += "CONFLICT (modify/delete): $path deleted in $removedBy and modified in $changedBy.  Version $changedBy of $path left in tree."
            out.kinds[path] = "modify/delete"
        }
    }

    /** Where [path] was on its side before a directory rename moved it. */
    private fun originalOf(moved: Map<String, Moved>, path: String, ours: Boolean): String =
        moved[path]?.takeIf { it.byOurs == ours }?.original ?: path

    /**
     * One file both sides have, [base] being its ancestor's version or null when both added it. [paths] are where the
     * base, ours and theirs were: where ours and theirs differ, as for a file renamed, git names each in its marker.
     */
    private suspend fun file(out: Outcome, path: String, base: TreeFile?, ours: TreeFile, theirs: TreeFile, add: Boolean, paths: Triple<String, String, String>) {
        when {
            ours == theirs -> { out.clean[path] = ours; return }
            base == ours -> { out.clean[path] = theirs; return }
            base == theirs -> { out.clean[path] = ours; return }
        }
        val oKind = kind(ours.first)
        val tKind = kind(theirs.first)
        if (oKind != tKind) {
            distinctTypes(out, path, base, ours, theirs)
            return
        }
        val mode = when {
            ours.first == theirs.first -> ours.first
            base?.first == ours.first -> theirs.first
            base?.first == theirs.first -> ours.first
            else -> null
        }
        val what = if (add) "add/add" else "content"
        if (oKind != KIND_FILE) {
            // Two different links, or two different commits of a submodule: nothing to combine. Between common
            // ancestors, git keeps their own ancestor's, or ours where they had none.
            if (depth > 0) {
                out.clean[path] = base ?: ours
                return
            }
            // A link takes the side the `ours` or `theirs` option favours, as git's does; a submodule does not.
            if (oKind == KIND_LINK && settings.favor != null) {
                out.clean[path] = if (settings.favor == MergeFavor.Ours) ours else theirs
                return
            }
            conflicted(out, path, base, ours, theirs, ours, what, "CONFLICT ($what): Merge conflict in $path")
            return
        }
        if (ours.second == theirs.second) {
            // The same contents: with the mode one side changed, that side's; with modes changed differently, a
            // conflict, or between common ancestors, ours, as git keeps it.
            if (mode != null) {
                out.clean[path] = mode to ours.second
                return
            }
            if (depth > 0) {
                out.clean[path] = ours
                return
            }
            conflicted(out, path, base, ours, theirs, ours, "mode", "CONFLICT (mode): $path had different modes on each side")
            return
        }
        var baseBytes = base?.let { bytes(it.second) } ?: ByteArray(0)
        var oursBytes = bytes(ours.second)
        var theirsBytes = bytes(theirs.second)
        settings.renormalize?.let { renormalize ->
            baseBytes = renormalize(path, baseBytes)
            oursBytes = renormalize(path, oursBytes)
            theirsBytes = renormalize(path, theirsBytes)
        }
        val (basePath, oursPath, theirsPath) = paths
        val named = oursPath != theirsPath
        val oursName = if (named) "$oursLabel:$oursPath" else oursLabel
        val baseName = if (named) baseLabel?.let { "$it:$basePath" } else baseLabel
        val theirsName = if (named) "$theirsLabel:$theirsPath" else theirsLabel
        val attributes = settings.attributes?.invoke(path).orEmpty()
        val markerSize = (attributes["conflict-marker-size"]?.toIntOrNull()?.takeIf { it > 0 } ?: TextMerge.DEFAULT_MARKER_SIZE) + 2 * depth
        val driver = driverFor(attributes)
        if (driver is Driver.Application) {
            val result = driver.function.merge(MergeDriverInput(path, baseBytes, oursBytes, theirsBytes, markerSize, baseName.orEmpty(), oursName, theirsName))
            val id = objects.insert(ObjectKind.Blob, result.contents)
            val chosenMode = mode ?: ours.first
            if (!result.conflicted && mode != null || depth > 0) {
                out.clean[path] = chosenMode to id
                return
            }
            conflicted(out, path, base, ours, theirs, chosenMode to id, if (!result.conflicted) "mode" else what, "CONFLICT ($what): Merge conflict in $path")
            return
        }
        if (driver is Driver.Missing && depth == 0) {
            out.notes += "kgit merged $path as text: the merge driver ${driver.name} is a program, which kgit does not run, and no function was given for it."
        }
        if (driver == Driver.Binary || binary(baseBytes) || binary(oursBytes) || binary(theirsBytes)) {
            if (depth > 0) {
                out.clean[path] = base ?: ours
                return
            }
            // Binary files are not combined: the `ours` and `theirs` options take a side, as git's do.
            when (if (driver == Driver.Union) null else settings.favor) {
                MergeFavor.Ours -> { out.clean[path] = (mode ?: ours.first) to ours.second; return }
                MergeFavor.Theirs -> { out.clean[path] = (mode ?: ours.first) to theirs.second; return }
                null -> {}
            }
            conflicted(out, path, base, ours, theirs, ours, what, "CONFLICT ($what): Merge conflict in $path")
            return
        }
        val favor = when {
            driver == Driver.Union -> TextMerge.FAVOR_UNION
            depth > 0 -> TextMerge.FAVOR_NONE
            settings.favor == MergeFavor.Ours -> TextMerge.FAVOR_OURS
            settings.favor == MergeFavor.Theirs -> TextMerge.FAVOR_THEIRS
            else -> TextMerge.FAVOR_NONE
        }
        val merged = TextMerge(baseBytes, oursBytes, theirsBytes, settings.algorithm, style, favor, settings.normalize)
        val text = merged.text(oursName, baseName, theirsName, markerSize)
        val id = objects.insert(ObjectKind.Blob, text)
        val chosenMode = mode ?: ours.first
        if (merged.clean && mode != null) {
            out.clean[path] = chosenMode to id
            return
        }
        if (depth > 0) {
            out.clean[path] = chosenMode to id
            return
        }
        conflicted(out, path, base, ours, theirs, chosenMode to id, if (merged.clean) "mode" else what, "CONFLICT ($what): Merge conflict in $path")
    }

    /** The merge driver `.gitattributes` names for a file, as git chooses it. */
    private sealed interface Driver {
        data object Text : Driver
        data object Binary : Driver
        data object Union : Driver
        class Application(val function: MergeDriver) : Driver
        /** A program the configuration names, which kgit does not run and the application gave no function for. */
        class Missing(val name: String) : Driver
    }

    private fun driverFor(attributes: Map<String, String>): Driver {
        val name = when (val value = attributes["merge"]) {
            Attributes.SET -> return Driver.Text
            Attributes.UNSET -> return Driver.Binary
            null -> settings.defaultDriver ?: return Driver.Text
            else -> value
        }
        // Between common ancestors, a driver's `recursive` one stands in for it, as git has it.
        val chosen = if (depth > 0) settings.configuredDrivers[name] ?: name else name
        settings.drivers[chosen]?.let { return Driver.Application(it) }
        if (chosen in settings.configuredDrivers) return Driver.Missing(chosen)
        return when (chosen) {
            "binary" -> Driver.Binary
            "union" -> Driver.Union
            else -> Driver.Text
        }
    }

    /**
     * A file on one side where the other has a link or a submodule: the plain file moves aside to `path~label`, with
     * its ancestor's version where that was a plain file too, so each can be recorded, as git records them.
     */
    private fun distinctTypes(out: Outcome, path: String, base: TreeFile?, ours: TreeFile, theirs: TreeFile) {
        if (depth > 0) {
            out.clean[path] = base ?: ours
            return
        }
        val oursPlain = kind(ours.first) == KIND_FILE
        val moved = asideName(out, path, if (oursPlain) oursLabel else theirsLabel)
        val movedBase = base?.takeIf { kind(it.first) == KIND_FILE && (oursPlain || kind(theirs.first) == KIND_FILE) }
        val stayingBase = base?.takeIf { it !== movedBase }
        if (oursPlain) {
            out.stages[moved] = arrayOf(movedBase, ours, null)
            out.stages[path] = arrayOf(stayingBase, null, theirs)
            out.shown[moved] = ours
            out.shown[path] = theirs
        } else {
            out.stages[moved] = arrayOf(movedBase, null, theirs)
            out.stages[path] = arrayOf(stayingBase, ours, null)
            out.shown[moved] = theirs
            out.shown[path] = ours
        }
        out.notes += "CONFLICT (distinct types): $path had different types on each side; renamed one of them so each can be recorded somewhere."
        out.kinds[path] = "distinct types"
        out.kinds[moved] = "distinct types"
    }

    private fun conflicted(out: Outcome, path: String, base: TreeFile?, ours: TreeFile, theirs: TreeFile, shown: TreeFile, kind: String, note: String) {
        out.stages[path] = arrayOf(base, ours, theirs)
        out.shown[path] = shown
        out.notes += note
        out.kinds[path] = kind
    }

    /**
     * The directories [side] renamed, judged as git judges them from the files it renamed: a directory of [base] that
     * [side] no longer has at all, whose files went to other directories, is renamed to the one most of them went to,
     * and a renamed directory's parents with it, as far as the two paths end the same way. Where no one directory took
     * the most, it was split, and is renamed to none.
     */
    private fun directoryMoves(base: Map<String, TreeFile>, side: Map<String, TreeFile>, renamed: Map<String, String>): DirectoryMoves {
        if (renamed.isEmpty()) return DirectoryMoves(emptyMap(), emptySet())
        fun directories(paths: Collection<String>): Set<String> = buildSet {
            for (path in paths) {
                var dir = path.substringBeforeLast('/', "")
                while (dir.isNotEmpty() && add(dir)) dir = dir.substringBeforeLast('/', "")
            }
        }
        val gone = directories(base.keys) - directories(side.keys)
        val counts = HashMap<String, HashMap<String, Int>>()
        for ((from, to) in renamed) {
            var old = from.substringBeforeLast('/', "")
            var new = to.substringBeforeLast('/', "")
            while (old.isNotEmpty() && new.isNotEmpty() && old != new) {
                if (old in gone) counts.getOrPut(old) { HashMap() }.let { it[new] = (it[new] ?: 0) + 1 }
                val oldLast = old.substringAfterLast('/')
                if (oldLast != new.substringAfterLast('/')) break
                old = old.substringBeforeLast('/', "")
                new = new.substringBeforeLast('/', "")
            }
        }
        val moves = HashMap<String, String>()
        val splits = HashSet<String>()
        for ((dir, to) in counts) {
            val most = to.values.max()
            val best = to.filterValues { it == most }.keys
            if (best.size == 1) moves[dir] = best.single() else splits += dir
        }
        return DirectoryMoves(moves, splits)
    }

    /** Each file of [base] that [side] removed, by the file [side] added that it was renamed to. */
    private suspend fun renames(base: Map<String, TreeFile>, side: Map<String, TreeFile>): Map<String, String> {
        if (!settings.renames) return emptyMap()
        val removed = base.keys.filter { it !in side && kind(base.getValue(it).first) != KIND_SUBMODULE }.toMutableList()
        val added = side.keys.filter { it !in base && kind(side.getValue(it).first) != KIND_SUBMODULE }.toMutableList()
        if (removed.isEmpty() || added.isEmpty()) return emptyMap()
        val found = HashMap<String, String>()
        // The same contents first, a file of the same name preferred.
        for (to in added.sorted()) {
            val same = removed.filter { base.getValue(it).second == side.getValue(to).second && kind(base.getValue(it).first) == kind(side.getValue(to).first) }
            val from = same.firstOrNull { it.substringAfterLast('/') == to.substringAfterLast('/') } ?: same.minOrNull() ?: continue
            found[from] = to
            removed -= from
            added -= to
        }
        if (removed.isEmpty() || added.isEmpty() || removed.size.toLong() * added.size > RENAME_LIMIT * RENAME_LIMIT) return found
        val pieces = HashMap<ObjectId, Pair<Int, Map<Similarity.Piece, Int>>>()
        suspend fun piecesOf(id: ObjectId) = pieces.getOrPut(id) {
            val bytes = bytes(id)
            bytes.size to Similarity.pieces(bytes, !binary(bytes))
        }
        val candidates = ArrayList<Triple<Int, String, String>>()
        for (to in added) {
            val t = side.getValue(to)
            if (t.first == FileMode.SymbolicLink) continue
            val (toSize, toPieces) = piecesOf(t.second)
            for (from in removed) {
                val f = base.getValue(from)
                if (f.first == FileMode.SymbolicLink) continue
                val (fromSize, fromPieces) = piecesOf(f.second)
                val score = Similarity.score(fromSize, toSize, { fromPieces }, { toPieces }, settings.renameScore)
                if (score >= settings.renameScore) candidates += Triple(score, from, to)
            }
        }
        candidates.sortWith(compareByDescending<Triple<Int, String, String>> { it.first }.thenBy { it.third }.thenBy { it.second })
        val usedTo = HashSet<String>()
        for ((_, from, to) in candidates) {
            if (from in found || to in usedTo) continue
            found[from] = to
            usedTo += to
        }
        return found
    }

    private suspend fun bytes(id: ObjectId): ByteArray = (objects.read(id) as? Blob)?.bytes ?: damaged("$id is not a file's contents")

    companion object {
        private const val KIND_FILE = 0
        private const val KIND_LINK = 1
        private const val KIND_SUBMODULE = 2

        /** git's default `merge.renameLimit`. */
        private const val RENAME_LIMIT = 7000L

        /** How much of a file git reads to decide whether it is binary. */
        private const val FIRST_FEW_BYTES = 8000

        fun kind(mode: FileMode): Int = when (mode) {
            FileMode.File, FileMode.Executable -> KIND_FILE
            FileMode.SymbolicLink -> KIND_LINK
            else -> KIND_SUBMODULE
        }

        fun binary(bytes: ByteArray): Boolean = (0 until minOf(bytes.size, FIRST_FEW_BYTES)).any { bytes[it] == 0.toByte() }
    }
}
