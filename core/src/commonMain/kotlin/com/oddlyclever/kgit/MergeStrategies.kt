package com.oddlyclever.kgit

/**
 * How a merge combines the branches it is given, as `git merge -s` names it; see [MergeOptions.strategy].
 *
 * Unless a merge names one, it is `pull.twohead`, or else [Ort], for one branch, and `pull.octopus`, or else
 * [Octopus], for several, as git chooses.
 */
enum class MergeStrategy {
    /**
     * git's default: the two sides combined against their best common ancestors, renames followed, text merged line
     * by line, with the [StrategyOptions] git's `ort` takes: `ort`.
     */
    Ort,

    /** [Ort] by the name `recursive`, as git 2.56 takes it: the same merge, its reflog naming `recursive`. */
    Recursive,

    /**
     * The merge commit keeps this branch's files exactly, whatever the others changed, and records them as merged:
     * `ours`. Not the `ours` strategy option, [MergeFavor.Ours], which takes this side only where the two conflict.
     */
    Ours,

    /**
     * [Ort] with the other side's files moved to, or out of, the directory of this branch they best match, as
     * `subtree` guesses it: for merging a project kept in a directory of this one. [StrategyOptions.subtree] names the
     * directory instead of guessing.
     */
    Subtree,

    /**
     * Several branches at once, merged into this one in turn, each without following renames, as `octopus` merges
     * them. Only the last may stop with conflicts to resolve; one before it that conflicts refuses the whole merge with
     * nothing written, as git's "Should not be doing an octopus" does. Two branches at least.
     */
    Octopus,

    /**
     * One branch, merged as `resolve` merges it: what only one side changed is taken, what both changed is merged line
     * by line, and renames are not followed. Needs a common ancestor.
     */
    Resolve;

    /** The name git gives it, as its merge commit's reflog says: `Merge made by the 'ort' strategy.` */
    val gitName: String get() = name.lowercase()

    companion object {
        /**
         * The strategy git calls [name]: `ort`, `recursive`, `ours`, `subtree`, `octopus` or `resolve`.
         *
         * @throws IllegalArgumentException for a name git has no strategy by, as `git merge -s` refuses it.
         */
        fun parse(name: String): MergeStrategy = when (name.trim().lowercase()) {
            "ort" -> Ort
            "recursive" -> Recursive
            "ours" -> Ours
            "subtree" -> Subtree
            "octopus" -> Octopus
            "resolve" -> Resolve
            else -> throw IllegalArgumentException("Could not find merge strategy '$name'")
        }
    }
}

/** Which side a conflicting hunk takes, as the `ours` and `theirs` strategy options choose; see [StrategyOptions.favor]. */
enum class MergeFavor {
    /** This branch's lines, where the two sides conflict: `-X ours`. */
    Ours,

    /** The other branch's lines, where the two sides conflict: `-X theirs`. */
    Theirs,
}

/**
 * The options git's default strategy takes, `git merge -X`; see [MergeOptions.strategyOptions]. Cherry-picks, reverts
 * and rebases take them too. [parse] reads git's own spellings.
 *
 * ```kotlin
 * repository.merges.merge("topic", MergeOptions(strategyOptions = StrategyOptions.parse(listOf("theirs", "ignore-space-change"))))
 * ```
 */
class StrategyOptions(
    /**
     * Which side a conflicting hunk takes, so the text merges without conflict: `ours` or `theirs`. Only conflicting
     * hunks, of text, a link or a binary file; what only one side changed is merged as always.
     */
    val favor: MergeFavor? = null,
    /** Lines that differ only in the amount of whitespace, or whitespace at their end, count as the same: `ignore-space-change`. */
    val ignoreSpaceChange: Boolean = false,
    /** Lines that differ only in whitespace count as the same: `ignore-all-space`. */
    val ignoreAllSpace: Boolean = false,
    /** Lines that differ only in whitespace at their end count as the same: `ignore-space-at-eol`. */
    val ignoreSpaceAtEol: Boolean = false,
    /** Lines that differ only in a carriage return at their end count as the same: `ignore-cr-at-eol`. */
    val ignoreCrAtEol: Boolean = false,
    /**
     * Whether each side is put through the conversion the repository applies when a file is added, line endings by
     * `.gitattributes`, before they are merged, so a change only of line endings merges as none: `renormalize`, or
     * `merge.renormalize` unless given.
     */
    val renormalize: Boolean? = null,
    /** Whether renamed files are followed: `no-renames` turns it off, as `merge.renames` false does. */
    val renames: Boolean = true,
    /** How alike two files must be to count as renamed, in percent, 50 unless given: `find-renames=<n>`. */
    val renameThreshold: Int? = null,
    /**
     * Moves the other side's files into, or out of, this directory before merging, so a project kept in a directory
     * of this one merges with its own history: `subtree=<path>`. An empty path guesses the directory, as
     * [MergeStrategy.Subtree] does. None unless given.
     */
    val subtree: String? = null,
    /** How the changed lines of each side are found: [DiffAlgorithm.Histogram], git's merge's own, unless given: `diff-algorithm=<name>`. */
    val diffAlgorithm: DiffAlgorithm? = null,
) {
    init {
        require(renameThreshold == null || renameThreshold in 0..100) { "A rename threshold is a percentage, from 0 to 100" }
    }

    /** These options as git spells them, in the order [parse] reads them; empty for none. */
    internal fun spellings(): List<String> = buildList {
        favor?.let { add(if (it == MergeFavor.Ours) "ours" else "theirs") }
        if (ignoreSpaceChange) add("ignore-space-change")
        if (ignoreAllSpace) add("ignore-all-space")
        if (ignoreSpaceAtEol) add("ignore-space-at-eol")
        if (ignoreCrAtEol) add("ignore-cr-at-eol")
        renormalize?.let { add(if (it) "renormalize" else "no-renormalize") }
        if (!renames) add("no-renames")
        renameThreshold?.let { add("find-renames=$it%") }
        subtree?.let { add(if (it.isEmpty()) "subtree" else "subtree=$it") }
        diffAlgorithm?.let { add("diff-algorithm=${it.name.lowercase()}") }
    }

    companion object {
        /**
         * The options git spells [options], each as `git merge -X` takes it, without the `-X`: `ours`, `theirs`,
         * `ignore-space-change`, `ignore-all-space`, `ignore-space-at-eol`, `ignore-cr-at-eol`, `renormalize`,
         * `no-renormalize`, `no-renames`, `find-renames[=<n>]`, `rename-threshold=<n>`, `subtree[=<path>]` and
         * `diff-algorithm=<name>`. A later option overrides an earlier one, as git's do.
         *
         * @throws IllegalArgumentException for one git does not know, as git refuses it.
         */
        fun parse(options: List<String>): StrategyOptions {
            var favor: MergeFavor? = null
            var space = false
            var all = false
            var eol = false
            var cr = false
            var renormalize: Boolean? = null
            var renames = true
            var threshold: Int? = null
            var subtree: String? = null
            var algorithm: DiffAlgorithm? = null
            for (option in options) {
                val name = option.substringBefore('=')
                val value = if ('=' in option) option.substringAfter('=') else null
                when {
                    option == "ours" -> favor = MergeFavor.Ours
                    option == "theirs" -> favor = MergeFavor.Theirs
                    option == "ignore-space-change" -> space = true
                    option == "ignore-all-space" -> all = true
                    option == "ignore-space-at-eol" -> eol = true
                    option == "ignore-cr-at-eol" -> cr = true
                    option == "renormalize" -> renormalize = true
                    option == "no-renormalize" -> renormalize = false
                    option == "no-renames" -> renames = false
                    option == "find-renames" -> { renames = true; threshold = null }
                    name == "find-renames" || name == "rename-threshold" -> {
                        renames = true
                        threshold = percent(value!!) ?: throw IllegalArgumentException("Unknown option for merge-recursive: -X$option")
                    }
                    option == "subtree" -> subtree = ""
                    name == "subtree" -> subtree = value
                    name == "diff-algorithm" -> algorithm = when (value?.lowercase()) {
                        "myers", "default" -> DiffAlgorithm.Myers
                        "minimal" -> DiffAlgorithm.Minimal
                        "histogram", "patience" -> DiffAlgorithm.Histogram
                        else -> throw IllegalArgumentException("Unknown option for merge-recursive: -X$option")
                    }
                    else -> throw IllegalArgumentException("Unknown option for merge-recursive: -X$option")
                }
            }
            return StrategyOptions(favor, space, all, eol, cr, renormalize, renames, threshold, subtree, algorithm)
        }

        /** A rename score as git reads one: `50`, `50%`, or a fraction such as `0.5`. */
        private fun percent(text: String): Int? {
            val t = text.trim()
            if (t.endsWith('%')) return t.dropLast(1).toIntOrNull()?.takeIf { it in 0..100 }
            if (t.startsWith("0.") || t.startsWith(".")) {
                val digits = t.substringAfter('.')
                if (digits.isEmpty() || !digits.all(Char::isDigit)) return null
                return (digits.padEnd(2, '0').take(2)).toInt()
            }
            // git reads a bare number as a fraction of the next power of ten: 5 is 50%, 50 is 50%, 500 is 50%.
            if (t.isEmpty() || !t.all(Char::isDigit)) return null
            return (t.padEnd(2, '0').take(2)).toInt()
        }
    }
}

/**
 * Merges one file whose `.gitattributes` name a merge driver, `merge=<name>`, in place of the program git would run for
 * `merge.<name>.driver`, which kgit never runs; see [MergeOptions.drivers]. It may suspend for as long as it needs.
 *
 * ```kotlin
 * val keepNewest = MergeDriver { file -> MergeDriverResult(maxOf(file.ours, file.theirs, compareBy { it.size }), conflicted = false) }
 * repository.merges.merge("topic", MergeOptions(drivers = mapOf("newest" to keepNewest)))
 * ```
 */
fun interface MergeDriver {
    /** The merged contents of [file], and whether it still conflicts, as the program's exit status would say. */
    suspend fun merge(file: MergeDriverInput): MergeDriverResult
}

/** What a [MergeDriver] is given: what git would pass the program as `%O`, `%A`, `%B`, `%L`, `%P`, `%S`, `%X` and `%Y`. */
class MergeDriverInput internal constructor(
    /** Where the file is in the repository: `%P`. */
    val path: String,
    /** The common ancestor's version, empty where there was none: `%O`. */
    val base: ByteArray,
    /** This branch's version: `%A`. */
    val ours: ByteArray,
    /** The other branch's version: `%B`. */
    val theirs: ByteArray,
    /** How long conflict markers are to be, `conflict-marker-size`, 7 unless set: `%L`. */
    val markerSize: Int,
    /** The labels git puts on the markers: `%S` for [baseLabel], `%X` for [oursLabel], `%Y` for [theirsLabel]. */
    val baseLabel: String,
    val oursLabel: String,
    val theirsLabel: String,
)

/** What a [MergeDriver] gives back: the file as merged, and whether it still holds a conflict to resolve. */
class MergeDriverResult(val contents: ByteArray, val conflicted: Boolean)
