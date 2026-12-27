package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * Revision notation, against `git rev-parse --verify` over the same repository: every expression either names the same
 * object in both or fails in both, except the forms kgit refuses by name.
 */
class RevisionsByGitTest {
    private val root = Files.createTempDirectory("kgit-revisions").toRealPath().toFile()
    private var clock = 1_700_500_000L

    /** What "now" is for dates in `@{...}`, in git (`GIT_TEST_DATE_NOW`) and in kgit. */
    private var now = 1_700_500_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(false).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_EDITOR"] = "true"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
            environment()["GIT_TEST_DATE_NOW"] = "$now"
            environment()["TZ"] = "UTC"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        process.errorStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun commit(at: File, message: String, tick: Boolean = true) {
        if (tick) clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    /** A history with merges, an octopus, tags of every kind, stashes, an upstream, a local upstream and checkouts. */
    private fun history(): File {
        val at = File(root, "repo").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        at.write("a.txt", "a\n")
        at.write("dir/b.txt", "b\n")
        commit(at, "one: the first fix")
        at.write("a.txt", "a2\n")
        commit(at, "two\n\nA body that says\nthree is next.")
        git(at, "checkout", "-q", "-b", "side")
        at.write("side.txt", "s\n")
        commit(at, "side fix crash")
        git(at, "checkout", "-q", "-b", "other", "main")
        at.write("other.txt", "o\n")
        commit(at, "other change")
        git(at, "checkout", "-q", "main")
        at.write("dir/b.txt", "b3\n")
        commit(at, "three")
        clock += 60
        git(at, "merge", "-q", "--no-ff", "side", "-m", "merge side")
        clock += 60
        git(at, "merge", "-q", "--no-ff", "other", "-m", "merge other")
        git(at, "checkout", "-q", "-b", "octo", "main~2")
        at.write("x.txt", "x\n")
        commit(at, "x fix")
        git(at, "checkout", "-q", "-b", "octo2", "main~2")
        at.write("y.txt", "y\n")
        commit(at, "y")
        git(at, "checkout", "-q", "octo")
        clock += 60
        git(at, "merge", "-q", "--no-ff", "octo2", "side", "-m", "octopus")
        git(at, "checkout", "-q", "main")
        git(at, "tag", "-a", "v1", "-m", "first release", "main~1")
        git(at, "tag", "-a", "v2", "-m", "a tag of a tag", "v1")
        git(at, "tag", "light", "main~2")
        git(at, "tag", "-a", "treetag", "-m", "a tree", "main^{tree}")
        git(at, "tag", "-a", "blobtag", "-m", "a file", "main:a.txt")
        git(at, "branch", "feature", "main~1")
        git(at, "branch", "foo@bar", "main~3")
        git(at, "config", "branch.feature.remote", ".")
        git(at, "config", "branch.feature.merge", "refs/heads/side")
        git(at, "remote", "add", "origin", "https://example.com/acme/notes.git")
        git(at, "update-ref", "refs/remotes/origin/main", "main~2")
        git(at, "config", "branch.main.remote", "origin")
        git(at, "config", "branch.main.merge", "refs/heads/main")
        git(at, "config", "branch.side.remote", "origin")
        git(at, "config", "branch.side.merge", "refs/heads/gone")
        at.write("a.txt", "stashed once\n")
        clock += 60
        git(at, "stash", "-q")
        at.write("a.txt", "stashed twice\n")
        clock += 60
        git(at, "stash", "-q")
        git(at, "checkout", "-q", "side")
        git(at, "checkout", "-q", "feature")
        git(at, "checkout", "-q", "main")
        return at
    }

    private val bases = listOf("HEAD", "@", "main", "side", "feature", "octo", "foo@bar", "v1", "v2", "light", "treetag", "blobtag", "origin/main", "stash", "nope")
    private val suffixes = listOf(
        "", "~", "~0", "~1", "~2", "~3", "~9", "^", "^0", "^1", "^2", "^3", "^4", "^^", "~1^2", "^2~1", "^^2", "~^",
        "^{}", "^{commit}", "^{tree}", "^{blob}", "^{tag}", "^{object}", "^{nonsense}", "^{tree}^{tree}", "^{commit}~1",
        "^{/fix}", "^{/!-fix}", "^{/^two}", "^{/three.is}", "^{/!!x}", "^{/}", "^{/nomatch}", "^{/fix}~1",
        "@{0}", "@{1}", "@{2}", "@{9}", "@{u}", "@{upstream}", "@{UPSTREAM}", "@{u}~1",
        ":", ":a.txt", ":dir", ":dir/", ":dir/b.txt", ":./dir/../a.txt", ":../a.txt", ":nope", ":a.txt/x",
    )
    private val specials = listOf(
        "@{-1}", "@{-2}", "@{-3}", "@{-9}", "@{-1}~1", "@{1}", "@{0}", "@{u}", "@{U}", "@{upstream}~1",
        ":/fix", ":/!-fix", ":/!!x", ":/^merge", ":/two.*three", ":/side fix", ":/nomatch",
        ":a.txt", ":0:a.txt", ":1:a.txt", ":dir/b.txt", ":nope", "stash@{0}", "stash@{1}", "stash@{2}", "stash@{0}^2",
        "HEAD@{0}", "HEAD@{1}", "HEAD@{3}", "HEAD@{100}", "main@{0}", "main@{1}", "side@{0}", "v1@{0}",
        "HEAD~999999999999", "HEAD~0000", "HEAD^00",
    )
    /** What kgit refuses by name though git reads it: `^HEAD`, which `rev-parse` reads as an exclusion. */
    private val refusedByName = listOf("^HEAD")
    /** What stands for several commits: git's `--verify` refuses them too. */
    private val several = listOf("HEAD..main", "main...side", "HEAD^!", "HEAD^@", "HEAD^-", "HEAD^-1")

    private suspend fun compare(at: File, expressions: List<String>): List<String> {
        val disagreements = ArrayList<String>()
        val repository = Repository.open(at.path)
        try {
            for (expression in expressions) {
                val (code, output) = run(at, "rev-parse", "--verify", "-q", "--end-of-options", expression)
                val theirs = if (code == 0) output else null
                val ours = try {
                    repository.resolve(expression, kotlin.time.Instant.fromEpochSeconds(now)).toString()
                } catch (e: GitException) {
                    null
                }
                if (ours != theirs) disagreements += "$expression: git ${theirs ?: "fails"}, kgit ${ours ?: "fails"}"
            }
        } finally {
            repository.close()
        }
        return disagreements
    }

    @Test
    fun namesWhatGitNames() = runTest {
        val at = history()
        val describe = git(at, "describe", "--long", "main~1")
        val short = git(at, "rev-parse", "--short=7", "side")
        val full = git(at, "rev-parse", "side")
        val expressions = (bases + short + full + describe).flatMap { base -> suffixes.map { base + it } } + specials
        val disagreements = compare(at, expressions)
        assertTrue(expressions.size > 700, "only ${expressions.size} expressions")
        assertTrue(disagreements.isEmpty(), "${disagreements.size} of ${expressions.size} disagree:\n" + disagreements.joinToString("\n"))
    }

    @Test
    fun refusesByNameWhatItDoesNotRead() = runTest {
        val at = history()
        val repository = Repository.open(at.path)
        try {
            for (expression in refusedByName + several) {
                val failure = try {
                    repository.resolve(expression)
                    null
                } catch (e: GitException) {
                    e.failure
                }
                assertTrue(failure == GitFailure.Unsupported, "$expression gave $failure")
            }
        } finally {
            repository.close()
        }
        val git = several.filter { run(at, "rev-parse", "--verify", "-q", "--end-of-options", it).first == 0 }
        assertTrue(git.isEmpty(), "git reads $git as one object")
    }

    @Test
    fun detachedAndInAConflict() = runTest {
        val at = history()
        git(at, "checkout", "-q", "--detach", "main~1")
        git(at, "checkout", "-q", "--detach", "HEAD~1")
        val detached = listOf("@{0}", "@{1}", "@{2}", "@{-1}", "@{-2}", "@{u}", "HEAD@{1}", "@~1", ":/fix")
        git(at, "checkout", "-q", "main")
        git(at, "checkout", "-q", "-b", "left", "main~2")
        at.write("a.txt", "left\n")
        commit(at, "left")
        git(at, "checkout", "-q", "-b", "right", "main~2")
        at.write("a.txt", "right\n")
        commit(at, "right")
        run(at, "merge", "-q", "left")
        val conflicted = listOf(":a.txt", ":0:a.txt", ":1:a.txt", ":2:a.txt", ":3:a.txt", ":4:a.txt", ":1:nope", ":2:dir/b.txt", ":0:dir/b.txt", "MERGE_HEAD", "MERGE_HEAD~1", "ORIG_HEAD")
        val disagreements = compare(at, conflicted)
        git(at, "merge", "--abort")
        git(at, "checkout", "-q", "--detach", "main~1")
        val detachedDisagreements = compare(at, detached)
        assertTrue((disagreements + detachedDisagreements).isEmpty(), (disagreements + detachedDisagreements).joinToString("\n"))
    }

    @Test
    fun searchesNewestFirstWhenCommitsShareATime() = runTest {
        val at = File(root, "ties").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        commit(at, "base fix")
        git(at, "checkout", "-q", "-b", "b")
        commit(at, "b fix", tick = false)
        git(at, "checkout", "-q", "main")
        commit(at, "main fix", tick = false)
        clock += 60
        git(at, "merge", "-q", "--no-ff", "b", "-m", "joined")
        val disagreements = compare(at, listOf(":/fix", "HEAD^{/fix}", "HEAD^2^{/fix}", ":/base", "b^{/fix}", ":/!-joined"))
        assertTrue(disagreements.isEmpty(), disagreements.joinToString("\n"))
    }

    @Test
    fun reflogWhoseOldestEntryHadAValue() = runTest {
        val at = history()
        val log = File(at, ".git/logs/refs/heads/main")
        val lines = log.readLines()
        log.writeText(lines.drop(2).joinToString("\n", postfix = "\n"))
        val count = lines.size - 2
        val disagreements = compare(at, (0..count + 1).map { "main@{$it}" })
        assertTrue(disagreements.isEmpty(), disagreements.joinToString("\n"))
    }
    @Test
    fun commandsTakeTheNotationAndMergeNamesItAsGitDoes() = runTest {
        val expressions = listOf("topic~1", "topic^", "topic^0", "topic~0", "tv", "tv^{commit}", "topic^{commit}", ":/t2", "topic@{1}", "topic^{/t1}", "HEAD@{1}")
        val wrong = ArrayList<String>()
        for ((i, expression) in expressions.withIndex()) {
            val made = ArrayList<File>()
            for (side in listOf("git", "kgit")) {
                val at = File(root, "merge-$i-$side").also { it.mkdirs() }
                clock = 1_700_600_000L
                git(at, "init", "-q", "-b", "main")
                commit(at, "base")
                git(at, "checkout", "-q", "-b", "topic")
                for (n in 1..3) {
                    at.write("t$n.txt", "$n\n")
                    commit(at, "t$n")
                }
                git(at, "tag", "-a", "tv", "-m", "tv", "HEAD~1")
                git(at, "checkout", "-q", "main")
                at.write("m.txt", "m\n")
                commit(at, "m")
                clock += 60
                made += at
            }
            val (theirs, ours) = made
            git(theirs, "merge", "--no-ff", "--no-edit", "-q", expression)
            val repository = Repository.open(ours.path)
            try {
                val committer = Person("C. Committer", "committer@example.com", kotlin.time.Instant.fromEpochSeconds(clock), -300)
                repository.merges.merge(expression, MergeOptions(fastForward = FastForward.Never, committer = committer))
            } finally {
                repository.close()
            }
            val gitSubject = git(theirs, "log", "-1", "--format=%s")
            val kgitSubject = git(ours, "log", "-1", "--format=%s")
            if (gitSubject != kgitSubject) wrong += "$expression: git \"$gitSubject\", kgit \"$kgitSubject\""
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun weekdaysMonthsAndTimesAsGitReadsThem() {
        // git's approxidate, through `rev-parse --since`, which prints the time it read, against kgit's, on days of
        // every weekday and around the turn of a month and a year.
        val at = File(root, "dates").also { it.mkdirs() }
        git(at, "init", "-q")
        val forms = listOf(
            "last friday", "last fri", "last fridays", "2 fridays ago", "1 friday ago", "last monday", "last tuesday", "last wed",
            "last thursday", "last thurs", "last sat", "last sunday", "friday", "monday 10am", "last friday at 10:00",
            "last friday 11pm", "last week friday", "3 days ago friday", "march 3", "3 march", "march 3 2025", "3 march 2025",
            "2025 march 3", "mar 3 10:00", "mar 3 10:00:30", "march 3 at noon", "3 mar 2025 2pm", "3 march 2025 14:30",
            "dec 25", "december", "may", "june 2024", "2024 june", "jan 1 2020", "sept 1", "aug 1", "august 1", "nov 20",
            "nov 30", "feb 29", "10am", "11pm", "23:00", "11:59pm", "12am", "12pm", "5pm yesterday", "yesterday 5pm",
            "2 days ago 10am", "10am 2 days ago", "friday noon", "noon friday", "last month", "last year",
        )
        val nows = listOf(1_700_000_000L, 1_700_086_400L * 1 + 3 * 86_400, 1_704_067_199L, 1_704_067_200L + 3_600, 1_709_251_200L + 50_000)
        val wrong = ArrayList<String>()
        for (now in nows) {
            this.now = now
            for (form in forms) {
                val theirs = run(at, "rev-parse", "--since=$form").second.removePrefix("--max-age=").toLongOrNull()
                val ours = com.oddlyclever.kgit.internal.ApproxDate.parse(form, now)
                if (ours != theirs) wrong += "$form at $now: git $theirs, kgit $ours"
            }
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} disagree:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun datesAsGitReadsThem() = runTest {
        val at = history()
        val first = clock
        now = clock + 150
        val times = (1_700_500_000L..first + 120 step 37)
        val iso = { t: Long -> java.time.Instant.ofEpochSecond(t).atZone(java.time.ZoneOffset.UTC) }
        val absolute = times.flatMap { t ->
            val z = iso(t)
            listOf(
                "@$t +0000", "${z.toLocalDate()} ${z.toLocalTime()}", "${z.toLocalDate()}T${z.toLocalTime()}Z",
                "${z.toLocalDate()} ${z.toLocalTime()} +0100", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(z),
            )
        }
        val relative = listOf(
            "now", "1.minute.ago", "2 minutes ago", "3.minutes", "5 minutes ago", "10.minutes.ago", "1 hour ago", "2.hours.ago",
            "yesterday", "1 day ago", "2.days.ago", "1 week ago", "1 month ago", "13 months ago", "1 year ago", "noon", "midnight",
            "tea", "1 hour 2 minutes ago", "1 day ago noon", "garbage", "", "2023-02-30 10:00:00",
        )
        val disagreements = compare(at, (absolute + relative).flatMap { d -> listOf("main@{$d}", "HEAD@{$d}", "@{$d}", "side@{$d}") } + listOf("nope@{now}", "v1@{now}"))
        assertTrue(disagreements.isEmpty(), disagreements.joinToString("\n"))

        // A word kgit does not know is not guessed at, where git's approxidate passes over it.
        val repository = Repository.open(at.path)
        try {
            val failure = runCatching { repository.resolve("main@{3 fortnights ago}", kotlin.time.Instant.fromEpochSeconds(now)) }.exceptionOrNull()
            assertTrue(failure is GitException && failure.failure == GitFailure.NotFound, "$failure")
        } finally {
            repository.close()
        }
    }

    @Test
    fun pushDestinationsAsGitWorksThemOut() = runTest {
        val at = history()
        git(at, "update-ref", "refs/remotes/origin/side", "main~1")
        git(at, "update-ref", "refs/remotes/origin/feature", "main~2")
        git(at, "update-ref", "refs/remotes/mirror/main", "main~3")
        git(at, "config", "remote.mirror.url", "https://example.com/acme/mirror.git")
        git(at, "config", "remote.mirror.fetch", "+refs/heads/*:refs/remotes/mirror/*")
        val names = listOf("main@{push}", "side@{push}", "feature@{push}", "@{push}", "HEAD@{push}", "nope@{push}", "main@{PUSH}")
        val disagreements = ArrayList<String>()
        for (mode in listOf(null, "simple", "current", "matching", "upstream", "nothing")) {
            if (mode == null) run(at, "config", "--unset", "push.default") else git(at, "config", "push.default", mode)
            disagreements += compare(at, names).map { "push.default=$mode: $it" }
        }
        git(at, "config", "remote.pushDefault", "mirror")
        disagreements += compare(at, names).map { "pushDefault=mirror: $it" }
        git(at, "config", "branch.side.pushRemote", "origin")
        disagreements += compare(at, names).map { "side.pushRemote=origin: $it" }
        git(at, "config", "remote.mirror.push", "refs/heads/main:refs/heads/main")
        disagreements += compare(at, names).map { "mirror push refspec: $it" }
        assertTrue(disagreements.isEmpty(), disagreements.joinToString("\n"))
    }

    @Test
    fun replacementsAsGitHonoursThem() = runTest {
        val at = File(root, "replaced").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        commit(at, "one")
        at.write("a.txt", "a\n")
        commit(at, "two")
        at.write("a.txt", "b\n")
        commit(at, "three")
        val two = git(at, "rev-parse", "HEAD~1")
        git(at, "checkout", "-q", "-b", "other", "HEAD~2")
        at.write("other.txt", "o\n")
        commit(at, "instead of two")
        git(at, "checkout", "-q", "main")
        val instead = git(at, "rev-parse", "other")
        git(at, "replace", two, instead)

        suspend fun seen(replace: Boolean): Pair<String, List<String>> {
            val repository = Repository.open(at.path, replaceObjects = replace)
            try {
                val commit = repository.objects.read(ObjectId.parse(two)) as Commit
                val walked = repository.history.from(repository.resolve("main")).toList().map { "${it.id} ${it.subject}" }
                return "${commit.id} ${commit.tree} ${commit.subject}" to walked
            } finally {
                repository.close()
            }
        }
        fun gitSeen(replace: Boolean): Pair<String, List<String>> {
            val env = if (replace) arrayOf() else arrayOf("--no-replace-objects")
            val tree = git(at, *env, "rev-parse", "$two^{tree}")
            val subject = git(at, *env, "log", "-1", "--format=%s", two)
            return "$two $tree $subject" to git(at, *env, "log", "--format=%H %s", "main").lines()
        }
        assertEquals(gitSeen(true), seen(true))
        assertEquals(gitSeen(false), seen(false))
        assertEquals(git(at, "rev-parse", "main~1^{tree}"), Repository.open(at.path).let { r -> try { r.resolve("main~1^{tree}").toString() } finally { r.close() } })

        // Housekeeping keeps the objects as stored, and git finds nothing wrong.
        Repository.open(at.path).let { r -> try { r.housekeeping.run() } finally { r.close() } }
        git(at, "fsck", "--strict", "--no-dangling")
        git(at, "cat-file", "-e", two)
    }
}
