package com.oddlyclever.kgit.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days

/**
 * Ages in `gc.pruneExpire` and `gc.reflogExpire` with a minus sign. git's date reading passes over the sign, so
 * `-1.days.ago` is a day ago, as `git prune --expire=-1.days.ago` and `git reflog expire` with `-1.days.ago` show: never
 * a moment in the future, which would expire everything, new objects and entries included.
 */
class ExpiryAgesTest {
    @Test
    fun a_minus_sign_is_passed_over_as_git_passes_over_it() {
        assertEquals(1.days, Repacking.expiryOf("-1.days.ago"))
        assertEquals(14.days, Repacking.expiryOf("-2 weeks ago"))
        val now = 1_800_000_000L
        assertEquals(now - 90 * 86_400L, ReflogExpiry.momentOf("-90.days.ago", now))
        assertEquals(now - 30 * 86_400L, ReflogExpiry.momentOf("-30.days", now))
    }
}
