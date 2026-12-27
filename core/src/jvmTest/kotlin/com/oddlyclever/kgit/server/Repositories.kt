package com.oddlyclever.kgit.server

import java.io.File
import kotlin.random.Random

/** The repositories [GitServer] serves, made with the installed git, with dates and people fixed so ids are the same anywhere. */
internal object Repositories {
    private const val START = 1_700_000_000L
    private var now = START

    fun git(directory: File, vararg arguments: String, input: ByteArray? = null, environment: Map<String, String> = emptyMap()): String {
        val process = ProcessBuilder("git", *arguments).directory(directory).apply {
            val env = environment()
            env.keys.removeIf { it.startsWith("GIT_") }
            env["GIT_CONFIG_NOSYSTEM"] = "1"
            env["GIT_CONFIG_GLOBAL"] = "/dev/null"
            env["GIT_AUTHOR_NAME"] = "A. Author"
            env["GIT_AUTHOR_EMAIL"] = "author@example.com"
            env["GIT_COMMITTER_NAME"] = "C. Committer"
            env["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            env["GIT_AUTHOR_DATE"] = "$now +0000"
            env["GIT_COMMITTER_DATE"] = "$now +0000"
            env.putAll(environment)
        }.redirectErrorStream(false).start()
        val error = StringBuilder()
        val reading = Thread { error.append(process.errorStream.bufferedReader().readText()) }.apply { start() }
        if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        reading.join()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}: $error" }
        return output.trim()
    }

    /**
     * Commits [files], each a path and its contents (null removes it), onto [branch] of the bare repository [bare], with
     * [links], each a path and the commit a submodule there is at.
     */
    fun commit(bare: File, branch: String, files: Map<String, ByteArray?>, message: String, parent: String? = branch, links: Map<String, String> = emptyMap()): String {
        now += 3600
        val index = File.createTempFile("kgit-index", "")
        index.delete()
        val env = mapOf("GIT_INDEX_FILE" to index.path)
        try {
            val from = parent?.let { runCatching { git(bare, "rev-parse", "--verify", "$it^{commit}") }.getOrNull() }
            if (from != null) git(bare, "read-tree", from, environment = env)
            // --index-info works without a working tree: mode 0 removes a path.
            val lines = files.entries.joinToString("") { (path, bytes) ->
                if (bytes == null) {
                    "0 0000000000000000000000000000000000000000\t$path\n"
                } else {
                    val mode = if (path.endsWith(".sh")) "100755" else if (path.startsWith("link")) "120000" else "100644"
                    "$mode ${git(bare, "hash-object", "-w", "--stdin", input = bytes)}\t$path\n"
                }
            } + links.entries.joinToString("") { (path, commit) -> "160000 $commit\t$path\n" }
            git(bare, "update-index", "--index-info", input = lines.toByteArray(), environment = env)
            val tree = git(bare, "write-tree", environment = env)
            val commit = git(bare, "commit-tree", tree, *(if (from != null) arrayOf("-p", from) else emptyArray()), "-m", message)
            git(bare, "update-ref", "refs/heads/$branch", commit)
            return commit
        } finally {
            index.delete()
        }
    }

    fun make(root: File) {
        // From the same moment for every server, so that each makes the same commits.
        now = START
        val history = File(root, "history.git")
        git(root, "init", "-q", "--bare", "-b", "main", history.name)
        val random = Random(7)
        val long = (1..4000).joinToString("\n") { "line $it of a file long enough to be stored as deltas" }
        commit(history, "main", mapOf("README.md" to "# history\n".toByteArray(), "src/long.txt" to long.toByteArray()), "First")
        commit(history, "main", mapOf("src/long.txt" to "$long\nmore".toByteArray(), "bin/data" to random.nextBytes(20_000), "run.sh" to "echo hi\n".toByteArray()), "Second")
        val third = commit(history, "main", mapOf("src/long.txt" to "start\n$long\nmore".toByteArray(), "link" to "README.md".toByteArray(), "docs/a/b/c.txt" to "deep\n".toByteArray()), "Third")
        git(history, "tag", "-a", "v1.0", "-m", "Version 1.0", third)
        commit(history, "main", mapOf("README.md" to "# history\n\nNow longer.\n".toByteArray(), "bin/data" to null), "Fourth")
        commit(history, "side", mapOf("side.txt" to "side\n".toByteArray()), "On the side", parent = third)
        val side = commit(history, "side", mapOf("side.txt" to "side, again\n".toByteArray()), "Again on the side")
        git(history, "tag", "light", side)
        commit(history, "feature/x", mapOf("x.txt" to "x\n".toByteArray()), "A feature", parent = "main")
        git(history, "symbolic-ref", "HEAD", "refs/heads/main")

        git(root, "init", "-q", "--bare", "-b", "main", "empty.git")

        val large = File(root, "large.git")
        git(root, "init", "-q", "--bare", "-b", "main", large.name)

        // super.git has sub.git at libs/sub, and nested.git, which has sub.git of its own, at deps/nested: each by an
        // address relative to its own, as a host's repositories name each other.
        val sub = File(root, "sub.git")
        git(root, "init", "-q", "--bare", "-b", "main", sub.name)
        val subFirst = commit(sub, "main", mapOf("lib.txt" to "one\n".toByteArray()), "Library one")
        val subSecond = commit(sub, "main", mapOf("lib.txt" to "two\n".toByteArray()), "Library two")
        val nested = File(root, "nested.git")
        git(root, "init", "-q", "--bare", "-b", "main", nested.name)
        val nestedHead = commit(
            nested, "main",
            mapOf(".gitmodules" to "[submodule \"sub\"]\n\tpath = sub\n\turl = ../sub.git\n".toByteArray(), "nested.txt" to "nested\n".toByteArray()),
            "Nested", links = mapOf("sub" to subFirst),
        )
        val top = File(root, "super.git")
        git(root, "init", "-q", "--bare", "-b", "main", top.name)
        val modules = "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ../sub.git\n[submodule \"nested\"]\n\tpath = deps/nested\n\turl = ../nested.git\n"
        commit(top, "main", mapOf(".gitmodules" to modules.toByteArray(), "top.txt" to "top\n".toByteArray()), "Super", links = mapOf("libs/sub" to subFirst, "deps/nested" to nestedHead))
        commit(top, "main", mapOf("top.txt" to "top, again\n".toByteArray()), "Super moves its library on", links = mapOf("libs/sub" to subSecond))
    }

    /** Fills the repository `large.git` with [megabytes] of files that do not compress, a few at a time. */
    fun fill(bare: File, megabytes: Int) {
        val random = Random(11)
        for (i in 0 until megabytes) commit(bare, "main", mapOf("data/$i.bin" to random.nextBytes(1024 * 1024)), "Part $i")
    }

    /** Changes the repository as people would between two fetches, and says what was done. */
    fun change(bare: File, step: Int): String = when (step) {
        1 -> {
            val next = commit(bare, "main", mapOf("new.txt" to "new\n".toByteArray()), "Fifth")
            commit(bare, "fresh", mapOf("fresh.txt" to "fresh\n".toByteArray()), "A fresh branch", parent = "main")
            git(bare, "tag", "-a", "v2.0", "-m", "Version 2.0", next)
            "main moved forward, fresh and v2.0 are new"
        }
        2 -> {
            // side is rewritten, which leaves its last commits behind, and light is moved, which a fetch does not follow.
            commit(bare, "side", mapOf("other.txt" to "other\n".toByteArray()), "Rewritten", parent = "main~1")
            git(bare, "tag", "-f", "light", "main")
            "side was rewritten, light was moved"
        }
        3 -> {
            // fresh and v2.0 are gone, which a prune follows.
            git(bare, "branch", "-D", "fresh")
            git(bare, "tag", "-d", "v2.0")
            "fresh and v2.0 were deleted"
        }
        4 -> {
            // fresh/inner takes a name only free here once fresh is pruned.
            commit(bare, "fresh/inner", mapOf("inner.txt" to "inner\n".toByteArray()), "Inner", parent = "main")
            "fresh/inner is new"
        }
        else -> error("No step $step")
    }

    /**
     * git's own clone of the repository [repository] below [root], called [name]: cloned with [arguments] when [verb] is
     * `clone`, and fetched into with them when it is `fetch`. Says what is in it then: lines of `shallow`, the commits
     * where its history stops, `commit`, every commit its references reach, and `ref`, each reference and its id.
     */
    fun shallow(root: File, repository: String, name: String, verb: String, arguments: List<String>): String {
        val clones = File(root, "git-clones").apply { mkdirs() }
        val clone = File(clones, name)
        when (verb) {
            "clone" -> git(clones, "clone", "-q", "--no-checkout", *arguments.toTypedArray(), "file://" + File(root, repository).path, name)
            "fetch" -> git(clone, "fetch", "-q", *arguments.toTypedArray(), "origin")
            else -> error("No such step $verb")
        }
        return buildString {
            File(clone, ".git/shallow").takeIf { it.exists() }?.readLines()?.filter(String::isNotBlank)?.sorted()?.forEach { appendLine("shallow $it") }
            git(clone, "rev-list", "--all").lines().filter(String::isNotBlank).sorted().forEach { appendLine("commit $it") }
            git(clone, "for-each-ref", "--format=%(refname) %(objectname)").lines().filter(String::isNotBlank).forEach { appendLine("ref $it") }
        }
    }

    /** Gives [bare] an `update` hook that refuses a branch whose name begins `refused-`, as a server's own rule would. */
    fun hook(bare: File): String {
        val hook = File(bare, "hooks/update")
        hook.parentFile.mkdirs()
        hook.writeText("#!/bin/sh\ncase \"$1\" in\n  refs/heads/refused-*) echo \"refused by the test hook\" >&2; exit 1 ;;\nesac\nexit 0\n")
        check(hook.setExecutable(true))
        return "hooked"
    }

    /** `ok` when `git fsck --strict` finds nothing wrong in [bare], or what it found. */
    fun fsck(bare: File): String = try {
        git(bare, "fsck", "--strict", "--no-dangling")
        "ok"
    } catch (e: IllegalStateException) {
        e.message ?: "fsck failed"
    }

    /** What git says is in the repository, a line for each thing, for a test on a target that cannot run git. */
    fun answers(bare: File): String = buildString {
        appendLine("head ${git(bare, "symbolic-ref", "HEAD")}")
        git(bare, "for-each-ref", "--format=%(refname) %(objectname) %(*objectname)").lines().filter(String::isNotBlank).forEach { appendLine("ref ${it.trim()}") }
        val objects = git(bare, "rev-list", "--all", "--objects").lines().filter(String::isNotBlank)
        appendLine("objects ${objects.size}")
        git(bare, "rev-list", "--all", "--objects", "--filter=blob:none").lines().filter(String::isNotBlank).let { appendLine("without-blobs ${it.size}") }
        git(bare, "ls-tree", "-r", "main").lines().forEach { appendLine("file $it") }
    }
}
