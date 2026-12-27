package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.ConfigText
import com.oddlyclever.kgit.internal.ConfigWriter
import com.oddlyclever.kgit.internal.Gitmodules
import com.oddlyclever.kgit.internal.ModuleEntry
import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.editConfig
import com.oddlyclever.kgit.internal.fetchMissing
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The repository's submodules, other repositories checked out inside its working tree at a commit it records, as
 * `git submodule` works with them. See [Repository.submodules].
 *
 * ```kotlin
 * repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true))
 * for (submodule in repository.submodules.list()) println(submodule)   // as `git submodule status` prints it
 * val library = repository.submodules.open("libs/library")
 * ```
 *
 * A submodule's repository is kept where git keeps it, in `.git/modules/<name>`, with a `.git` file in its folder that
 * says so, so git and kgit work with the same submodules and either can update what the other set up.
 *
 * What `.gitmodules` says is checked before anything is fetched or written, as git checks it, since anyone who can push
 * to the repository can write it: a name that could lead outside `.git/modules`, a path outside the working tree or
 * through a symbolic link, an address beginning with `-`, and an update mode that runs a command are each refused. kgit
 * fetches a submodule only from an `https://` address, one of SSH's when [GitNetwork.ssh] is given, or `http://` on this
 * machine, after resolving a relative one, `../library.git`, against the address of the repository's own remote, as git
 * resolves it. A local path and `file://` are refused by name.
 *
 * Checking out, merging, stashing and rebasing the repository never write inside a submodule: they record the commit
 * it should be at, and [update] then checks that commit out, as git leaves it to `git submodule update`.
 */
class Submodules internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val workTree: String?,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val files: RepositoryFiles,
    private val index: Index,
    private val network: GitNetwork?,
    private val depth: Int,
) {
    /**
     * Each submodule the index records, in order of path, with what `.gitmodules` and the repository's configuration
     * say of it and the commit checked out in it, as `git submodule status` lists them.
     *
     * A submodule `.gitmodules` does not name, which git refuses to work with, is listed by its path as its name, with
     * no address.
     *
     * @throws GitException [GitFailure.Unsupported] in a bare repository, which has no working tree to hold them;
     *   [GitFailure.Refused] when `.gitmodules` is a symbolic link, as git refuses it; and [GitFailure.Damaged] when it
     *   cannot be read as git's configuration.
     */
    suspend fun list(): List<Submodule> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules checked out")
        val config = index.currentConfig()
        found().map { it.describe(tree, config) }
    }

    /**
     * Initialises the submodules at [paths], or every one when none are given, as `git submodule init` does: each one's
     * address, from `.gitmodules` and resolved, goes into the repository's configuration as `submodule.<name>.url`, with
     * `submodule.<name>.active`, and so does an update mode `.gitmodules` sets. One initialised already is left as it is,
     * address and all, as git leaves it. Nothing is fetched. An update mode git does not take from `.gitmodules`, a
     * command among them, is refused, as git refuses it.
     *
     * @return the submodules initialised now.
     * @throws GitException [GitFailure.NotFound] for a path that is no submodule; [GitFailure.Refused] for a name, path
     *   or address git would refuse, or a submodule `.gitmodules` does not name; [GitFailure.Unsupported] for an address
     *   kgit does not fetch from. Each is found before anything is written.
     */
    suspend fun init(paths: List<String> = emptyList()): List<Submodule> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules to initialise")
        val writable = writable()
        val config = index.currentConfig()
        val chosen = chosen(paths)
        val wanted = chosen.filter { !isInitialized(config, it) }.map { found ->
            // An update mode is copied as git copies it, and one git would not take, a command among them, refused as git refuses it.
            found.module?.update?.takeIf { it != "rebase" && it != "merge" }?.let { Gitmodules.checkUpdate(found.name, it) }
            found to checked(found, config)
        }
        if (wanted.isEmpty()) return@withContext emptyList()
        val usesPatterns = config.all("submodule.active").isNotEmpty()
        writable.editConfig("$commonDirectory/config", limits) { text ->
            var edited = text
            for ((found, url) in wanted) {
                val module = found.module!!
                val present = Config.read(edited)
                val values = buildList {
                    if (!usesPatterns) add("active" to "true")
                    add("url" to url)
                    module.update?.let { add("update" to it) }
                }
                edited = ConfigText.addMissing(edited, "submodule", found.name, values) { present["submodule.${found.name}.$it"] != null || (it == "active" && present.boolean("submodule.${found.name}.active") != null) }
            }
            edited
        }
        val now = index.currentConfig()
        wanted.map { it.first.describe(tree, now) }
    }

    /**
     * Updates the submodules at [paths], or every one when none are given, as `git submodule update` does: each one
     * initialised is cloned where it has no repository yet, into `.git/modules/<name>`, fetched from when the commit
     * the repository records is not in it, and that commit is checked out in it, detached from any branch. One at that
     * commit already is left as it is. One not initialised is passed over, unless [SubmoduleUpdateOptions.init] asks for
     * it to be initialised first, and so is one whose update mode is `none`.
     *
     * An update mode of `rebase` rebases the submodule's branch onto the commit, and `merge` merges the commit into it,
     * as git's do; a submodule just cloned or brought back is checked out whatever its mode, as git's is.
     * [SubmoduleUpdateOptions.remote] takes the tip of the branch the submodule follows in place of the commit recorded,
     * and [SubmoduleUpdateOptions.depth] and [SubmoduleUpdateOptions.recommendShallow] clone it shallow.
     *
     * A submodule's own changes are kept where checking out allows it, and where it does not, the update stops with a
     * conflict, as checking out does: nothing in it is lost. A submodule cloned, or a repository left in `.git/modules`
     * by [deinit], is checked out into its folder, which must be empty or not there.
     *
     * Every submodule chosen is checked first, its name, path, address and update mode, and the update stops before
     * fetching or writing anything if one is refused.
     *
     * @param network how to reach the submodules' servers: the one the repository was opened with unless given.
     * @param progress told, with each submodule's path, as its objects arrive.
     * @return what was cloned or checked out, in order of path, the submodules inside a submodule after it with their
     *   whole paths when [SubmoduleUpdateOptions.recursive] asks for them.
     * @throws GitException as [init] does; [GitFailure.Refused] for an update mode that runs a command, which kgit
     *   never runs, and for a folder that is in the way; [GitFailure.Network] without a [network] where something has to
     *   be fetched; [GitFailure.Conflict] when a `rebase` or `merge` update stops at a conflict, left in the submodule; [GitFailure.NotFound] when the server does not
     *   have the commit recorded; [GitFailure.Conflict] when checking it out would lose work in the submodule; and the
     *   failures of [Repository.clone] and [Repository.fetch].
     */
    suspend fun update(
        paths: List<String> = emptyList(),
        options: SubmoduleUpdateOptions = SubmoduleUpdateOptions(),
        network: GitNetwork? = this.network,
        progress: ((String, TransferProgress) -> Unit)? = null,
    ): List<SubmoduleUpdate> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules to update")
        if (depth >= MOST_DEPTH) refused("Submodules are nested more than $MOST_DEPTH deep")
        val config = index.currentConfig()
        val chosen = chosen(paths)
        // Every one is checked before anything is fetched or written.
        val plans = ArrayList<Plan>()
        for (found in chosen) {
            if (found.recorded == null) refused("The submodule at ${found.path} has a conflict that is not resolved")
            val initialized = isInitialized(config, found)
            if (!initialized && !options.init) continue
            val module = found.module ?: refused("No submodule in .gitmodules is at ${found.path}")
            Gitmodules.checkName(found.name)
            Gitmodules.checkPath(found.path)
            // The address initialising it wrote, which may have been changed since; else the one .gitmodules gives.
            val url = config["submodule.${found.name}.url"]?.takeIf { initialized }?.also { Gitmodules.checkAddress(it) } ?: checked(found, config)
            // A command from .gitmodules is never run, as git never runs one from there either.
            val mode = config["submodule.${found.name}.update"] ?: module.update
            Gitmodules.checkUpdate(found.name, mode)
            checkNoLinks(tree, found.path)
            plans += Plan(found, url, initialise = !initialized, skip = mode == "none", mode = mode ?: "checkout", shallow = module.shallow == true)
        }
        if (plans.any { it.initialise }) init(plans.filter { it.initialise }.map { it.found.path })
        val done = ArrayList<SubmoduleUpdate>()
        for (plan in plans) {
            if (plan.skip) continue
            done += updateOne(tree, plan, options, network, progress)
        }
        done
    }

    /**
     * Fetches into the submodules that are checked out, as `git fetch --recurse-submodules` does after the repository's
     * own fetch: every one for [SubmoduleFetch.Yes], none for [SubmoduleFetch.No], and for [SubmoduleFetch.OnDemand]
     * only those whose commit [fetched] moved to, at the tip of a reference it updated, is not in the submodule yet.
     * Each submodule's own `submodule.<name>.fetchRecurseSubmodules` comes before [mode] when [mode] is not given.
     *
     * Where git looks at every new commit for a submodule that changed, kgit looks at the tips: a submodule that moved
     * and moved back between them is not fetched.
     *
     * @return the path of each submodule fetched into.
     */
    internal suspend fun fetchInto(fetched: FetchResult, mode: SubmoduleFetch?, network: GitNetwork?): List<String> {
        val tree = workTree ?: return emptyList()
        if (depth >= MOST_DEPTH) return emptyList()
        val config = index.currentConfig()
        val wanted = ArrayList<String>()
        for (found in found()) {
            val at = location(tree, found.path)
            if (storage.stat("$at/.git") == null) continue
            val own = config["submodule.${found.name}.fetchrecursesubmodules"]?.let(SubmoduleFetch::of)
            val chosen = mode ?: own ?: config["fetch.recursesubmodules"]?.let(SubmoduleFetch::of)
                ?: if (config.boolean("submodule.recurse") == true) SubmoduleFetch.Yes else SubmoduleFetch.OnDemand
            val go = when (chosen) {
                SubmoduleFetch.No -> false
                SubmoduleFetch.Yes -> true
                SubmoduleFetch.OnDemand -> {
                    val moved = fetched.updates.mapNotNull { update ->
                        // A pruned reference has nothing after.
                        val after = files.find(update.after ?: return@mapNotNull null, found.path)?.takeIf { it.mode == FileMode.Submodule }?.id
                        val before = update.before?.let { files.find(it, found.path) }?.id
                        after?.takeIf { it != before }
                    }
                    moved.isNotEmpty() && Repository.open(at, storage, limits, network, filters = index.filters.values.toList()).using { inner -> moved.any { !inner.objects.contains(it) } }
                }
            }
            if (!go) continue
            Repository.open(at, storage, limits, network, filters = index.filters.values.toList()).using { inner ->
                val head = inner.references.head()
                val remote = (head as? Head.Branch)?.let { inner.index.currentConfig()["branch.${it.shortName}.remote"] } ?: "origin"
                val result = inner.fetch(remote, network ?: unreachable("The submodule at ${found.path} cannot be fetched: the repository was opened without a GitNetwork"))
                wanted += found.path
                inner.submodules.deeper(depth + 1, network).fetchInto(result, mode, network).forEach { wanted += "${found.path}/$it" }
            }
        }
        return wanted
    }

    /**
     * Moves the git directory of each submodule that has one of its own in its folder, as a repository cloned there by
     * hand has, into `.git/modules/<name>`, and leaves a `.git` file in its place pointing to it, as
     * `git submodule absorbgitdirs` does. The submodule is then one [deinit] can take out of use and [update] can bring
     * back. A submodule already absorbed is left as it is.
     *
     * @param paths the submodules to absorb, by their paths; every one when empty.
     * @return the paths of the submodules absorbed.
     * @throws GitException [GitFailure.Refused] when `.git/modules` already has a repository by the submodule's name, or
     *   its name or path is one git refuses; [GitFailure.Unsupported] in a bare repository.
     */
    suspend fun absorbGitDirectories(paths: List<String> = emptyList()): List<String> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules to absorb")
        val writable = writable()
        val absorbed = ArrayList<String>()
        for (found in chosen(paths)) {
            val at = location(tree, found.path)
            if (storage.kind("$at/.git") != StorageKind.Directory) continue
            Gitmodules.checkName(found.name)
            Gitmodules.checkPath(found.path)
            checkNoLinks(tree, found.path)
            val moduleDirectory = "$gitDirectory/modules/${found.name}"
            if (storage.kind(moduleDirectory) != null) refused("$moduleDirectory is there already, and the submodule at ${found.path} cannot be absorbed into it")
            moveTree(writable, "$at/.git", moduleDirectory)
            writable.editConfig("$moduleDirectory/config", limits) { ConfigText.setValue(it, "core", "worktree", Paths.relative(moduleDirectory, at)) }
            writable.replace("$at/.git", "gitdir: ${Paths.relative(at, moduleDirectory)}\n".encodeToByteArray())
            absorbed += found.path
        }
        absorbed
    }

    /** Moves every file under [from] to the same place under [to], then removes what is left of [from]. */
    private suspend fun moveTree(writable: WritableGitStorage, from: String, to: String, depth: Int = 0) {
        if (depth > MOST_TREE_DEPTH) refused("$from is nested deeper than a git directory is")
        writable.makeDirectory(to)
        for (name in storage.list(from)) {
            when (storage.kind("$from/$name")) {
                StorageKind.Directory -> moveTree(writable, "$from/$name", "$to/$name", depth + 1)
                StorageKind.File -> writable.move("$from/$name", "$to/$name")
                else -> refused("$from/$name is a symbolic link or something else a git directory does not hold, and is not moved")
            }
        }
        writable.remove(from)
    }

    /**
     * Adds the repository at [url] as a submodule at [path], as `git submodule add` does: it is cloned into
     * `.git/modules/<name>` and checked out at its default branch, or [branch], which stays checked out; `.gitmodules`
     * gets its path and address as given, and [branch] if any; the repository's configuration gets its address resolved
     * and marks it active; and `.gitmodules` and the submodule's commit are staged. Nothing is committed.
     *
     * [url] may be relative, `../library.git`, and is then resolved against the address of the repository's remote, as
     * git resolves it, and written to `.gitmodules` as it was given.
     *
     * @param name what `.gitmodules` and `.git/modules` call it: [path] unless given.
     * @param network how to reach the server: the one the repository was opened with unless given.
     * @return the submodule as [list] then describes it.
     * @throws GitException [GitFailure.Refused] when [path] is in the index already, something is there that is not an
     *   empty folder, `.git/modules` has a repository by that name already, or the name, path or address is one git
     *   refuses; [GitFailure.Unsupported] for an address kgit does not fetch from; [GitFailure.Network] without a
     *   [network]; and the failures of [Repository.clone] and [Index.stage].
     */
    suspend fun add(
        url: String,
        path: String,
        name: String? = null,
        branch: String? = null,
        network: GitNetwork? = this.network,
        person: Person? = null,
        progress: ((TransferProgress) -> Unit)? = null,
    ): Submodule = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to add a submodule to")
        val writable = writable()
        val wanted = Gitmodules.checkPath(index.normal(path))
        val called = name ?: wanted
        Gitmodules.checkName(called)
        val config = index.currentConfig()
        val resolved = Gitmodules.resolve(url, remoteAddress(config))
        Gitmodules.checkAddress(url.takeIf { !it.startsWith("./") && !it.startsWith("../") } ?: resolved)
        Gitmodules.checkAddress(resolved)
        if (index.read().entries.any { it.pathText == wanted }) refused("$wanted is in the index already")
        if (modules().any { it.name == called }) refused("A submodule called $called is in .gitmodules already")
        checkNoLinks(tree, wanted)
        val at = location(tree, wanted)
        when (storage.kind(at)) {
            null -> {}
            StorageKind.Directory -> if (storage.list(at).isNotEmpty()) refused("$wanted is there already and is not an empty folder")
            else -> refused("$wanted is there already and is not an empty folder")
        }
        val moduleDirectory = "$gitDirectory/modules/$called"
        if (storage.kind(moduleDirectory) != null) refused("A repository for the submodule $called is in .git/modules already")
        val reachable = network ?: unreachable("The submodule cannot be fetched: the repository was opened without a GitNetwork")
        com.oddlyclever.kgit.internal.clone(resolved, at, reachable, writable, CloneOptions(branch = branch, person = person), limits, progress, separateGitDirectory = moduleDirectory)
        // Checked out as a clone is, at its branch, which stays checked out.
        Repository.open(at, storage, limits, reachable, filters = index.filters.values.toList()).using { inner ->
            when (val head = inner.references.head()) {
                is Head.Branch -> inner.checkout.switchTo(head.name.removePrefix("refs/heads/"))
                is Head.Detached -> inner.checkout.switchTo(head.id.toString())
                is Head.Unborn -> {
                    writable.removeAll(moduleDirectory)
                    for (entry in storage.list(at)) writable.removeAll("$at/$entry")
                    refused("The repository at ${Gitmodules.shown(url)} has no commits to add as a submodule")
                }
            }
        }
        val gitmodules = location(tree, ".gitmodules")
        val before = storage.readWhole(gitmodules, limits)?.decodeToString().orEmpty()
        val entry = ConfigWriter().apply {
            section("submodule", called)
            value("path", wanted)
            value("url", url)
            if (branch != null) value("branch", branch)
        }.bytes().decodeToString()
        writable.replace(gitmodules, (before + (if (before.isEmpty() || before.endsWith("\n")) "" else "\n") + entry).encodeToByteArray())
        writable.editConfig("$commonDirectory/config", limits) { text ->
            ConfigText.addMissing(ConfigText.removeSection(text, "submodule", called), "submodule", called, listOf("url" to resolved, "active" to "true")) { false }
        }
        index.stage(".gitmodules", wanted)
        found().first { it.path == wanted }.describe(tree, index.currentConfig())
    }

    /**
     * Takes the submodules at [paths] out of use, as `git submodule deinit` does: everything in each one's folder goes,
     * leaving the folder empty, and its section of the repository's configuration with it. Its repository in
     * `.git/modules` is kept, so [update] with [SubmoduleUpdateOptions.init] brings it back without fetching it again.
     * `.gitmodules` and the index are not changed.
     *
     * @param all whether to take every submodule out of use; [paths] must name some otherwise, as git requires `--all`.
     * @param force whether to go ahead when a submodule has changes of its own, committed nowhere, or files git does not
     *   track, which are then lost; without it, they are refused.
     * @throws GitException [GitFailure.Refused] for a submodule with changes, without [force], and for one whose folder
     *   holds its repository itself rather than a `.git` file, which would be lost; [GitFailure.NotFound] for a path
     *   that is no submodule; [GitFailure.Unsupported] in a bare repository.
     */
    suspend fun deinit(paths: List<String> = emptyList(), all: Boolean = false, force: Boolean = false): Unit = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules to take out of use")
        require(paths.isNotEmpty() || all) { "Name the submodules to take out of use, or ask for all of them" }
        val writable = writable()
        val chosen = chosen(if (all) emptyList() else paths)
        for (found in chosen) {
            Gitmodules.checkName(found.name)
            checkNoLinks(tree, found.path)
            val at = location(tree, found.path)
            when (storage.kind("$at/.git")) {
                null -> {}
                StorageKind.Directory -> refused("The submodule at ${found.path} holds its repository in its own folder, which taking it out of use would lose")
                else -> if (!force) {
                    val changed = Repository.open(at, storage, limits, filters = index.filters.values.toList()).using { inner ->
                        val status = inner.index.status(StatusOptions(untracked = true))
                        !status.isClean
                    }
                    if (changed) refused("The submodule at ${found.path} has changes of its own, which taking it out of use would lose")
                }
            }
        }
        for (found in chosen) {
            val at = location(tree, found.path)
            if (storage.kind(at) == StorageKind.Directory) for (entry in storage.list(at)) writable.removeAll("$at/$entry")
            writable.editConfig("$commonDirectory/config", limits) { ConfigText.removeSection(it, "submodule", found.name) }
        }
    }

    /**
     * The repository of the submodule at [path], checked out, with this repository's storage, limits and network: to
     * read it, change it or look at its own submodules. Close it when done.
     *
     * @throws GitException [GitFailure.NotFound] when no submodule is at [path] or it has no repository checked out.
     */
    suspend fun open(path: String): Repository = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no submodules checked out")
        val wanted = index.normal(path)
        val found = found().firstOrNull { it.path == wanted } ?: notFound("No submodule is at $wanted")
        checkNoLinks(tree, found.path)
        val at = location(tree, found.path)
        if (storage.kind("$at/.git") == null) notFound("The submodule at $wanted is not checked out")
        Repository.open(at, storage, limits, network, filters = index.filters.values.toList())
    }

    /** The submodule [path] names by `.gitmodules`, or null where it names none; used by status and differences. */
    internal suspend fun ignoreFor(path: String): String? {
        val module = modulesOrEmpty().firstOrNull { it.path == path } ?: return null
        val config = index.currentConfig()
        return config["submodule.${module.name}.ignore"] ?: module.ignore
    }

    private class Found(val path: String, val recorded: ObjectId?, val module: ModuleEntry?) {
        val name: String get() = module?.name ?: path
    }

    private class Plan(val found: Found, val url: String, val initialise: Boolean, val skip: Boolean, val mode: String, val shallow: Boolean)

    private suspend fun Found.describe(tree: String, config: Config): Submodule {
        val checkedOut = headAt(location(tree, path))
        val active = isActive(config, name, path)
        val state = when {
            recorded == null -> SubmoduleState.Conflicted
            checkedOut == null || !active -> SubmoduleState.NotCheckedOut
            checkedOut == recorded -> SubmoduleState.Current
            else -> SubmoduleState.Moved
        }
        return Submodule(name, path, module?.url, config["submodule.$name.url"], module?.branch, recorded, checkedOut, isInitialized(config, this), state)
    }

    /** Each submodule the index records: its commit, or null at a conflict, and what `.gitmodules` says of it. */
    private suspend fun found(): List<Found> {
        val entries = index.read().entries
        val modules = modules()
        val byPath = LinkedHashMap<String, ObjectId?>()
        val conflicted = entries.filter { it.stage != 0 }.groupBy { it.pathText }
        for (entry in entries) {
            val path = entry.pathText
            if (entry.stage == 0 && entry.fileMode == FileMode.Submodule) byPath[path] = entry.id
            else if (entry.stage != 0 && conflicted.getValue(path).any { it.fileMode == FileMode.Submodule }) byPath[path] = null
        }
        return byPath.keys.sorted().map { path -> Found(path, byPath[path], modules.firstOrNull { it.path == path }) }
    }

    private suspend fun chosen(paths: List<String>): List<Found> {
        val all = found()
        if (paths.isEmpty()) return all
        val wanted = paths.map { index.normal(it) }
        for (path in wanted) if (all.none { it.path == path || it.path.startsWith("$path/") || path.isEmpty() }) notFound("No submodule is at $path")
        return all.filter { found -> wanted.any { it.isEmpty() || found.path == it || found.path.startsWith("$it/") } }
    }

    /** The address [found] is to be fetched from, resolved and checked, with its name and path checked too. */
    private suspend fun checked(found: Found, config: Config): String {
        val module = found.module ?: refused("No submodule in .gitmodules is at ${found.path}")
        Gitmodules.checkName(found.name)
        Gitmodules.checkPath(found.path)
        val url = module.url ?: refused("The submodule ${found.name} has no address in .gitmodules")
        if (url.startsWith('-')) Gitmodules.checkAddress(url)
        val resolved = Gitmodules.resolve(url, remoteAddress(config))
        Gitmodules.checkAddress(resolved)
        return resolved
    }

    /** The address of the remote a relative submodule address is taken from: the branch's remote, or `origin`. */
    private suspend fun remoteAddress(config: Config): String? {
        val branch = (references.head() as? Head.Branch)?.name?.removePrefix("refs/heads/")
        val remote = branch?.let { config["branch.$it.remote"] }?.takeIf { it != "." } ?: "origin"
        return config["remote.$remote.url"]
    }

    /** Whether [found] is initialised: active, and with its address in the configuration, as `git submodule init` leaves it. */
    private fun isInitialized(config: Config, found: Found): Boolean =
        isActive(config, found.name, found.path) && config["submodule.${found.name}.url"] != null

    private fun isActive(config: Config, name: String, path: String): Boolean {
        config.boolean("submodule.$name.active")?.let { return it }
        val patterns = config.all("submodule.active").filterNotNull()
        if (patterns.isNotEmpty()) return Gitmodules.activeBy(patterns, path)
        return config["submodule.$name.url"] != null
    }

    /** What `.gitmodules` says: the working tree's, else the index's, else `HEAD`'s, as git reads it. */
    private suspend fun modules(): List<ModuleEntry> {
        workTree?.let { tree ->
            val at = location(tree, ".gitmodules")
            when (storage.stat(at)?.kind) {
                StorageKind.File -> return Gitmodules.parse(storage.readWhole(at, limits)?.decodeToString().orEmpty())
                StorageKind.SymbolicLink -> refused(".gitmodules is a symbolic link, which git refuses to read")
                null -> {}
                else -> return emptyList()
            }
        }
        index.read().entries.firstOrNull { it.stage == 0 && it.pathText == ".gitmodules" }?.let { entry ->
            if (entry.fileMode == FileMode.SymbolicLink) refused(".gitmodules is a symbolic link, which git refuses to read")
            return Gitmodules.parse((objects.read(entry.id) as? Blob)?.text() ?: return emptyList())
        }
        val head = (references.head() as? Head.Branch)?.id ?: (references.head() as? Head.Detached)?.id ?: return emptyList()
        val text = try {
            files.read(head, ".gitmodules").text()
        } catch (e: GitException) {
            if (e.failure == GitFailure.NotFound) return emptyList() else throw e
        }
        return Gitmodules.parse(text)
    }

    private suspend fun modulesOrEmpty(): List<ModuleEntry> = try {
        modules()
    } catch (_: GitException) {
        emptyList()
    }

    /** Refuses a path whose folders, or itself, include a symbolic link, which would lead a submodule anywhere. */
    private suspend fun checkNoLinks(tree: String, path: String) {
        var at = tree
        for (part in path.split('/')) {
            at = "$at/$part"
            when (storage.stat(at)?.kind) {
                null -> return
                StorageKind.SymbolicLink -> refused("The submodule path $path goes through a symbolic link, at ${at.removePrefix("$tree/")}")
                StorageKind.Directory -> {}
                else -> if (at != location(tree, path)) refused("The submodule path $path goes through a file, at ${at.removePrefix("$tree/")}")
            }
        }
    }

    /** The commit checked out in the repository at [at], or null when none is there. */
    private suspend fun headAt(at: String): ObjectId? {
        if (storage.stat("$at/.git") == null) return null
        return try {
            Repository.open(at, storage, limits, filters = index.filters.values.toList()).using { inner ->
                when (val head = inner.references.head()) {
                    is Head.Branch -> head.id
                    is Head.Detached -> head.id
                    is Head.Unborn -> null
                }
            }
        } catch (_: GitException) {
            null
        }
    }

    private suspend fun updateOne(tree: String, plan: Plan, options: SubmoduleUpdateOptions, given: GitNetwork?, progress: ((String, TransferProgress) -> Unit)?): List<SubmoduleUpdate> {
        // Only fetching needs to reach a server: a submodule that has what it is to check out is updated without one.
        val network by lazy { given ?: unreachable("The submodule at ${plan.found.path} cannot be fetched: the repository was opened without a GitNetwork") }
        val writable = writable()
        val found = plan.found
        val recorded = found.recorded!!
        val at = location(tree, found.path)
        val moduleDirectory = "$gitDirectory/modules/${found.name}"
        var cloned = false
        var reused = false
        if (storage.stat("$at/.git") == null) {
            when (storage.kind(at)) {
                null -> {}
                StorageKind.Directory -> if (storage.list(at).isNotEmpty()) refused("${found.path} is not empty, and the submodule cannot be checked out into it")
                else -> refused("${found.path} is there and is not a folder, and the submodule cannot be checked out into it")
            }
            if (storage.kind(moduleDirectory) == StorageKind.Directory && storage.list(moduleDirectory).isNotEmpty()) {
                // Taken out of use and brought back: its repository is there already, as git reuses it.
                if (storage.kind("$moduleDirectory/HEAD") == null) refused("$moduleDirectory is there and is not the submodule's repository")
                writable.makeDirectory(at)
                writable.editConfig("$moduleDirectory/config", limits) { ConfigText.setValue(it, "core", "worktree", Paths.relative(moduleDirectory, at)) }
                writable.replace("$at/.git", "gitdir: ${Paths.relative(at, moduleDirectory)}\n".encodeToByteArray())
                reused = true
            } else {
                // Shallow to the depth asked for, or to one commit where .gitmodules recommends it and that is asked for.
                val depth = options.depth?.let { Depth.Commits(it) } ?: if (options.recommendShallow && plan.shallow) Depth.Commits(1) else Depth.Whole
                com.oddlyclever.kgit.internal.clone(plan.url, at, network, writable, CloneOptions(person = options.person, depth = depth, contents = options.contents), limits, progress?.let { told -> { p: TransferProgress -> told(found.path, p) } }, separateGitDirectory = moduleDirectory)
                cloned = true
            }
        }
        val done = ArrayList<SubmoduleUpdate>()
        Repository.open(at, storage, limits, given, filters = index.filters.values.toList()).using { inner ->
            val head = inner.references.head()
            val before = if (cloned) null else when (head) {
                is Head.Branch -> head.id
                is Head.Detached -> head.id
                is Head.Unborn -> null
            }
            // With remote, the tip of the branch it follows, fetched first, in place of the commit recorded.
            val target = if (options.remote) remoteTip(inner, found, network, progress) else recorded
            if (!options.remote && !inner.objects.contains(recorded)) {
                val remote = (head as? Head.Branch)?.let { inner.index.currentConfig()["branch.${it.name.removePrefix("refs/heads/")}.remote"] } ?: "origin"
                inner.fetch(remote, network, progress = progress?.let { told -> { p: TransferProgress -> told(found.path, p) } })
                if (!inner.objects.contains(recorded)) {
                    // Not on any branch the server has: asked for by its id, as git asks.
                    val url = inner.index.currentConfig()["remote.$remote.url"] ?: notFound("The submodule at ${found.path} does not have $recorded, and has no remote $remote to fetch it from")
                    try {
                        fetchMissing(writable, "${inner.gitDirectory}/objects", network, url, listOf(recorded), limits, promisor = false)
                    } catch (e: GitException) {
                        if (e.failure == GitFailure.Network || e.failure == GitFailure.Credentials) throw e
                        notFound("The server of the submodule at ${found.path} does not have $recorded")
                    }
                }
            }
            val fresh = !inner.index.exists()
            if (cloned || fresh || reused || before != target) {
                // A submodule just cloned, or brought back, is checked out whatever its mode, as git does.
                val after = when (plan.mode.takeUnless { cloned || fresh || reused } ?: "checkout") {
                    "rebase" -> when (val result = inner.rebases.rebase(target.toString(), options = RebaseOptions(committer = options.person))) {
                        is RebaseResult.Stopped -> conflict("The submodule at ${found.path} could not be rebased onto $target: $result")
                        else -> inner.resolve("HEAD")
                    }
                    "merge" -> when (val result = inner.merges.merge(target.toString(), MergeOptions(committer = options.person))) {
                        is MergeResult.Conflicted -> conflict("The submodule at ${found.path} could not merge $target: ${result.conflicts.joinToString { it.path }}")
                        else -> inner.resolve("HEAD")
                    }
                    // Brought back into a folder left empty: every file written again, as nothing there can be lost.
                    else -> {
                        inner.checkout.switchTo(target.toString(), discardChanges = reused)
                        target
                    }
                }
                done += SubmoduleUpdate(found.path, found.name, if (reused) null else before, after, cloned)
            }
            if (options.recursive) {
                val nested = inner.submodules.deeper(depth + 1, given)
                for (update in nested.update(emptyList(), options, network, progress?.let { told -> { path: String, p: TransferProgress -> told("${found.path}/$path", p) } })) {
                    done += SubmoduleUpdate("${found.path}/${update.path}", update.name, update.before, update.after, update.cloned)
                }
            }
        }
        return done
    }

    /**
     * The tip of the branch the submodule follows, fetched first, as `git submodule update --remote` finds it:
     * `submodule.<name>.branch` from the configuration, then `.gitmodules`; `.` for the branch the repository has
     * checked out; and the remote's default branch when neither says.
     */
    private suspend fun remoteTip(inner: Repository, found: Found, network: GitNetwork, progress: ((String, TransferProgress) -> Unit)?): ObjectId {
        val head = inner.references.head()
        val remote = (head as? Head.Branch)?.let { inner.index.currentConfig()["branch.${it.shortName}.remote"] } ?: "origin"
        inner.fetch(remote, network, progress = progress?.let { told -> { p: TransferProgress -> told(found.path, p) } })
        val configured = index.currentConfig()["submodule.${found.name}.branch"] ?: found.module?.branch
        val branch = when (configured) {
            "." -> (references.head() as? Head.Branch)?.shortName ?: refused("The submodule at ${found.path} follows the branch checked out here, and HEAD is not on a branch")
            null -> inner.references.find("refs/remotes/$remote/HEAD")?.let { tip -> inner.references.remoteBranches().firstOrNull { it.name != "refs/remotes/$remote/HEAD" && it.name.startsWith("refs/remotes/$remote/") && it.id == tip.id }?.name?.removePrefix("refs/remotes/$remote/") }
                ?: "HEAD"
            else -> configured
        }
        return inner.references.find("refs/remotes/$remote/$branch")?.takeIf { it.name == "refs/remotes/$remote/$branch" }?.id
            ?: notFound("The submodule at ${found.path} follows $branch, which its remote $remote does not have")
    }

    /** These submodules, [depth] deep inside others, reached through [network]. */
    private fun deeper(depth: Int, network: GitNetwork?) =
        Submodules(storage, gitDirectory, commonDirectory, workTree, limits, objects, references, files, index, network, depth)

    private fun writable(): WritableGitStorage = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")

    private companion object {
        /** How deep submodules inside submodules are followed, as a guard against a loop of them. */
        const val MOST_DEPTH = 16

        /** How deep a git directory's folders go, as a guard when one is moved. */
        const val MOST_TREE_DEPTH = 64
    }
}

/** Runs [block] with this repository, and closes it afterwards. */
private suspend inline fun <T> Repository.using(block: (Repository) -> T): T = try {
    block(this)
} finally {
    close()
}

/** What [Submodules.update] does besides updating; see each. */
class SubmoduleUpdateOptions(
    /** Whether to initialise the submodules not initialised yet first, as `git submodule update --init` does. */
    val init: Boolean = false,
    /** Whether to update the submodules inside each submodule too, all the way down, as `--recursive` does. */
    val recursive: Boolean = false,
    /** Who the reflogs of a submodule cloned begin with, as [CloneOptions.person]; none are begun without one. */
    val person: Person? = null,
    /**
     * Whether to check out the tip of the branch each submodule follows, fetched first, in place of the commit the
     * repository records, as `--remote` does. The commit recorded is left for the application to stage.
     */
    val remote: Boolean = false,
    /** How many commits of history a submodule cloned gets, as `--depth` does: all unless given. */
    val depth: Int? = null,
    /** Whether a submodule `.gitmodules` marks `shallow = true` is cloned with one commit, as `--recommend-shallow` does. */
    val recommendShallow: Boolean = false,
    /**
     * When a submodule cloned gets its files' contents, as [CloneOptions.contents]: all at once unless given;
     * [Contents.WhenOpened] clones it partial, as `--filter=blob:none` does, fetching each file when it is first needed,
     * its checkout's included. Submodules inside it, with [recursive], are cloned the same way, as git's are.
     */
    val contents: Contents = Contents.All,
)

/** Which submodules a fetch fetches into as well, as `--recurse-submodules` and `fetch.recurseSubmodules` say. */
enum class SubmoduleFetch {
    /** Every submodule checked out. */
    Yes,

    /** Only those whose new commit is not in them yet: git's default. */
    OnDemand,

    /** None. */
    No;

    internal companion object {
        /** The setting's value as git reads it: a boolean or `on-demand`; null for one git would refuse. */
        fun of(text: String): SubmoduleFetch? = when (text.lowercase()) {
            "on-demand" -> OnDemand
            "true", "yes", "on", "1" -> Yes
            "false", "no", "off", "0", "" -> No
            else -> null
        }
    }
}

/** A submodule [Submodules.update] cloned or checked out at another commit. */
class SubmoduleUpdate internal constructor(
    /** From the top of the working tree updated, with the paths of the submodules it is inside. */
    val path: String,
    val name: String,
    /** The commit checked out before, or null when it was cloned or had none. */
    val before: ObjectId?,
    /** The commit checked out now: the one recorded. */
    val after: ObjectId,
    /** Whether it was cloned now. */
    val cloned: Boolean,
) {
    override fun toString(): String = "Submodule path '$path': checked out '$after'"
}

/** A submodule; see [Submodules.list]. */
class Submodule internal constructor(
    /** What `.gitmodules` calls it, and `.git/modules` keeps its repository by: its path, unless it says otherwise. */
    val name: String,
    /** Where it is, from the top of the working tree. */
    val path: String,
    /** Its address as `.gitmodules` writes it, a relative one too; null when `.gitmodules` gives none. */
    val url: String?,
    /** The address it is fetched from, resolved, as initialising it put it in the repository's configuration; null until then. */
    val configuredUrl: String?,
    /** The branch `.gitmodules` names for it, if any. kgit checks out the commit recorded, not this branch. */
    val branch: String?,
    /** The commit the repository records for it, in the index; null where it has a conflict. */
    val recorded: ObjectId?,
    /** The commit checked out in it, or null when it has no repository checked out. */
    val checkedOut: ObjectId?,
    /** Whether it is initialised: in use, as git judges it, with its address in the repository's configuration. */
    val initialized: Boolean,
    val state: SubmoduleState,
) {
    /** As `git submodule status` prints it, without the description of the commit at its end. */
    override fun toString(): String = "${state.letter}${(if (state == SubmoduleState.Moved) checkedOut else recorded) ?: "0".repeat(40)} $path"
}

/** Where a submodule stands; see [Submodule.state]. */
enum class SubmoduleState(internal val letter: Char) {
    /** Not checked out, or not initialised: git's `-`. */
    NotCheckedOut('-'),

    /** At the commit the repository records. */
    Current(' '),

    /** At another commit than the one recorded: git's `+`. */
    Moved('+'),

    /** With a conflict in the repository that is not resolved: git's `U`. */
    Conflicted('U'),
}
