package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.FilteredCheckout
import com.oddlyclever.kgit.FilteredPush
import com.oddlyclever.kgit.FilteredRepository
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitFile
import com.oddlyclever.kgit.GitFilter
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.StorageKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Git LFS for kgit. Given where a repository is opened or cloned, it is used for every file `.gitattributes` puts under
 * `filter=lfs`: staging stores a small pointer and keeps the file itself in the repository's LFS folder, checking out
 * puts the file back, downloading it first where it is not on the device, and pushing uploads what the server lacks.
 *
 * ```kotlin
 * val lfs = Lfs(onProblem = { println("${it.path}: ${it.error.message}") })
 * val repository = Repository.clone(url, path, network, options = CloneOptions(checkout = true), filters = listOf(lfs))
 * repository.index.stage("art/title.psd")          // a pointer is staged, the file kept in .git/lfs
 * repository.commits.create("New title", me)
 * repository.push()                                // the file is uploaded, then the commit pushed
 * ```
 *
 * It does what the `git-lfs` program does, in the same folders and with the same servers, so the two can work in one
 * repository; the program need not be installed. Files are read, written and moved a part at a time and may be larger
 * than memory, and than `GitLimits.maxObjectBytes`.
 *
 * Servers are reached through the `GitNetwork` the repository was opened with, or that a push was given, and found as
 * `git-lfs` finds them: from `lfs.url`, the remote's `lfsurl`, `.lfsconfig`, or else the remote's address. Its
 * credentials are asked for by the host that wants them, which may be an LFS server's own. For a repository reached over
 * SSH, the server is asked to sign in with `git-lfs-authenticate`, through its `GitSsh`.
 *
 * A transfer that is cut off, or that the server is too busy for, is tried again a few times, and a download goes on from
 * where it broke off, even one that was cancelled or that the application's end stopped. With no connection to begin
 * with, it fails at once.
 *
 * One of these may serve any number of repositories.
 *
 * @property download whether checking out downloads the files it needs, or leaves their pointers for [fetch].
 * @property onProblem told of each file a checkout could not download, whose pointer is checked out in its place. A
 *   checkout does not fail for it, so that a branch can be switched to with no connection.
 * @property onProgress told as files move, by a checkout or a push. Cancel the coroutine that asked for it to stop them:
 *   a checkout then changes nothing, and a push sends nothing.
 */
class Lfs(
    val download: LfsDownload = LfsDownload.OnCheckout,
    private val onProblem: ((LfsProblem) -> Unit)? = null,
    private val onProgress: ((LfsProgress) -> Unit)? = null,
) : GitFilter {
    override val name: String get() = "lfs"

    /**
     * The pointer that stands for [file], which is kept in the repository's LFS folder with [keep]. A file that is a
     * pointer already, or empty, is stored as it is, as `git-lfs` stores it.
     */
    override suspend fun clean(repository: FilteredRepository, path: String, file: GitFile, keep: Boolean): ByteArray {
        if (file.size < LfsPointer.MAX_BYTES) {
            val contents = file.read(0, LfsPointer.MAX_BYTES)
            if (contents.isEmpty() || LfsPointer.parse(contents) != null) return contents
        }
        val pointer = if (keep) LfsStore.of(repository).keep(file) else file.pointer()
        return pointer.text.encodeToByteArray()
    }

    /**
     * Writes the file the pointer [stored] stands for into [into]. False, which leaves the pointer in the working tree,
     * when the file is not on the device or is damaged there, when an LFS extension changed it, which takes a program to
     * undo, and when [stored] is no pointer: a file committed without LFS.
     */
    override suspend fun smudge(repository: FilteredRepository, path: String, stored: ByteArray, into: GitOutput): Boolean {
        val (pointer, extended) = LfsPointer.read(stored) ?: return false
        if (extended) return false
        return pointer.size == 0L || LfsStore.of(repository).copy(pointer, into)
    }

    /**
     * Downloads what the files about to be checked out need, where [download] says to, but for those the repository's
     * `lfs.fetchinclude` and `lfs.fetchexclude` leave out. What cannot be had is told to [onProblem], and stays a pointer.
     */
    override suspend fun beforeCheckout(repository: FilteredRepository, checkout: FilteredCheckout) {
        if (download != LfsDownload.OnCheckout) return
        val store = LfsStore.of(repository)
        val needed = checkout.files.mapNotNull { file ->
            LfsPointer.read(file.stored())?.takeIf { (pointer, extended) -> !extended && pointer.size > 0 && !store.has(pointer) }?.let { file.path to it.first }
        }
        if (needed.isEmpty()) return
        try {
            val settings = LfsSettings.of(repository, checkout.read(CONFIG))
            receive(repository, store, settings, needed.filter { settings.wants(repository, it.first) }, onProgress) { onProblem?.invoke(it) }
        } catch (e: GitException) {
            // Nothing could be read of where to look: no file can be had.
            for ((path, pointer) in needed) onProblem?.invoke(LfsProblem(path, pointer, e))
        }
    }

    /**
     * Uploads the files the push needs that the server does not have, and lets the push go ahead only then.
     *
     * @throws GitException naming the files that could not be uploaded, [GitFailure.NotFound] when one is on neither this
     *   device nor the server; where `lfs.allowincompletepush` is on, those are passed over. And the failures of reaching
     *   the server.
     */
    override suspend fun beforePush(repository: FilteredRepository, push: FilteredPush) {
        val files = push.files(LfsPointer.MAX_BYTES - 1).mapNotNull { file -> LfsPointer.parse(file.stored())?.let { file.path to it } }
        val wanted = wanted(files)
        if (wanted.isEmpty()) return
        val settings = LfsSettings.of(repository, repository.read(CONFIG))
        val problems = repository.requests { requests ->
            val server = LfsServer.of(requests, settings, LfsDirection.Upload, push.remote, push.references.singleOrNull())
            val transfers = LfsTransfers(LfsStore.of(repository), server, LfsDirection.Upload, wanted, settings.retries, settings.longestWait, onProgress)
            transfers.run()
            if (transfers.onlyMissing && settings.isOn("lfs.allowincompletepush")) emptyList() else transfers.problems
        }
        if (problems.isEmpty()) return
        val shown = problems.take(MOST_SHOWN).joinToString("; ") { "${it.path}: ${it.error.message}" }
        val more = if (problems.size > MOST_SHOWN) "; and ${problems.size - MOST_SHOWN} more" else ""
        val first = problems.first().error
        throw GitException(first.failure, "Nothing was pushed, since large files it needs could not be uploaded: $shown$more", first)
    }

    /**
     * Downloads the files of [repository] that are checked out as their pointers, and puts them in place, as
     * `git lfs pull` does.
     *
     * With [paths], those files, and the ones in those directories, are fetched, whatever the settings say; without any,
     * every one but those `lfs.fetchinclude` and `lfs.fetchexclude` leave out. A file whose staged version is another
     * than the pointer in the working tree is left alone.
     *
     * @return what was put in place, and what went wrong with the files that were not.
     * @throws GitException when the server cannot be reached or asked at all, [GitFailure.Network] and
     *   [GitFailure.Credentials] among them, once what had arrived is in place; [GitFailure.Unsupported] for a bare
     *   repository.
     */
    suspend fun fetch(repository: Repository, paths: List<String> = emptyList(), progress: ((LfsProgress) -> Unit)? = onProgress): LfsFetched = withContext(Dispatchers.Default) {
        val filtered = repository.filtered
        val store = LfsStore.of(filtered)
        val settings = LfsSettings.of(filtered, filtered.read(CONFIG))
        val under = paths.map { it.replace('\\', '/').trim('/') }
        val staged = repository.index.underFilter(name).associateBy { it.path }
        val files = pointers(repository).filter { file ->
            val chosen = if (paths.isEmpty()) settings.wants(filtered, file.path) else under.any { it.isEmpty() || it == "." || file.path == it || file.path.startsWith("$it/") }
            chosen && (repository.objects.read(staged.getValue(file.path).id) as? Blob)?.let { LfsPointer.read(it.bytes) } == file.pointer to false
        }
        val problems = ArrayList<LfsProblem>()
        var failed: GitException? = null
        val needed = files.filterNot { it.isOnDevice }.map { it.path to it.pointer }
        try {
            if (needed.isNotEmpty()) failed = receive(filtered, store, settings, needed, progress) { problems += it }
        } catch (e: GitException) {
            failed = e
        }
        // Not one changed while the files came down.
        val still = pointers(repository).associate { it.path to it.pointer }
        val arrived = files.filter { still[it.path] == it.pointer && store.has(it.pointer) }.map { it.path }
        if (arrived.isNotEmpty()) repository.checkout.restore(arrived)
        failed?.let { throw it }
        LfsFetched(arrived, problems)
    }

    /**
     * Downloads [files] into [store], telling [problem] of each that cannot be had. Gives what went wrong with the server
     * as a whole, if anything did.
     */
    private suspend fun receive(
        repository: FilteredRepository,
        store: LfsStore,
        settings: LfsSettings,
        files: List<Pair<String, LfsPointer>>,
        progress: ((LfsProgress) -> Unit)?,
        problem: (LfsProblem) -> Unit,
    ): GitException? {
        val wanted = wanted(files)
        if (wanted.isEmpty()) return null
        var transfers: LfsTransfers? = null
        val failed = try {
            repository.requests { requests ->
                val branch = repository.branch()
                val server = LfsServer.of(requests, settings, LfsDirection.Download, settings.remote(branch), branch)
                LfsTransfers(store, server, LfsDirection.Download, wanted, settings.retries, settings.longestWait, progress).also { transfers = it }.run()
            }
            null
        } catch (e: GitException) {
            e
        }
        transfers?.problems?.forEach(problem)
        if (failed != null) for (file in transfers?.left ?: wanted) for (path in file.paths) problem(LfsProblem(path, file.pointer, failed))
        return failed
    }

    private suspend fun LfsSettings.wants(repository: FilteredRepository, path: String): Boolean {
        val include = patterns("lfs.fetchinclude")
        return (include.isEmpty() || repository.isNamedBy(include, path)) && !repository.isNamedBy(patterns("lfs.fetchexclude"), path)
    }

    /**
     * The files checked out in [repository] as their pointers, in order of path, because what they stand for was not on
     * the device. [fetch] downloads them and puts them in place.
     *
     * @throws GitException `GitFailure.Unsupported` for a bare repository, and the failures of reading the repository.
     */
    suspend fun pointers(repository: Repository): List<LfsFile> = withContext(Dispatchers.Default) {
        val under = repository.index.underFilter(name)
        val filtered = repository.filtered
        val store = LfsStore.of(filtered)
        under.mapNotNull { entry ->
            val at = "${filtered.workingTree}/${entry.path}"
            val stat = filtered.storage.stat(at)
            if (stat == null || stat.kind != StorageKind.File || stat.size >= LfsPointer.MAX_BYTES) return@mapNotNull null
            val file = filtered.storage.open(at) ?: return@mapNotNull null
            val contents = try {
                file.read(0, LfsPointer.MAX_BYTES)
            } finally {
                withContext(NonCancellable) { file.close() }
            }
            LfsPointer.parse(contents)?.let { LfsFile(entry.path, it, store.has(it)) }
        }
    }

    override fun toString(): String = "Lfs"

    private companion object {
        /** Where a repository keeps settings of LFS's for everybody who has it. */
        const val CONFIG = ".lfsconfig"
        const val MOST_SHOWN = 10
    }
}

/** When [Lfs] downloads the files a checkout needs. */
enum class LfsDownload {
    /** Before the checkout, as `git-lfs` does. */
    OnCheckout,

    /** Not until [Lfs.fetch] is called: a checkout leaves pointers for the files that are not on the device. */
    WhenAsked,
}

/** Which way [Lfs] is moving files. */
enum class LfsDirection(internal val text: String) {
    /** From the server to this device. */
    Download("download"),

    /** From this device to the server. */
    Upload("upload"),
}

/** How far a download or upload has come. Files whose contents are the same are moved, and counted, once. */
class LfsProgress internal constructor(
    val direction: LfsDirection,
    /** How many files are done. */
    val files: Int,
    /** How many there are to do. */
    val totalFiles: Int,
    /** How many bytes have moved, those an earlier download left among them. It goes back when a file fails part way. */
    val bytes: Long,
    /** How many there are to move. */
    val totalBytes: Long,
) {
    override fun toString(): String = "$files of $totalFiles files, $bytes of $totalBytes bytes"
}

/** A file that could not be downloaded or uploaded, and why. */
class LfsProblem internal constructor(
    /** The file's path, from the top of the working tree. */
    val path: String,
    /** What stands for it in the repository. */
    val pointer: LfsPointer,
    /**
     * What went wrong: `GitFailure.NotFound` when the server does not have the file, `GitFailure.Damaged` when what it
     * sent is not that file, and otherwise what kept it from being had, as for any request of kgit's.
     */
    val error: GitException,
) {
    override fun toString(): String = "LfsProblem($path, ${error.message})"
}

/** What [Lfs.fetch] did. */
class LfsFetched internal constructor(
    /** The paths of the files put in place. */
    val files: List<String>,
    /** What went wrong with each file that was not. */
    val problems: List<LfsProblem>,
) {
    override fun toString(): String = "LfsFetched(${files.size} files, ${problems.size} problems)"
}

/** A file under Git LFS that is checked out as its pointer; see [Lfs.pointers]. */
class LfsFile internal constructor(
    /** The file's path, from the top of the working tree. */
    val path: String,
    /** The pointer in its place. */
    val pointer: LfsPointer,
    /** Whether the file itself is on the device after all, so that restoring it puts it in place without a download. */
    val isOnDevice: Boolean,
) {
    override fun toString(): String = "LfsFile($path, $pointer${if (isOnDevice) ", on the device" else ""})"
}
