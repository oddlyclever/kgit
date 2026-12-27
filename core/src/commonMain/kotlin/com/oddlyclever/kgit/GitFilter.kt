package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.Pattern

/**
 * Does what a filter's program does for git: turns a file of the working tree into what the repository stores, and back.
 *
 * `.gitattributes` puts files under a filter by name, `*.psd filter=lfs`, and git runs the program the person has set up
 * for it. kgit runs none, so the application gives one of these in its place, by the same name, where it opens or clones
 * a repository; [Repository.open] says how. `kgit-lfs` has the one for Git LFS. A file under a filter nobody gave is
 * refused where it would be stored; see [Repository.skippedFilters].
 *
 * kgit asks it wherever git would run the program: staging, stashing, status, differences, and whatever writes files into
 * the working tree. Line endings are converted on what the filter stores, as git does it. The submodules and linked
 * worktrees kgit opens itself are given the repository's filters too.
 *
 * Its functions may be called for several files, and several repositories, at once. What they throw reaches the
 * application as it is.
 */
interface GitFilter {
    /** The filter's name in `.gitattributes`. */
    val name: String

    /**
     * What the repository stores for [file], the file at [path] in the working tree, as git's `clean`. kgit closes
     * [file], which may be larger than memory: read it a part at a time.
     *
     * It must give the same for the same contents, and give what it gave when its own result is what the working tree
     * holds, since that is what [smudge] leaves when it cannot do better.
     *
     * @param keep whether the result is to be stored, so that whatever it stands for has to be kept as well. False when
     *   kgit only wants to know whether the file changed.
     */
    suspend fun clean(repository: FilteredRepository, path: String, file: GitFile, keep: Boolean): ByteArray

    /**
     * Writes into [into] what the working tree should hold at [path] for [stored], what the repository stores, as git's
     * `smudge`. kgit closes [into].
     *
     * @return whether it did. False has kgit write [stored] itself, as it is, whatever was written into [into].
     */
    suspend fun smudge(repository: FilteredRepository, path: String, stored: ByteArray, into: GitOutput): Boolean

    /**
     * Called before files are written into the working tree, with those of them that are under this filter, so that it can
     * bring what [smudge] will need from elsewhere all at once. Nothing has been changed yet, and what this throws stops
     * the checkout, merge or other operation there. It is not always called: [smudge] must do without.
     */
    suspend fun beforeCheckout(repository: FilteredRepository, checkout: FilteredCheckout) {}

    /**
     * Called before a push sends anything, as git's `pre-push` hook is, once it is known what will be sent. What this
     * throws stops the push. A push that sends no objects, one that only deletes a branch, does not call it.
     */
    suspend fun beforePush(repository: FilteredRepository, push: FilteredPush) {}
}

/** The repository a [GitFilter] works in, where it can keep files of its own as git's filters do. */
class FilteredRepository internal constructor(
    /** Where the repository is, and what it can be read with; a [WritableGitStorage] wherever something is to be written. */
    val storage: GitStorage,
    /** git's own directory, which a repository's linked worktrees share. */
    val gitDirectory: String,
    /** The directory the files are checked out in; null for a bare repository. */
    val workingTree: String?,
    private val network: GitNetwork?,
    private val config: suspend () -> Config,
    private val head: suspend () -> String?,
    private val file: suspend (String) -> ByteArray?,
) {
    /**
     * Every setting of the repository's configuration by its key, such as `lfs.storage` or `remote.origin.url`, the
     * section and name in lower case, with the last value it is given; one with no value at all has `true`. The person's
     * own configuration is not read.
     */
    suspend fun settings(): Map<String, String> = config().toMap()

    /** The settings in [contents], a file in the form of git's configuration, as [settings] gives them. */
    fun settingsIn(contents: ByteArray): Map<String, String> = Config.read(contents.decodeToString()).toMap()

    private fun Config.toMap(): Map<String, String> = keys.associateWith { this[it] ?: "true" }

    /** The branch checked out, such as `refs/heads/main`, or null when `HEAD` is detached. */
    suspend fun branch(): String? = head()

    /** The file at [path] in the working tree, or else as it is staged, or as `HEAD` has it; null when it is in none. */
    suspend fun read(path: String): ByteArray? = file(path)

    /**
     * Whether [path] is one that any of [patterns] names, by the rules of a line of `.gitignore`: `media` is a file or a
     * directory of that name and all that is in it. Letter case is no matter where `core.ignorecase` says so.
     */
    suspend fun isNamedBy(patterns: List<String>, path: String): Boolean {
        val lines = patterns.filterNot { it.startsWith("!") }.flatMap { Pattern.ignoreFile(it, "") }
        val ignoreCase = config().boolean("core.ignorecase") ?: false
        val parts = path.split('/')
        return parts.indices.any { i ->
            val at = parts.subList(0, i + 1).joinToString("/")
            lines.any { it.matches(at, directory = i < parts.size - 1, ignoreCase) }
        }
    }

    /**
     * Runs [use] with what makes requests to servers, through the repository's [GitNetwork] and by kgit's own rules for
     * credentials and addresses.
     *
     * @throws GitException [GitFailure.Network] when the repository was opened without one, and what [use] throws.
     */
    suspend fun <T> requests(use: suspend (FilterRequests) -> T): T {
        val requests = FilterRequests(network ?: unreachable("The repository was opened without a GitNetwork to reach a server with"))
        try {
            return use(requests)
        } finally {
            requests.close()
        }
    }

    override fun toString(): String = "FilteredRepository(${workingTree ?: gitDirectory})"
}

/** A file of the repository under a [GitFilter], or one a push sends. */
class FilteredFile internal constructor(
    /** Its path, from the top of the working tree. */
    val path: String,
    private val contents: suspend () -> ByteArray,
) {
    /** What the repository stores for it. */
    suspend fun stored(): ByteArray = contents()

    override fun toString(): String = "FilteredFile($path)"
}

/** Files about to be written into the working tree; see [GitFilter.beforeCheckout]. */
class FilteredCheckout internal constructor(
    /** Those under the filter, each with what the repository stores for it. */
    val files: List<FilteredFile>,
    private val coming: suspend (String) -> ByteArray?,
) {
    /**
     * The file at [path] as it is stored once these are written: one being checked out, or else [FilteredRepository.read].
     * Null when there is none. It is for a file that has settings, such as `.lfsconfig`.
     */
    suspend fun read(path: String): ByteArray? = coming(path)
}

/** A push about to be made; see [GitFilter.beforePush]. */
class FilteredPush internal constructor(
    /** The name of the remote pushed to, such as `origin`. */
    val remote: String,
    /** The references it changes on the server, such as `refs/heads/main`. */
    val references: List<String>,
    private val sent: suspend (Int) -> List<FilteredFile>,
) {
    /**
     * The files the push sends that the server does not have, in every commit it sends, whose stored contents are at most
     * [largest] bytes. Whether each is under the filter is not known: a commit has attributes of its own.
     */
    suspend fun files(largest: Int): List<FilteredFile> = sent(largest)
}
