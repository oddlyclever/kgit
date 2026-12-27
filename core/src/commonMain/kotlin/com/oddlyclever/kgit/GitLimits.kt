package com.oddlyclever.kgit

/**
 * How much a repository is allowed to cost to read, and a server to answer.
 *
 * A repository or a server may be anyone's, and can claim sizes and nest things to exhaust whoever reads it. Going past a limit
 * is a [GitException] whose failure is [GitFailure.TooLarge], before the memory is used.
 *
 * @property maxObjectBytes the largest object, or other file of the repository read whole, in bytes: 128 MiB unless
 *   set. A file in a commit is one object, and reading it holds about twice its size for a moment.
 * @property maxDeltaDepth how many deltas an object may be stored as, each over the one before. git itself writes 50 at
 *   most unless told otherwise, and never more than 4095.
 * @property maxTagDepth how many tags may stand between a tag and what it finally names.
 * @property cacheBytes how much of the repository's packs is kept in memory between reads, so neighbouring objects are
 *   not read and rebuilt again: 16 MiB unless set. Not a limit on the repository, and never an error.
 * @property maxObjectCount how many objects a server may send in one clone or fetch: 50 million unless set. Each costs
 *   kgit about 50 bytes of memory until they are all stored.
 * @property maxReferences how many branches, tags and other references a server may list: a million unless set.
 */
class GitLimits(
    val maxObjectBytes: Int = 128 * 1024 * 1024,
    val maxDeltaDepth: Int = 4095,
    val maxTagDepth: Int = 32,
    val cacheBytes: Int = 16 * 1024 * 1024,
    val maxObjectCount: Int = 50_000_000,
    val maxReferences: Int = 1_000_000,
) {
    init {
        require(maxObjectCount > 0) { "maxObjectCount is $maxObjectCount" }
        require(maxReferences > 0) { "maxReferences is $maxReferences" }
        require(maxObjectBytes in 1..Int.MAX_VALUE - 1024) { "maxObjectBytes is $maxObjectBytes" }
        require(maxDeltaDepth > 0) { "maxDeltaDepth is $maxDeltaDepth" }
        require(maxTagDepth > 0) { "maxTagDepth is $maxTagDepth" }
        require(cacheBytes >= 0) { "cacheBytes is $cacheBytes" }
    }
}
