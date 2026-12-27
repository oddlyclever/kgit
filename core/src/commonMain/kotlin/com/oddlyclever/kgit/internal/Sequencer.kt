package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.EmptyCommits
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged

/**
 * What git keeps while a cherry-pick or revert is in progress, in its own directory, as git writes it, so that either
 * can carry on what the other began:
 * - `CHERRY_PICK_HEAD` or `REVERT_HEAD`: the commit being applied, while it is stopped, at a conflict or as empty;
 * - `sequencer/`, when there is more than one commit: `head`, where the branch was before; `todo`, what is left, the
 *   stopped commit first, one `pick` or `revert` line each with its short id and subject; `abort-safety`, where the
 *   branch was after the last commit made, so an abort can tell whether something else moved it since; and `opts`,
 *   the options that apply to the rest, as git names them.
 *
 * `MERGE_MSG`, the message proposed for the stopped commit, is [MergeFiles]'s.
 */
internal class Sequencer(private val storage: GitStorage, private val gitDirectory: String, private val limits: GitLimits) {
    /** One line of `todo`: whether it reverts, and the commit by the id written, which may be short. */
    class Step(val revert: Boolean, val id: String, val subject: String)

    /** The options that carry over from one commit to the next, as `opts` names them. */
    class Options(
        val noCommit: Boolean = false,
        val edit: Boolean? = null,
        val allowEmpty: Boolean = false,
        val empty: EmptyCommits = EmptyCommits.Stop,
        val mainline: Int? = null,
        val recordOrigin: Boolean = false,
        /** The strategy options, `-X`, as git spells them. */
        val strategyOptions: List<String> = emptyList(),
    )

    private val dir = "$gitDirectory/sequencer"

    /** The commit stopped at, and whether it is being reverted; null when none is. */
    suspend fun stopped(): Pair<ObjectId, Boolean>? {
        read("CHERRY_PICK_HEAD")?.let { return it to false }
        read("REVERT_HEAD")?.let { return it to true }
        return null
    }

    private suspend fun read(name: String): ObjectId? {
        val text = storage.readWhole("$gitDirectory/$name", limits)?.decodeToString() ?: return null
        return ObjectId.parseOrNull(text.trim()) ?: damaged("$name names something that is not a commit")
    }

    suspend fun stop(writable: WritableGitStorage, commit: ObjectId, revert: Boolean) {
        writable.replace("$gitDirectory/${if (revert) "REVERT_HEAD" else "CHERRY_PICK_HEAD"}", "$commit\n".encodeToByteArray())
    }

    /** Clears the commit stopped at, as a commit or a skip does. */
    suspend fun clearStopped(writable: WritableGitStorage) {
        for (name in listOf("CHERRY_PICK_HEAD", "REVERT_HEAD")) if (storage.stat("$gitDirectory/$name") != null) writable.remove("$gitDirectory/$name")
    }

    /** Whether several commits are in progress, with a `todo` to carry on with. */
    suspend fun active(): Boolean = storage.stat("$dir/todo") != null

    suspend fun head(): ObjectId? = storage.readWhole("$dir/head", limits)?.decodeToString()?.trim()?.let { ObjectId.parseOrNull(it) ?: damaged("sequencer/head is not a commit") }

    suspend fun abortSafety(): ObjectId? = storage.readWhole("$dir/abort-safety", limits)?.decodeToString()?.trim()?.let(ObjectId::parseOrNull)

    suspend fun todo(): List<Step> {
        val text = storage.readWhole("$dir/todo", limits)?.decodeToString() ?: return emptyList()
        return todoLines(text).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { line ->
            val parts = line.split(Regex("\\s+"), limit = 3)
            val revert = when (parts[0]) {
                "pick", "p" -> false
                "revert" -> true
                else -> damaged("sequencer/todo has a step kgit does not know: ${parts[0]}")
            }
            if (parts.size < 2) damaged("sequencer/todo has a step without a commit")
            Step(revert, parts[1], parts.getOrElse(2) { "" })
        }
    }

    suspend fun options(): Options {
        val text = storage.readWhole("$dir/opts", limits)?.decodeToString() ?: return Options()
        val config = Config.read(text)
        val keep = config.boolean("options.keep-redundant-commits") == true
        val drop = config.boolean("options.drop-redundant-commits") == true
        return Options(
            noCommit = config.boolean("options.no-commit") == true,
            edit = config.boolean("options.edit"),
            allowEmpty = config.boolean("options.allow-empty") == true,
            empty = if (drop) EmptyCommits.Drop else if (keep) EmptyCommits.Keep else EmptyCommits.Stop,
            mainline = config["options.mainline"]?.trim()?.toIntOrNull(),
            recordOrigin = config.boolean("options.record-origin") == true,
            strategyOptions = config.all("options.strategy-option").filterNotNull(),
        )
    }

    /** Begins several commits: where the branch was, and the options for all of them, as git writes them. */
    suspend fun begin(writable: WritableGitStorage, head: ObjectId, options: Options) {
        writable.makeDirectory(dir)
        writable.replace("$dir/head", "$head\n".encodeToByteArray())
        val lines = buildList {
            if (options.noCommit) add("no-commit = true")
            if (options.edit == false) add("edit = false")
            if (options.allowEmpty) add("allow-empty = true")
            when (options.empty) {
                EmptyCommits.Keep -> add("keep-redundant-commits = true")
                EmptyCommits.Drop -> add("drop-redundant-commits = true")
                EmptyCommits.Stop -> {}
            }
            options.mainline?.let { add("mainline = $it") }
            if (options.recordOrigin) add("record-origin = true")
            options.strategyOptions.forEach { add("strategy-option = $it") }
        }
        if (lines.isNotEmpty()) writable.replace("$dir/opts", ("[options]\n" + lines.joinToString("") { "\t$it\n" }).encodeToByteArray())
    }

    /** What is left, the commit stopped at first, and where the branch is now. */
    suspend fun save(writable: WritableGitStorage, steps: List<Step>, at: ObjectId) {
        writable.replace("$dir/todo", steps.joinToString("") { "${if (it.revert) "revert" else "pick"} ${it.id} ${it.subject}\n" }.encodeToByteArray())
        writable.replace("$dir/abort-safety", "$at\n".encodeToByteArray())
    }

    /** Ends a cherry-pick or revert of several commits. */
    suspend fun end(writable: WritableGitStorage) {
        if (storage.stat(dir) != null) writable.removeAll(dir)
    }
}

/**
 * The lines of a list of steps git wrote, `sequencer/todo` or `rebase-merge/git-rebase-todo`, as git reads them: split at
 * each line feed only, with a carriage return before it dropped. A carriage return anywhere else is part of a subject,
 * as git keeps it, so a commit's message can never add a step.
 */
internal fun todoLines(text: String): List<String> = text.split('\n').map { it.removeSuffix("\r") }

/** [message]'s subject as git writes it into a list of steps: its first line, as it is. */
internal fun todoSubject(message: String): String = message.trimStart('\n').substringBefore('\n')
