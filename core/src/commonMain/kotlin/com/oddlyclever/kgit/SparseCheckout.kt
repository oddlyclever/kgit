package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.ConfigText
import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.SparseRules
import com.oddlyclever.kgit.internal.editConfig
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Checking out only part of the tree, as `git sparse-checkout` does. See [Repository.sparseCheckout].
 *
 * ```kotlin
 * repository.sparseCheckout.set(listOf("docs", "app/src"))      // cone mode: whole directories
 * repository.sparseCheckout.list()                               // [app/src, docs]
 * repository.sparseCheckout.disable()
 * ```
 *
 * In cone mode, the default, the patterns are directories: every file at the top of the tree is kept, every file below a
 * directory named, and the files directly in each directory above one. Otherwise they are patterns as in a `.gitignore`,
 * saying what to keep, `!` leaving out again. A file left out is removed from the working tree and marked skip-worktree
 * in the index, where status, checkout, merge and stash leave it alone, as git does; one with changes stays until they
 * are committed or dropped, and [SparseCheckoutResult.left] names it.
 *
 * The patterns are kept in `info/sparse-checkout`, and the settings in the checkout's own `config.worktree`, with
 * `extensions.worktreeConfig` set, as git keeps them, so git and kgit share one sparse checkout. With
 * `sparseIndex = true` in cone mode, the index itself keeps each directory left out as one entry, as `index.sparse` does.
 */
class SparseCheckout internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val workTree: String?,
    private val limits: GitLimits,
    private val index: Index,
    private val checkout: Checkout,
) {
    /** Whether this checkout is sparse: `core.sparseCheckout` is set. */
    suspend fun isEnabled(): Boolean = index.settings().boolean("core.sparsecheckout") == true

    /** Whether it is in cone mode, its patterns read as directories: `core.sparseCheckoutCone` and a file in cone form. */
    suspend fun isCone(): Boolean = index.sparseRules()?.cone == true

    /**
     * What is kept, as `git sparse-checkout list` says: in cone mode the directories kept whole, otherwise the patterns.
     *
     * @throws GitException [GitFailure.Refused] when the checkout is not sparse, as git refuses.
     */
    suspend fun list(): List<String> = withContext(Dispatchers.Default) {
        if (!isEnabled()) refused("This checkout is not sparse")
        val rules = index.sparseRules() ?: refused("This checkout is not sparse")
        if (rules.cone) rules.directories() else patternLines()
    }

    /**
     * Makes the checkout sparse, keeping what [patterns] say, as `git sparse-checkout set` does: in cone mode
     * directories, from the top of the tree, otherwise patterns. The working tree and the index are brought into line.
     *
     * @param cone whether [patterns] are directories, as `--cone`, the default, or patterns, as `--no-cone`.
     * @param sparseIndex whether the index keeps a directory left out as one entry, as `--sparse-index`; null leaves
     *   `index.sparse` as it is.
     * @return the files left in the working tree despite the patterns, because they have changes.
     * @throws GitException [GitFailure.Refused] for a directory written as a pattern in cone mode, with `*`, `?`, `[`,
     *   `]` or `\` in it or `/` at its start, as git refuses it; [GitFailure.Conflict] while the index has a conflict;
     *   [GitFailure.Unsupported] in a bare repository.
     */
    suspend fun set(patterns: List<String>, cone: Boolean = true, sparseIndex: Boolean? = null): SparseCheckoutResult =
        withContext(Dispatchers.Default) {
            val text = if (cone) SparseRules.coneText(directories(patterns)) else patterns.joinToString("") { "$it\n" }
            change(text, cone, sparseIndex)
        }

    /**
     * Keeps more, as `git sparse-checkout add` does: in cone mode the directories [patterns] added to those kept,
     * otherwise the patterns added after those there.
     *
     * @throws GitException [GitFailure.Refused] when the checkout is not sparse, and the failures of [set].
     */
    suspend fun add(patterns: List<String>): SparseCheckoutResult = withContext(Dispatchers.Default) {
        if (!isEnabled()) refused("There is no sparse checkout to add to")
        val rules = index.sparseRules() ?: refused("There is no sparse checkout to add to")
        if (rules.cone) {
            change(SparseRules.coneText(rules.directories() + directories(patterns)), cone = true, sparseIndex = null)
        } else {
            change(patternLines().joinToString("") { "$it\n" } + patterns.joinToString("") { "$it\n" }, cone = false, sparseIndex = null)
        }
    }

    /**
     * Brings the working tree and the index into line with the patterns again, as `git sparse-checkout reapply` does: a
     * file left before because it had changes goes now, if they are gone.
     */
    suspend fun reapply(): SparseCheckoutResult = withContext(Dispatchers.Default) {
        val rules = index.sparseRules() ?: refused("This checkout is not sparse")
        applying(rules).let { (left, untracked) -> SparseCheckoutResult(left, untracked) }
    }

    /**
     * Checks out everything again and stops being sparse, as `git sparse-checkout disable` does. The patterns stay in
     * `info/sparse-checkout`, as git leaves them; `core.sparseCheckout`, `core.sparseCheckoutCone` and `index.sparse` are
     * set false.
     */
    suspend fun disable(): SparseCheckoutResult = withContext(Dispatchers.Default) {
        if (workTree == null) unsupported("A bare repository has no working tree to make sparse")
        val left = apply(SparseRules.everything)
        configure { text ->
            var edited = ConfigText.setValue(text, "core", "sparseCheckout", "false")
            edited = ConfigText.setValue(edited, "core", "sparseCheckoutCone", "false")
            ConfigText.setValue(edited, "index", "sparse", "false")
        }
        // The index, written whole now that nothing is sparse.
        index.writing.withLock { index.write(index.read()) }
        SparseCheckoutResult(left)
    }

    /** Writes the pattern file and the settings, then brings the working tree in line. */
    private suspend fun change(text: String, cone: Boolean, sparseIndex: Boolean?): SparseCheckoutResult {
        if (workTree == null) unsupported("A bare repository has no working tree to make sparse")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        if (index.read().entries.any { it.stage != 0 }) conflict("The index has conflicts that are not resolved; resolve them before changing the sparse checkout")
        val config = index.settings()
        val rules = SparseRules.read(text, cone, config.boolean("core.ignorecase") ?: false)
        writable.makeDirectory("$gitDirectory/info")
        writable.replace(index.sparseFile, text.encodeToByteArray())
        configure { before ->
            var edited = ConfigText.setValue(before, "core", "sparseCheckout", "true")
            edited = ConfigText.setValue(edited, "core", "sparseCheckoutCone", cone.toString())
            if (sparseIndex != null) edited = ConfigText.setValue(edited, "index", "sparse", sparseIndex.toString())
            edited
        }
        return applying(rules).let { (left, untracked) -> SparseCheckoutResult(left, untracked) }
    }

    /** Sets `extensions.worktreeConfig` in the repository's configuration, then edits the checkout's `config.worktree`. */
    private suspend fun configure(edit: (String) -> String) {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        if (index.settings().boolean("extensions.worktreeconfig") != true) {
            writable.editConfig("$commonDirectory/config", limits) { ConfigText.setValue(it, "extensions", "worktreeConfig", "true") }
        }
        writable.editConfig("$gitDirectory/config.worktree", limits, edit)
    }

    /**
     * Removes the directories outside the cone from the working tree, untracked and ignored files in them included,
     * as `git sparse-checkout clean -f` does, and returns them; with [dryRun], only says which it would remove, as `-n`
     * does. A directory holding a file the index still checks out, one left because it has changes, stays.
     *
     * @throws GitException [GitFailure.Refused] when the checkout is not sparse in cone mode, as git refuses.
     */
    suspend fun clean(dryRun: Boolean = false): List<String> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to make sparse")
        val rules = index.sparseRules()?.takeIf { isEnabled() && it.cone } ?: refused("This checkout is not sparse in cone mode")
        index.writing.withLock {
            val outside = outsideDirectories(tree, rules)
            if (!dryRun) {
                val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
                for (directory in outside) writable.removeAll(location(tree, directory))
            }
            outside
        }
    }

    /** Brings the working tree and the index in line with [rules], under the index's lock; returns the files left. */
    private suspend fun apply(rules: SparseRules): List<String> = applying(rules).first

    /**
     * As [apply], and then in cone mode, as git does: a directory left outside the cone that holds only ignored files is
     * removed, and one that holds other untracked files is left and returned second.
     */
    private suspend fun applying(rules: SparseRules): Pair<List<String>, List<String>> {
        val tree = workTree ?: unsupported("A bare repository has no working tree to make sparse")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        return index.writing.withLock {
            val before = index.read()
            val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
            val rest = before.entries.filter { it.stage != 0 }
            val treeRules = index.rules(tree, StatusOptions())
            val left = checkout.sparsen(writable, treeRules, tree, entries, sparse = rules)
            index.write(IndexFile(before.version, (entries.values + rest).sortedWith(RawEntry.order)))
            val untracked = ArrayList<String>()
            if (rules.cone) {
                for (directory in outsideDirectories(tree, rules)) {
                    if (onlyIgnored(treeRules, tree, directory)) writable.removeAll(location(tree, directory)) else untracked += directory
                }
            }
            left to untracked
        }
    }

    /**
     * The top-most directories in the working tree that lie wholly outside the cone and hold no file the index still
     * checks out, by path from the top.
     */
    private suspend fun outsideDirectories(tree: String, rules: SparseRules): List<String> {
        val checkedOut = index.read().entries.filter { !it.skipWorktree }.map { it.pathText }
        val found = ArrayList<String>()
        suspend fun walk(directory: String, depth: Int) {
            if (depth > MOST_DEPTH) return
            val at = if (directory.isEmpty()) tree else location(tree, directory)
            for (name in storage.list(at).sorted()) {
                if (directory.isEmpty() && name == ".git") continue
                val path = if (directory.isEmpty()) name else "$directory/$name"
                if (storage.kind(location(tree, path)) != StorageKind.Directory) continue
                if (rules.outsideCone(path)) {
                    if (checkedOut.none { it.startsWith("$path/") }) found += path
                } else {
                    walk(path, depth + 1)
                }
            }
        }
        walk("", 0)
        return found
    }

    /** Whether every file below [directory] is ignored. */
    private suspend fun onlyIgnored(rules: TreeRules, tree: String, directory: String, depth: Int = 0): Boolean {
        if (depth > MOST_DEPTH) return false
        for (name in storage.list(location(tree, directory))) {
            val path = "$directory/$name"
            val kind = storage.kind(location(tree, path))
            if (kind == StorageKind.Directory) {
                if (!rules.ignoredPath("$path/x") && !onlyIgnored(rules, tree, path, depth + 1)) return false
            } else if (!rules.ignoredPath(path)) {
                return false
            }
        }
        return true
    }

    private companion object {
        /** How deep a working tree is walked for directories outside the cone. */
        const val MOST_DEPTH = 256
    }

    /** The pattern file's lines, without blank ones and comments. */
    private suspend fun patternLines(): List<String> =
        storage.readWhole(index.sparseFile, limits)?.decodeToString()?.lines()?.map { it.trimEnd('\r') }?.filter { it.isNotBlank() && !it.startsWith('#') }.orEmpty()

    /** [patterns] read as directories for cone mode, refused where one is written as a pattern, as git refuses it. */
    private fun directories(patterns: List<String>): List<String> = patterns.map { pattern ->
        if (pattern.any { it in "*?[]\\" }) refused("Give directories rather than patterns in cone mode: \"${pattern.take(200)}\"")
        if (pattern.startsWith('/')) refused("Give directories rather than patterns in cone mode, with no / at the start: \"${pattern.take(200)}\"")
        val directory = pattern.trimEnd('/')
        if (directory.split('/').any { it == "." || it == ".." || it.isEmpty() }) refused("\"${pattern.take(200)}\" is not a directory in the tree")
        directory
    }
}

/**
 * What [SparseCheckout] did: the files it [left] in the working tree despite the patterns, because they have changes,
 * and in cone mode the directories outside the cone it left because they hold [untracked] files that are not ignored,
 * as git warns of them; [SparseCheckout.clean] removes those. A directory outside the cone holding only ignored files
 * is removed, as git removes it.
 */
class SparseCheckoutResult internal constructor(val left: List<String>, val untracked: List<String> = emptyList()) {
    override fun toString(): String =
        if (left.isEmpty() && untracked.isEmpty()) "SparseCheckoutResult()" else "SparseCheckoutResult(left: ${left.joinToString(", ")}, untracked: ${untracked.joinToString(", ")})"
}
