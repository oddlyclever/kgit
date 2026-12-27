package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.FilteredRepository
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The settings LFS goes by: the repository's own configuration, and under it `.lfsconfig`, which comes with the files,
 * from whoever wrote them, and so counts only for the settings `git-lfs` takes from it.
 */
internal class LfsSettings private constructor(private val own: Map<String, String>, private val shared: Map<String, String>) {
    operator fun get(key: String): String? = (own[key] ?: shared[key]?.takeIf { isShared(key) })?.trim()?.takeIf(String::isNotEmpty)

    /** A list of patterns, separated by commas. */
    fun patterns(key: String): List<String> = this[key]?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

    fun isOn(key: String): Boolean = this[key]?.lowercase() in setOf("true", "yes", "on", "1")

    /** How many times in a row a transfer is tried again, eight unless `lfs.transfer.maxretries` says. */
    val retries: Int get() = this["lfs.transfer.maxretries"]?.toIntOrNull()?.takeIf { it >= 1 } ?: 8

    /** The longest wait before one, ten seconds unless `lfs.transfer.maxretrydelay` says. */
    val longestWait: Duration get() = (this["lfs.transfer.maxretrydelay"]?.toIntOrNull()?.takeIf { it >= 0 } ?: 10).seconds

    private val remotes: List<String> = own.keys.filter { it.startsWith("remote.") && it.endsWith(".url") }.map { it.removePrefix("remote.").removeSuffix(".url") }

    /** The remote files come from: the one the branch checked out follows, `remote.lfsdefault`, the only one, or `origin`. */
    fun remote(branch: String?): String =
        branch?.let { own["branch.${it.removePrefix("refs/heads/")}.remote"] } ?: own["remote.lfsdefault"] ?: remotes.singleOrNull() ?: "origin"

    /**
     * Where the LFS server is for [remote], as `git-lfs` finds it: what a setting names, or else worked out from the
     * remote's own address, with whether it was. Null when the remote has no address.
     */
    fun server(direction: LfsDirection, remote: String): Pair<String, Boolean>? {
        val upload = direction == LfsDirection.Upload
        val named = (if (upload) this["lfs.pushurl"] else null) ?: this["lfs.url"]
            ?: (if (upload) this["remote.$remote.lfspushurl"] else null) ?: this["remote.$remote.lfsurl"]
        if (named != null) return named to false
        return ((if (upload) own["remote.$remote.pushurl"] else null) ?: own["remote.$remote.url"])?.let { it to true }
    }

    companion object {
        private val sharedKeys = setOf("lfs.url", "lfs.pushurl", "lfs.fetchinclude", "lfs.fetchexclude", "lfs.allowincompletepush")

        private fun isShared(key: String) = key in sharedKeys || key.startsWith("remote.") && (key.endsWith(".lfsurl") || key.endsWith(".lfspushurl"))

        /** The settings of [repository], with [shared], the contents of its `.lfsconfig` where it has one. */
        suspend fun of(repository: FilteredRepository, shared: ByteArray?): LfsSettings =
            LfsSettings(repository.settings(), shared?.let(repository::settingsIn).orEmpty())
    }
}
