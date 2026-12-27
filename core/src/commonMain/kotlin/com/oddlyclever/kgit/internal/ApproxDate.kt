package com.oddlyclever.kgit.internal

/**
 * The common forms of git's dates, as its `approxidate` reads them in `@{...}`, written from git's documentation and
 * checked against `git rev-parse`:
 * - `@<seconds> <zone>`;
 * - ISO 8601, `2023-11-14`, `2023-11-14 12:30`, `2023-11-14T12:30:45Z` or with `+0100`;
 * - RFC 2822, `Tue, 14 Nov 2023 22:13:20 +0000`;
 * - `now`, `yesterday`, `noon`, `midnight` and `tea`, the last three the most recent such hour;
 * - `N <unit>` with or without `ago`, its words joined by spaces or dots, units from seconds to years; and a run of
 *   these, `1 day 2 hours ago`;
 * - weekdays counted back, `last friday` or `2 fridays ago`, the n-th one before today, a week back for today's own;
 *   a weekday with no count is passed over, as git passes over it;
 * - month names, with a day and a year where given, `march 3`, `3 march 2025` or `2025 march 3`: a month later in
 *   the year than now's, with no year, is last year's, as git takes it;
 * - a time of day, `10:30`, `10:30:15`, `10am` or `5pm`, on the day the rest names, with `at` allowed before it.
 *
 * A name is matched by its first three letters or more, `fri`, `thurs` or `sept`, as git matches it, and a weekday may
 * be plural.
 *
 * Times with no zone are taken as UTC, where git takes them as local time: common Kotlin has no time zones. A part of
 * the date missing, as the time in `2023-11-14`, is taken from now, as git takes it. Anything else is not guessed: the
 * answer is null.
 */
internal object ApproxDate {
    private const val DAY = 86_400L
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val UNITS = mapOf("second" to 1L, "minute" to 60L, "hour" to 3_600L, "day" to DAY, "week" to 7 * DAY)
    private val ISO = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})(?:[T ](\d{1,2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?)?\s*(Z|[+-]\d{2}:?\d{2})?$""", RegexOption.IGNORE_CASE)
    private val RFC = Regex("""^(?:[A-Za-z]{3},?\s+)?(\d{1,2})\s+([A-Za-z]{3})[A-Za-z]*\s+(\d{4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([+-]\d{4}|Z|GMT|UTC)?$""")
    private val MONTH_NAMES = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    /** From Sunday, as days since 1970-01-01, a Thursday, count with 4 added. */
    private val WEEKDAY_NAMES = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
    private val CLOCK = Regex("""^(\d{1,2}):(\d{2})(?::(\d{2}))?(am|pm)?$""")
    private val MERIDIEM = Regex("""^(\d{1,2})(am|pm)$""")
    private val RAW = Regex("""^@(\d+)(?:\s+[+-]\d{4})?$""")

    /** The time [text] names, in seconds since 1970, with [now] the current time; null for one kgit does not read. */
    fun parse(text: String, now: Long): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        RAW.matchEntire(trimmed)?.let { return it.groupValues[1].toLongOrNull() }
        ISO.matchEntire(trimmed)?.let { m ->
            val (y, mo, d) = Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            if (mo !in 1..12 || d !in 1..31) return null
            val timeOfDay = if (m.groupValues[4].isEmpty()) now.mod(DAY) else m.groupValues[4].toLong() * 3_600 + m.groupValues[5].toLong() * 60 + (m.groupValues[6].toLongOrNull() ?: 0)
            return daysFromCivil(y, mo, d) * DAY + timeOfDay - zone(m.groupValues[7])
        }
        RFC.matchEntire(trimmed)?.let { m ->
            val month = MONTHS.indexOf(m.groupValues[2].lowercase()).takeIf { it >= 0 } ?: return null
            val time = m.groupValues[4].toLong() * 3_600 + m.groupValues[5].toLong() * 60 + (m.groupValues[6].toLongOrNull() ?: 0)
            return daysFromCivil(m.groupValues[3].toInt(), month + 1, m.groupValues[1].toInt()) * DAY + time - zone(m.groupValues[7])
        }
        return relative(trimmed, now)
    }

    /** `yesterday`, `noon`, `3 days ago`, `last friday`, `march 3 10am` and the like, applied in order to [now]. */
    private fun relative(text: String, now: Long): Long? {
        val words = text.lowercase().split(' ', '.', ',', '\t').filter { it.isNotEmpty() && it != "at" }.toMutableList()
        var touched = false
        // A time of day, wherever it is, set on the day the rest names.
        var timeOfDay: Long? = null
        for (i in words.indices.reversed()) {
            val time = timeOf(words[i]) ?: continue
            if (timeOfDay != null) return null
            timeOfDay = time
            words.removeAt(i)
        }
        // A month, with the day and year written beside it.
        var at = now
        val monthAt = words.indexOfFirst { unitOf(it) == null && nameIndex(it, MONTH_NAMES) != null }
        if (monthAt >= 0) {
            val month = nameIndex(words[monthAt], MONTH_NAMES)!! + 1
            var day: Int? = null
            var year: Int? = null
            for (i in words.indices.reversed()) {
                val n = words[i].toIntOrNull() ?: continue
                when {
                    words[i].length == 4 && year == null -> { year = n; words.removeAt(i) }
                    n in 1..31 && day == null && (i == monthAt - 1 || i == monthAt + 1 || i == monthAt + 2 && year != null) -> { day = n; words.removeAt(i) }
                }
            }
            words.remove(words.first { unitOf(it) == null && nameIndex(it, MONTH_NAMES) != null })
            val (nowYear, nowMonth, nowDay) = civilFromDays(now.floorDiv(DAY))
            val y = year ?: if (month > nowMonth) nowYear - 1 else nowYear
            at = daysFromCivil(y, month, day ?: nowDay) * DAY + now.mod(DAY)
            touched = true
        }
        var number: Long? = null
        for (word in words) {
            val weekday = if (unitOf(word) == null) nameIndex(word, WEEKDAY_NAMES) else null
            val n = word.toLongOrNull()
            if (n != null) {
                if (number != null) return null
                number = n
                continue
            }
            val unit = unitOf(word)
            when {
                unit != null -> {
                    val count = number ?: return null
                    at = when (unit) {
                        "month" -> addMonths(at, -count)
                        "year" -> addMonths(at, -count * 12)
                        else -> at - count * UNITS.getValue(unit)
                    }
                    number = null
                    touched = true
                }
                weekday != null -> {
                    // The n-th such day before today: a week back for today's own, as git counts.
                    val count = number
                    if (count != null) {
                        val today = (at.floorDiv(DAY) + 4).mod(7L).toInt()
                        var back = (today - weekday).mod(7)
                        if (back == 0) back = 7
                        at -= (back + 7 * (count - 1)) * DAY
                        number = null
                    }
                    touched = true
                }
                word == "last" -> {
                    if (number != null) return null
                    number = 1
                }
                number != null -> return null
                word == "ago" -> {}
                word == "now" -> touched = true
                word == "yesterday" -> {
                    at -= DAY
                    touched = true
                }
                // On a day a month names, the hour of that day; otherwise the most recent such hour.
                word == "noon" || word == "midnight" || word == "tea" -> {
                    val hour = when (word) { "noon" -> 12; "midnight" -> 0; else -> 17 }
                    if (monthAt >= 0) timeOfDay = timeOfDay ?: hour * 3_600L else at = lastHour(at, hour)
                    touched = true
                }
                else -> return null
            }
        }
        if (timeOfDay != null) {
            at = at.floorDiv(DAY) * DAY + timeOfDay
            touched = true
        }
        return at.takeIf { touched && number == null }
    }

    /** Seconds into the day of `10:30`, `10:30:15`, `10am` or `12pm`; null for another word. */
    private fun timeOf(word: String): Long? {
        CLOCK.matchEntire(word)?.let { m ->
            val (h, min) = m.groupValues[1].toInt() to m.groupValues[2].toInt()
            val sec = m.groupValues[3].toIntOrNull() ?: 0
            if (h > 23 || min > 59 || sec > 59) return null
            val hour = when (m.groupValues[4]) {
                "" -> h
                else -> if (h !in 1..12) return null else h % 12 + if (m.groupValues[4] == "pm") 12 else 0
            }
            return hour * 3_600L + min * 60 + sec
        }
        MERIDIEM.matchEntire(word)?.let { m ->
            val h = m.groupValues[1].toInt()
            if (h !in 1..12) return null
            val hour = h % 12 + if (m.groupValues[2] == "pm") 12 else 0
            return hour * 3_600L
        }
        return null
    }

    /** Which of [names] [word] is, by three letters or more in common from its start; null for none. */
    private fun nameIndex(word: String, names: List<String>): Int? {
        if (word.length < 3 || !word.all { it in 'a'..'z' }) return null
        return names.indexOfFirst { name -> word.commonPrefixWith(name).length >= 3 }.takeIf { it >= 0 }
    }

    /** The unit [word] names, singular or plural, as git matches them; null for another word. */
    private fun unitOf(word: String): String? {
        for (unit in UNITS.keys + listOf("month", "year")) if (word == unit || word == "${unit}s") return unit
        return null
    }

    /** The most recent [hour] o'clock at or before [at]: today's, or yesterday's when [at] is earlier in the day. */
    private fun lastHour(at: Long, hour: Int): Long {
        val day = at.floorDiv(DAY)
        val since = at.mod(DAY)
        return (if (since < hour * 3_600L) day - 1 else day) * DAY + hour * 3_600L
    }

    /** [at] moved by [months] on the calendar, the day of the month kept and running over as git's `mktime` does. */
    private fun addMonths(at: Long, months: Long): Long {
        val days = at.floorDiv(DAY)
        val (y, m, d) = civilFromDays(days)
        val total = y.toLong() * 12 + (m - 1) + months
        val year = total.floorDiv(12).toInt()
        val month = total.mod(12L).toInt() + 1
        return (daysFromCivil(year, month, 1) + (d - 1)) * DAY + at.mod(DAY)
    }

    /** Seconds east of UTC for `+0100`, `-05:30`, `Z` or nothing. */
    private fun zone(text: String): Long {
        if (text.isEmpty() || text.equals("Z", true) || text == "GMT" || text == "UTC") return 0
        val digits = text.substring(1).replace(":", "")
        val seconds = digits.substring(0, 2).toLong() * 3_600 + digits.substring(2, 4).toLong() * 60
        return if (text[0] == '-') -seconds else seconds
    }

    /** Days since 1970-01-01 of a date in the proleptic Gregorian calendar. */
    internal fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = y.floorDiv(400)
        val yearOfEra = y - era * 400
        val monthIndex = (month + 9) % 12
        val dayOfYear = (153 * monthIndex + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    /** The year, month and day of [days] since 1970-01-01. */
    internal fun civilFromDays(days: Long): Triple<Int, Int, Int> {
        val z = days + 719_468
        val era = z.floorDiv(146_097)
        val dayOfEra = z - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthIndex = (5 * dayOfYear + 2) / 153
        val day = (dayOfYear - (153 * monthIndex + 2) / 5 + 1).toInt()
        val month = (if (monthIndex < 10) monthIndex + 3 else monthIndex - 9).toInt()
        val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
        return Triple(year, month, day)
    }
}
