package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.unsupported

/**
 * What git keeps in `rebase-merge` while a rebase is in progress, read and written as git writes it, so that either can
 * carry on what the other began:
 * - `head-name`, the branch being rebased, or `detached HEAD`; `onto`, the new base; `orig-head`, where the branch was;
 * - `git-rebase-todo`, the commands left, and `done`, those carried out, one a line, `pick <id> # <subject>`; `msgnum`,
 *   how many are done, and `end`, how many there were;
 * - `interactive`, and `drop_redundant_commits` or `keep_redundant_commits` for what becomes of a commit that comes out
 *   empty;
 * - at a stop: `stopped-sha`, the commit stopped at; `author-script`, its author; `message`; `patch`, its change; and
 *   `amend`, the commit made, after an `edit` or in a squash;
 * - in a run of squashes and fixups: `message-squash`, the combined message so far; `message-fixup`, the first commit's
 *   own; `current-fixups`, the commands so far; and `rewritten-pending`, the commits melded so far;
 * - `rewritten-list`, each commit rewritten, old and new id.
 *
 * - with `--rebase-merges`, `refs-to-delete`, the labels made, removed at the end; with `--update-refs`, `update-refs`,
 *   three lines for each branch: its name, where it was, and where it goes, all zeros until its `update-ref` is reached.
 *
 * kgit adds `kgit-messages/<id>`, the message a plan gave for a reword or a squash, which git does not read.
 */
internal class RebaseState(private val storage: GitStorage, gitDirectory: String, private val limits: GitLimits) {
    val dir = "$gitDirectory/rebase-merge"

    /**
     * One command, written as git writes it: `pick`, `reword`, `edit`, `squash`, `fixup`, `drop` or `break` and its
     * commit, in full; `fixup -C` or `-c`, with [flag]; `exec`, `label`, `reset` and `update-ref` with [arg]; and `merge`,
     * with `-C` or `-c` and the original merge commit where there is one, and [arg], the label merged.
     */
    class Line(val command: String, val commit: ObjectId?, val subject: String?, val arg: String? = null, val flag: String? = null) {
        fun text(): String {
            val comment = subject?.let { " # $it" } ?: ""
            return when (command) {
                "break" -> "break\n"
                "exec" -> "exec $arg\n"
                "label", "reset", "update-ref" -> "$command $arg$comment\n"
                "merge" -> "merge" + (commit?.let { " ${flag ?: "-C"} $it" } ?: "") + " $arg$comment\n"
                else -> "$command" + (flag?.let { " $it" } ?: "") + " $commit$comment\n"
            }
        }
    }

    suspend fun active(): Boolean = storage.stat("$dir/head-name") != null

    suspend fun text(name: String): String? = storage.readWhole("$dir/$name", limits)?.decodeToString()

    suspend fun id(name: String): ObjectId? = text(name)?.trim()?.let(ObjectId::parseOrNull)

    suspend fun write(writable: WritableGitStorage, name: String, text: String) {
        writable.replace("$dir/$name", text.encodeToByteArray())
    }

    suspend fun remove(writable: WritableGitStorage, name: String) {
        if (storage.stat("$dir/$name") != null) writable.removeAll("$dir/$name")
    }

    /** The commands in [name], `git-rebase-todo` or `done`, with each commit's id found from what is written. */
    suspend fun lines(name: String, find: suspend (String) -> ObjectId): List<Line> =
        todoLines(text(name).orEmpty()).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { raw ->
            val parts = raw.split(Regex("\\s+"), limit = 2)
            val command = when (parts[0]) {
                "p", "pick" -> "pick"
                "r", "reword" -> "reword"
                "e", "edit" -> "edit"
                "s", "squash" -> "squash"
                "f", "fixup" -> "fixup"
                "d", "drop" -> "drop"
                "b", "break" -> "break"
                "x", "exec" -> "exec"
                "l", "label" -> "label"
                "t", "reset" -> "reset"
                "m", "merge" -> "merge"
                "u", "update-ref" -> "update-ref"
                "noop" -> "noop"
                else -> unsupported("The rebase's plan has a command kgit does not carry out: ${parts[0]}")
            }
            if (command == "break" || command == "noop") return@map Line(command, null, null)
            var rest = parts.getOrElse(1) { "" }
            if (command == "exec") return@map Line(command, null, null, rest.ifEmpty { damaged("The rebase's plan has `exec` without a command") })
            fun subjectOf(text: String) = text.trim().removePrefix("#").trim().ifEmpty { null }
            if (command == "label" || command == "reset" || command == "update-ref") {
                val arg = rest.substringBefore(' ').ifEmpty { damaged("The rebase's plan has `$command` without a name") }
                return@map Line(command, null, subjectOf(rest.substringAfter(' ', "")), arg)
            }
            var flag: String? = null
            var original: String? = null
            if (rest.startsWith("-")) {
                flag = rest.substringBefore(' ')
                val allowed = if (command == "merge") flag == "-C" || flag == "-c" else command == "fixup" && (flag == "-C" || flag == "-c")
                if (!allowed) unsupported("The rebase's plan has `$command $flag`, which kgit does not carry out")
                rest = rest.substringAfter(' ', "").trimStart()
                if (command == "merge") {
                    original = rest.substringBefore(' ').ifEmpty { damaged("The rebase's plan has `merge $flag` without a commit") }
                    rest = rest.substringAfter(' ', "").trimStart()
                }
            }
            if (command == "merge") {
                // One label, or several for an octopus, then the comment.
                val words = rest.split(' ').filter { it.isNotEmpty() }
                val labels = words.takeWhile { !it.startsWith("#") }
                if (labels.isEmpty()) damaged("The rebase's plan has `merge` without a label")
                val comment = words.drop(labels.size).joinToString(" ")
                return@map Line(command, original?.let { find(it) }, subjectOf(comment), labels.joinToString(" "), flag)
            }
            val id = rest.substringBefore(' ').ifEmpty { damaged("The rebase's plan has `$command` without a commit") }
            val subject = subjectOf(rest.substringAfter(' ', ""))
            Line(command, find(id), subject, flag = flag)
        }.filter { it.command != "noop" }

    suspend fun writeLines(writable: WritableGitStorage, name: String, lines: List<Line>) = write(writable, name, lines.joinToString("") { it.text() })

    /** The person in `author-script`, as git writes it, for a commit made from there. */
    suspend fun author(): Person? {
        val text = text("author-script") ?: return null
        val values = text.lines().mapNotNull { line ->
            val key = line.substringBefore('=', "").ifEmpty { return@mapNotNull null }
            key to unquote(line.substringAfter('='))
        }.toMap()
        val name = values["GIT_AUTHOR_NAME"] ?: return null
        val email = values["GIT_AUTHOR_EMAIL"] ?: return null
        val date = values["GIT_AUTHOR_DATE"]?.removePrefix("@")?.trim()?.split(' ') ?: return null
        val seconds = date.getOrNull(0)?.toLongOrNull() ?: return null
        val zone = date.getOrNull(1)?.let { z ->
            val hours = z.substring(1).take(2).toIntOrNull()
            val within = z.substring(1).drop(2).toIntOrNull()
            if (z.length != 5 || (z[0] != '+' && z[0] != '-') || hours == null || within == null) {
                damaged("rebase-merge/author-script has a time zone that is not one: ${z.take(20)}")
            }
            (hours * 60 + within).let { if (z[0] == '-') -it else it }
        } ?: 0
        return Person(name, email, kotlin.time.Instant.fromEpochSeconds(seconds), zone)
    }

    suspend fun writeAuthor(writable: WritableGitStorage, person: Person) {
        val when_ = person.line().substringAfterLast('>').trim()
        write(writable, "author-script", "GIT_AUTHOR_NAME=${quote(person.name)}\nGIT_AUTHOR_EMAIL=${quote(person.email)}\nGIT_AUTHOR_DATE=${quote("@$when_")}\n")
    }

    /**
     * The branch being rebased, from `head-name`, or null for a detached `HEAD`.
     *
     * @throws GitException [GitFailure.Damaged] for a name that is neither a branch git would make nor `detached HEAD`.
     */
    suspend fun branch(): String? {
        val name = text("head-name")?.trim().orEmpty()
        if (name == "detached HEAD") return null
        if (!name.startsWith("refs/heads/") || !RefNames.isWellFormed(name)) damaged("rebase-merge/head-name is not a branch: ${name.take(200)}")
        return name
    }

    /**
     * The first commit's message in the run of squashes and fixups in progress: as kgit keeps it, or as git keeps it in
     * `message-fixup`, or as git's `message-squash` shows it; null when none of them has it.
     */
    suspend fun firstMessage(): String? {
        text(FIRST_MESSAGE)?.let { return it }
        text("message-fixup")?.let { return if (it.endsWith("\n")) it else "$it\n" }
        val squash = text("message-squash") ?: return null
        val heading = "# This is the 1st commit message:\n\n"
        val at = squash.indexOf(heading).takeIf { it >= 0 } ?: return null
        val rest = squash.substring(at + heading.length)
        val end = Regex("\n# (This is the commit message|The commit message) #2").find(rest)?.range?.first ?: rest.length
        return rest.substring(0, end).trimEnd('\n') + "\n"
    }

    suspend fun setFirstMessage(writable: WritableGitStorage, message: String) {
        writable.makeDirectory("$dir/kgit-messages")
        write(writable, FIRST_MESSAGE, message)
    }

    /** The message a plan gave [commit], for a reword or a squash, or null. */
    suspend fun given(commit: ObjectId): String? = text("kgit-messages/$commit")

    suspend fun give(writable: WritableGitStorage, commit: ObjectId, message: String) {
        writable.makeDirectory("$dir/kgit-messages")
        write(writable, "kgit-messages/$commit", message)
    }

    suspend fun end(writable: WritableGitStorage) {
        if (storage.stat(dir) != null) writable.removeAll(dir)
    }

    companion object {
        /** Where kgit keeps the first message of a run of squashes and fixups, beside the plan's messages. */
        const val FIRST_MESSAGE = "kgit-messages/first"
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun unquote(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '\'' -> {
                    val close = value.indexOf('\'', i + 1)
                    if (close < 0) return out.append(value.substring(i + 1)).toString()
                    out.append(value, i + 1, close)
                    i = close + 1
                }
                c == '\\' && i + 1 < value.length -> { out.append(value[i + 1]); i += 2 }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
