package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Merge strategies, their options and merge drivers, against git merging the same branches in a copy of the same
 * repository, at the same time and by the same person: the same outcome, index, working tree, merge files, commits and
 * reflogs. Where git labels conflict markers with names of its own temporary files, as its `resolve` and `octopus`
 * strategies do, the labels are left out of the comparison.
 */
class MergeStrategiesByGitTest {
    private val root = Files.createTempDirectory("kgit-strategies").toRealPath().toFile()
    private var clock = 1_700_300_000L
    private var made = 0

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_EDITOR"] = "true"
            environment()["GIT_AUTHOR_NAME"] = "C. Committer"
            environment()["GIT_AUTHOR_EMAIL"] = "committer@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun File.writeBytes(path: String, bytes: ByteArray) = File(this, path).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }

    private fun commit(at: File, message: String) {
        clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    private fun twins(build: (File) -> Unit): Pair<File, File> {
        val n = made++
        val source = File(root, "source$n")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        git(source, "config", "user.name", "C. Committer")
        git(source, "config", "user.email", "committer@example.com")
        build(source)
        clock += 60
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor()
        ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor()
        return ours to theirs
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** A conflict marker's line without the label after it, which git takes from a temporary file's name in some strategies. */
    private fun unlabelled(text: String) = text.lines().joinToString("\n") { line ->
        if (line.length >= 8 && line[7] == ' ' && line.take(7).let { it == "<<<<<<<" || it == ">>>>>>>" || it == "|||||||" }) line.take(7) else line
    }

    private fun tree(at: File, labels: Boolean): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }
        .filter { Files.isSymbolicLink(it.toPath()) || it.isFile }
        .associate { f ->
            val path = f.relativeTo(at).path
            val text = if (Files.isSymbolicLink(f.toPath())) "-> " + Files.readSymbolicLink(f.toPath()) else (if (f.canExecute()) "x " else "") + String(f.readBytes(), Charsets.ISO_8859_1)
            path to if (labels) text else unlabelled(text)
        }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.exists() }?.readText()

    private fun same(ours: File, theirs: File, labels: Boolean = true) {
        assertEquals(tree(theirs, labels), tree(ours, labels), "working tree")
        if (labels) assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index")
        else assertEquals(stagesWithoutWorkingTreeBlobs(theirs), stagesWithoutWorkingTreeBlobs(ours), "index")
        for (name in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "ORIG_HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), name)
        assertEquals(git(theirs, "cat-file", "-p", "HEAD"), git(ours, "cat-file", "-p", "HEAD"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"), "HEAD")
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"), "reflog")
        assertEquals(git(theirs, "status", "--porcelain=v1", "--untracked-files=all"), git(ours, "status", "--porcelain=v1", "--untracked-files=all"), "status")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    private fun stagesWithoutWorkingTreeBlobs(at: File) = git(at, "ls-files", "-s").lines().filter { it.split('\t')[0].split(' ')[2] != "0" }

    /** Both merge [sources]: git with [arguments], kgit with [options]. Returns kgit's result, or its failure. */
    private suspend fun both(ours: File, theirs: File, sources: List<String>, options: MergeOptions, vararg arguments: String, labels: Boolean = true): Result<MergeResult> {
        clock += 60
        val result = runCatching {
            kgit(ours) {
                it.merges.merge(sources, MergeOptions(
                    fastForward = options.fastForward, commit = options.commit, committer = committer, conflictStyle = options.conflictStyle,
                    strategy = options.strategy, strategyOptions = options.strategyOptions, drivers = options.drivers,
                ))
            }
        }
        run(theirs, "merge", "--no-edit", *arguments, *sources.toTypedArray())
        same(ours, theirs, labels)
        return result
    }

    /** A file both sides changed on the same line, with whitespace changes elsewhere: what each option decides. */
    private val conflicting = { at: File ->
        at.write("a.txt", "one\ntwo\nthree\nfour  spaces\nfive\n")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "topic")
        at.write("a.txt", "one\nTWO by topic\nthree\nfour spaces\nfive\n")
        commit(at, "topic")
        git(at, "checkout", "-q", "main")
        at.write("a.txt", "one\ntwo by main\nthree\nfour    spaces\nfive changed\n")
        commit(at, "main")
    }

    @Test
    fun ours_and_theirs_settle_conflicts_as_git_does() = runTest {
        for ((favor, word) in listOf(MergeFavor.Ours to "ours", MergeFavor.Theirs to "theirs")) {
            val (ours, theirs) = twins(conflicting)
            val result = both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = StrategyOptions(favor = favor)), "-X", word)
            assertIs<MergeResult.Merged>(result.getOrThrow())
        }
        val (ours, theirs) = twins(conflicting)
        both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = StrategyOptions.parse(listOf("theirs"))), "-X", "theirs")
    }

    @Test
    fun whitespace_options_merge_as_gits_do() = runTest {
        val cases = listOf(
            StrategyOptions(ignoreSpaceChange = true) to "ignore-space-change",
            StrategyOptions(ignoreAllSpace = true) to "ignore-all-space",
            StrategyOptions(ignoreSpaceAtEol = true) to "ignore-space-at-eol",
            StrategyOptions(ignoreCrAtEol = true) to "ignore-cr-at-eol",
        )
        for ((options, word) in cases) {
            val (ours, theirs) = twins { at ->
                at.write("w.txt", "alpha beta\ngamma\ndelta\r\nepsilon\nzeta\n")
                commit(at, "base")
                git(at, "checkout", "-q", "-b", "topic")
                // Only whitespace on this side, at each kind of place.
                at.write("w.txt", "alpha  beta\ngamma  \ndelta\nep silon\nzeta\n")
                commit(at, "topic")
                git(at, "checkout", "-q", "main")
                at.write("w.txt", "alpha beta changed\ngamma changed\ndelta changed\r\nepsilon changed\nzeta\n")
                commit(at, "main")
            }
            both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = options), "-X", word)
        }
    }

    @Test
    fun renames_can_be_off_or_held_to_a_threshold() = runTest {
        val build = { at: File ->
            at.write("old.txt", (1..20).joinToString("") { "line $it of the file\n" })
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            git(at, "mv", "old.txt", "new.txt")
            at.write("new.txt", (1..20).joinToString("") { if (it % 3 == 0) "changed $it\n" else "line $it of the file\n" })
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("old.txt", (1..20).joinToString("") { if (it == 1) "first changed\n" else "line $it of the file\n" })
            commit(at, "main")
        }
        for ((options, words) in listOf(
            StrategyOptions(renames = false) to listOf("-X", "no-renames"),
            StrategyOptions(renameThreshold = 90) to listOf("-X", "find-renames=90"),
            StrategyOptions(renameThreshold = 50) to listOf("-X", "find-renames=50"),
        )) {
            val (ours, theirs) = twins(build)
            both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = options), *words.toTypedArray())
        }
    }

    @Test
    fun the_diff_algorithm_option_is_taken() = runTest {
        for ((algorithm, word) in listOf(DiffAlgorithm.Myers to "myers", DiffAlgorithm.Minimal to "minimal", DiffAlgorithm.Histogram to "histogram")) {
            val (ours, theirs) = twins { at ->
                at.write("c.txt", "int a() {\n  return 1;\n}\n\nint b() {\n  return 2;\n}\n")
                commit(at, "base")
                git(at, "checkout", "-q", "-b", "topic")
                at.write("c.txt", "int a() {\n  return 1;\n}\n\nint c() {\n  return 3;\n}\n\nint b() {\n  return 2;\n}\n")
                commit(at, "topic")
                git(at, "checkout", "-q", "main")
                at.write("c.txt", "int a() {\n  return 10;\n}\n\nint b() {\n  return 2;\n}\n")
                commit(at, "main")
            }
            both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = StrategyOptions(diffAlgorithm = algorithm)), "-X", "diff-algorithm=$word")
        }
    }

    @Test
    fun renormalizing_merges_a_change_of_line_endings_as_none() = runTest {
        for (renormalize in listOf(true, false)) {
            val (ours, theirs) = twins { at ->
                at.writeBytes("text.txt", "one\r\ntwo\r\nthree\r\n".toByteArray())
                commit(at, "base")
                git(at, "checkout", "-q", "-b", "topic")
                at.writeBytes("text.txt", "one\r\nTWO\r\nthree\r\n".toByteArray())
                commit(at, "topic")
                git(at, "checkout", "-q", "main")
                at.write(".gitattributes", "*.txt text eol=lf\n")
                git(at, "add", ".gitattributes")
                git(at, "add", "--renormalize", ".")
                commit(at, "normalize")
            }
            val words = if (renormalize) listOf("-X", "renormalize") else emptyList()
            both(ours, theirs, listOf("topic"), MergeOptions(strategyOptions = StrategyOptions(renormalize = renormalize)), *words.toTypedArray())
        }
    }

    @Test
    fun the_ours_strategy_keeps_this_branch_and_never_moves_forward() = runTest {
        val (ours, theirs) = twins(conflicting)
        assertIs<MergeResult.Merged>(both(ours, theirs, listOf("topic"), MergeOptions(strategy = MergeStrategy.Ours), "-s", "ours").getOrThrow())
        val (ahead, aheadGit) = twins { at ->
            at.write("a.txt", "a\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic"); at.write("a.txt", "b\n"); commit(at, "topic")
            git(at, "checkout", "-q", "main")
        }
        assertIs<MergeResult.Merged>(both(ahead, aheadGit, listOf("topic"), MergeOptions(strategy = MergeStrategy.Ours), "-s", "ours").getOrThrow())
        val (two, twoGit) = twins { at ->
            conflicting(at)
            git(at, "checkout", "-q", "-b", "other", "main~1"); at.write("o.txt", "o\n"); commit(at, "other")
            git(at, "checkout", "-q", "main")
        }
        both(two, twoGit, listOf("topic", "other"), MergeOptions(strategy = MergeStrategy.Ours), "-s", "ours")
    }

    @Test
    fun recursive_is_ort_by_its_own_name() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("a.txt", "a\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic"); at.write("b.txt", "b\n"); commit(at, "topic")
            git(at, "checkout", "-q", "main"); at.write("c.txt", "c\n"); commit(at, "main")
        }
        both(ours, theirs, listOf("topic"), MergeOptions(strategy = MergeStrategy.parse("recursive")), "-s", "recursive")
    }

    /** A project merged into a directory of this one, its own history kept, as subtree merges are made. */
    private val subtree = { at: File ->
        at.write("app/main.txt", "the app\n")
        commit(at, "app")
        git(at, "checkout", "-q", "--orphan", "library")
        git(at, "rm", "-q", "-rf", ".")
        at.write("README", "the library\n")
        at.write("src/lib.txt", "one\ntwo\nthree\n")
        at.write("src/util.txt", "util\n")
        commit(at, "library")
        git(at, "checkout", "-q", "main")
        git(at, "merge", "-q", "-s", "ours", "--no-commit", "--allow-unrelated-histories", "library")
        git(at, "read-tree", "--prefix=vendor/lib/", "-u", "library")
        commit(at, "bring in the library")
        git(at, "checkout", "-q", "library")
        at.write("src/lib.txt", "one\nTWO\nthree\n")
        at.write("src/new.txt", "new\n")
        commit(at, "library moves on")
        git(at, "checkout", "-q", "main")
        at.write("vendor/lib/src/util.txt", "util, changed here\n")
        at.write("app/main.txt", "the app, changed\n")
        commit(at, "main changes")
    }

    @Test
    fun subtree_merges_find_the_directory_or_take_it() = runTest {
        val (ours, theirs) = twins(subtree)
        both(ours, theirs, listOf("library"), MergeOptions(strategy = MergeStrategy.Subtree), "-s", "subtree")
        val (named, namedGit) = twins(subtree)
        both(named, namedGit, listOf("library"), MergeOptions(strategyOptions = StrategyOptions(subtree = "vendor/lib")), "-X", "subtree=vendor/lib")
    }

    /** Three branches from one base: two that merge cleanly with each other and with this one, and one that conflicts. */
    private val three = { at: File ->
        at.write("f.txt", "1\n2\n3\n")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "x"); at.write("x.txt", "x\n"); at.write("f.txt", "1\n2\n3\nX\n"); commit(at, "x")
        git(at, "checkout", "-q", "-b", "y", "main"); at.write("y.txt", "y\n"); commit(at, "y")
        git(at, "checkout", "-q", "-b", "z", "main"); at.write("f.txt", "1\nZ\n3\n"); commit(at, "z")
        git(at, "checkout", "-q", "main"); at.write("f.txt", "1\nM\n3\n"); at.write("m.txt", "m\n"); commit(at, "main")
    }

    @Test
    fun an_octopus_merges_several_branches_as_git_does() = runTest {
        val (ours, theirs) = twins(three)
        val merged = both(ours, theirs, listOf("x", "y"), MergeOptions(), labels = false)
        assertIs<MergeResult.Merged>(merged.getOrThrow())
        assertEquals(3, git(ours, "cat-file", "-p", "HEAD").lines().count { it.startsWith("parent ") })
    }

    @Test
    fun an_octopus_stops_only_at_its_last_branch() = runTest {
        val (ours, theirs) = twins(three)
        assertIs<MergeResult.Conflicted>(both(ours, theirs, listOf("x", "y", "z"), MergeOptions(), labels = false).getOrThrow())
        val (first, firstGit) = twins(three)
        val failed = both(first, firstGit, listOf("z", "x"), MergeOptions(), labels = false)
        assertEquals(GitFailure.Conflict, (failed.exceptionOrNull() as GitException).failure)
    }

    @Test
    fun an_octopus_leaves_out_branches_already_had() = runTest {
        val (ours, theirs) = twins { at ->
            three(at)
            git(at, "branch", "x-behind", "x~1")
        }
        both(ours, theirs, listOf("x", "x-behind", "y"), MergeOptions(), labels = false)
        val (up, upGit) = twins(three)
        assertIs<MergeResult.UpToDate>(both(up, upGit, listOf("main~1", "main"), MergeOptions(), labels = false).getOrThrow())
    }

    @Test
    fun an_octopus_moves_forward_through_a_branch_that_has_this_one() = runTest {
        val build = { at: File ->
            at.write("f.txt", "1\n2\n3\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "ahead"); at.write("a.txt", "a\n"); at.write("f.txt", "1\n2\n3\nA\n"); commit(at, "ahead")
            git(at, "checkout", "-q", "-b", "side", "main"); at.write("s.txt", "s\n"); at.write("f.txt", "S\n2\n3\n"); commit(at, "side")
            git(at, "checkout", "-q", "main")
            Unit
        }
        val (ours, theirs) = twins(build)
        assertIs<MergeResult.Merged>(both(ours, theirs, listOf("ahead", "side"), MergeOptions(), labels = false).getOrThrow())
        assertEquals(2, git(ours, "cat-file", "-p", "HEAD").lines().count { it.startsWith("parent ") })
        val (kept, keptGit) = twins(build)
        both(kept, keptGit, listOf("ahead", "side"), MergeOptions(fastForward = FastForward.Never), "--no-ff", labels = false)
        val (config, configGit) = twins { at -> build(at); git(at, "config", "merge.renames", "false"); git(at, "config", "pull.twohead", "resolve"); Unit }
        both(config, configGit, listOf("side"), MergeOptions(), labels = false)
    }

    @Test
    fun resolve_merges_one_file_at_a_time() = runTest {
        val (ours, theirs) = twins(three)
        both(ours, theirs, listOf("z"), MergeOptions(strategy = MergeStrategy.Resolve), "-s", "resolve", labels = false)
        val (clean, cleanGit) = twins(three)
        both(clean, cleanGit, listOf("x"), MergeOptions(strategy = MergeStrategy.Resolve), "-s", "resolve", labels = false)
        val (trivial, trivialGit) = twins(three)
        both(trivial, trivialGit, listOf("y"), MergeOptions(strategy = MergeStrategy.Resolve), "-s", "resolve", labels = false)
        val (added, addedGit) = twins { at ->
            at.write("f.txt", "1\n2\n3\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "y"); at.write("f.txt", "1\nY\n3\n"); at.write("g.txt", "added by y\n"); commit(at, "y")
            git(at, "checkout", "-q", "main"); at.write("f.txt", "1\nM\n3\n"); at.write("g.txt", "added by main\n"); commit(at, "main")
        }
        both(added, addedGit, listOf("y"), MergeOptions(strategy = MergeStrategy.Resolve), "-s", "resolve", labels = false)
    }

    /** A file both sides changed on the same line, under `.gitattributes` [attributes], and any [config]. */
    private fun driven(attributes: String, vararg config: Pair<String, String>) = { at: File ->
        for ((key, value) in config) git(at, "config", key, value)
        at.write(".gitattributes", attributes)
        at.write("f.txt", "1\n2\n3\nA\nB\nC\nD\nE\n")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "y"); at.write("f.txt", "1\nY\nZ\nA\nB\nC\nD\nE\n"); commit(at, "y")
        git(at, "checkout", "-q", "main"); at.write("f.txt", "1\nM\nZ\nA\nB\nC\nD\nE\n"); commit(at, "main")
    }

    @Test
    fun built_in_merge_drivers_merge_as_gits_do() = runTest {
        for (attributes in listOf("f.txt merge=union\n", "f.txt -merge\n", "f.txt merge=binary\n", "f.txt merge\n", "f.txt merge=text\n", "f.txt merge=undefined\n", "f.txt conflict-marker-size=12\n")) {
            for (style in listOf<ConflictStyle?>(null, ConflictStyle.Diff3)) {
                val (ours, theirs) = twins(driven(attributes, *listOfNotNull(style?.let { "merge.conflictStyle" to "diff3" }).toTypedArray()))
                both(ours, theirs, listOf("y"), MergeOptions())
            }
        }
        val (ours, theirs) = twins(driven("f.txt\n", "merge.default" to "union"))
        both(ours, theirs, listOf("y"), MergeOptions())
    }

    @Test
    fun a_merge_driver_is_the_applications_function() = runTest {
        // git runs the program, which takes their side; kgit calls the function that does the same.
        val (ours, theirs) = twins(driven("f.txt merge=mine\n", "merge.mine.driver" to "cp %B %A"))
        var given: MergeDriverInput? = null
        val takeTheirs = MergeDriver { file -> given = file; MergeDriverResult(file.theirs, conflicted = false) }
        assertIs<MergeResult.Merged>(both(ours, theirs, listOf("y"), MergeOptions(drivers = mapOf("mine" to takeTheirs))).getOrThrow())
        assertEquals("f.txt", given!!.path)
        assertEquals("1\nM\nZ\nA\nB\nC\nD\nE\n", given!!.ours.decodeToString())
        assertEquals(7, given!!.markerSize)

        // A driver the configuration names with no function is merged as text, and the result says so.
        val (alone, _) = twins(driven("f.txt merge=mine\n", "merge.mine.driver" to "cp %B %A"))
        clock += 60
        val result = kgit(alone) { it.merges.merge("y", MergeOptions(committer = committer)) }
        assertIs<MergeResult.Conflicted>(result)
        assertTrue(result.notes.any { "merge driver mine" in it }, "${result.notes}")
    }

    @Test
    fun theirs_settles_a_binary_conflict() = runTest {
        for ((favor, word) in listOf(MergeFavor.Ours to "ours", MergeFavor.Theirs to "theirs")) {
            val (ours, theirs) = twins { at ->
                at.writeBytes("b.bin", byteArrayOf(1, 0, 2))
                commit(at, "base")
                git(at, "checkout", "-q", "-b", "y"); at.writeBytes("b.bin", byteArrayOf(1, 0, 3)); commit(at, "y")
                git(at, "checkout", "-q", "main"); at.writeBytes("b.bin", byteArrayOf(1, 0, 4)); commit(at, "main")
            }
            both(ours, theirs, listOf("y"), MergeOptions(strategyOptions = StrategyOptions(favor = favor)), "-X", word)
        }
    }

    @Test
    fun picks_and_rebases_take_strategy_options() = runTest {
        val (ours, theirs) = twins(conflicting)
        clock += 60
        kgit(ours) { it.picks.cherryPick("topic", options = PickOptions(committer = committer, strategyOptions = StrategyOptions(favor = MergeFavor.Theirs))) }
        run(theirs, "cherry-pick", "-X", "theirs", "topic")
        same(ours, theirs)

        clock += 60
        kgit(ours) { it.picks.revert("HEAD", options = PickOptions(committer = committer, strategyOptions = StrategyOptions(favor = MergeFavor.Ours))) }
        run(theirs, "revert", "--no-edit", "-X", "ours", "HEAD")
        same(ours, theirs)

        val (rebased, rebasedGit) = twins(conflicting)
        clock += 60
        kgit(rebased) { it.rebases.rebase("topic", options = RebaseOptions(committer = committer, strategyOptions = StrategyOptions(favor = MergeFavor.Theirs))) }
        run(rebasedGit, "rebase", "-q", "-X", "theirs", "topic")
        assertEquals(git(rebasedGit, "rev-parse", "HEAD^{tree}"), git(rebased, "rev-parse", "HEAD^{tree}"))
        assertEquals(tree(rebasedGit, true), tree(rebased, true))
    }

    @Test
    fun strategy_options_are_parsed_as_git_spells_them() {
        val parsed = StrategyOptions.parse(listOf("ours", "ignore-space-change", "find-renames=70%", "subtree=lib", "diff-algorithm=minimal", "no-renormalize"))
        assertEquals(MergeFavor.Ours, parsed.favor)
        assertTrue(parsed.ignoreSpaceChange)
        assertEquals(70, parsed.renameThreshold)
        assertEquals("lib", parsed.subtree)
        assertEquals(DiffAlgorithm.Minimal, parsed.diffAlgorithm)
        assertEquals(false, parsed.renormalize)
        assertEquals(50, StrategyOptions.parse(listOf("find-renames=5")).renameThreshold)
        assertEquals(50, StrategyOptions.parse(listOf("rename-threshold=0.5")).renameThreshold)
        assertFailsWith<IllegalArgumentException> { StrategyOptions.parse(listOf("bogus")) }
        assertFailsWith<IllegalArgumentException> { MergeStrategy.parse("bogus") }
        assertEquals(MergeStrategy.Recursive, MergeStrategy.parse("recursive"))
    }
}
