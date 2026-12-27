package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.refused
import com.oddlyclever.kgit.unsupported

/**
 * An address of a repository on an SSH server, in either form git takes: `ssh://user@host:port/path`, whose parts may be
 * percent-encoded, and `user@host:path`, whose are not, and whose path may be from the user's own folder. A path that
 * begins `~` or `/~` is from a user's own folder in both.
 *
 * git is followed on what each means, and is stricter here on what is refused: a port that is not one, and a host or user
 * with a character a shell gives a meaning to, which a person's SSH settings may pass to one (CVE-2023-51385).
 */
internal class SshAddress private constructor(val user: String?, val host: String, val port: Int?, val path: String) {

    companion object {
        /** git also takes the last two, which mean the same. */
        private val schemes = listOf("ssh://", "git+ssh://", "ssh+git://")

        /** What git takes for the name of a program to fetch with, as in `ext::`, which kgit never runs. */
        private val helper = Regex("^[A-Za-z0-9+.-]+::")

        /** Whether [address] is one of SSH's, right or wrong. */
        fun isOne(address: String): Boolean = schemes.any(address::startsWith) || split(address) != null

        /**
         * The host's part and the path of `host:path`, or null where [address] is not in that form: a colon comes before
         * any `/`, and it is neither a URL, a Windows drive, nor what git runs a program for.
         */
        private fun split(address: String): Pair<String, String>? {
            if ("://" in address || helper.containsMatchIn(address)) return null
            // An address in brackets has colons of its own.
            val open = address.indexOf('[')
            val bracketed = open == 0 || (open > 0 && address[open - 1] == '@' && ':' !in address.substring(0, open))
            val colon = if (bracketed) address.indexOf("]:", open).let { if (it < 0) -1 else it + 1 } else address.indexOf(':')
            if (colon <= 0 || '/' in address.substring(0, colon)) return null
            if (colon == 1 && address[0].isLetter() && address.length > 2 && (address[2] == '/' || address[2] == '\\')) return null
            return address.substring(0, colon) to address.substring(colon + 1)
        }

        /** [address], which [isOne], in its parts; refused if one could mislead whatever connects to it. */
        fun parse(address: String): SshAddress {
            fun wrong(why: String): Nothing = unsupported("${shown(address)} $why")
            fun strange(why: String): Nothing = refused("${shown(address)} $why")

            val scheme = schemes.firstOrNull(address::startsWith)
            val (server, rest) = if (scheme != null) {
                val whole = decoded(address.substring(scheme.length))
                val slash = whole.indexOf('/')
                if (slash < 0) wrong("has no path")
                whole.substring(0, slash) to whole.substring(slash)
            } else {
                split(address) ?: wrong("is not one of SSH's")
            }
            if (address.any(::unprintable) || server.any(::unprintable) || rest.any(::unprintable)) strange("has a control character in it")

            var user: String? = null
            val open = server.indexOf('[')
            if (open == 0 || (open > 0 && server[open - 1] == '@')) {
                val close = server.indexOf(']', open)
                if (close < 0) wrong("has a bracket that is not closed")
                if (open > 0) user = server.substring(0, open - 1)
                var inside = server.substring(open + 1, close)
                if ('@' in inside) {
                    if (user != null) wrong("names two users")
                    user = inside.substringBeforeLast('@')
                    inside = inside.substringAfterLast('@')
                }
                val after = server.substring(close + 1)
                if (after.isNotEmpty() && !after.startsWith(':')) wrong("has something between its host and its port")
                val port = after.removePrefix(":")
                // Around a host, brackets hold the port too: `[host:2222]:path`.
                if (port.isEmpty()) return checked(user, hostOf(inside), portOf(inside), rest, ::wrong, ::strange)
                return checked(user, inside, port, rest, ::wrong, ::strange)
            }
            if ('@' in server) user = server.substringBeforeLast('@')
            val at = server.substringAfterLast('@')
            return checked(user, hostOf(at), portOf(at), rest, ::wrong, ::strange)
        }

        /** With one colon, a host and its port; with more, an IPv6 address. */
        private fun hostOf(at: String) = if (at.count { it == ':' } == 1) at.substringBefore(':') else at

        private fun portOf(at: String) = if (at.count { it == ':' } == 1) at.substringAfter(':') else ""

        private fun checked(user: String?, host: String, port: String, rest: String, wrong: (String) -> Nothing, strange: (String) -> Nothing): SshAddress {
            if (host.isEmpty()) wrong("has no host")
            // What begins with - would be an option to a program given it (CVE-2017-1000117).
            if (host.startsWith('-')) strange("has a host that begins with -, which git refuses")
            if (host.any { !it.isLetterOrDigit() && it !in "._-" && !(it in ":%" && host.count { c -> c == ':' } > 1) }) strange("has a character in its host that no host has")
            val number = if (port.isEmpty()) null else port.toIntOrNull()?.takeIf { it in 1..65535 && port.all { c -> c in '0'..'9' } } ?: wrong("has a port that is not one")
            if (user != null) {
                if (user.isEmpty()) wrong("has an empty user name")
                if (user.startsWith('-')) strange("has a user name that begins with -, which git refuses")
                if (':' in user) wrong("has a password in it, which kgit does not keep or send")
                if (user.any { it.isWhitespace() || it in "'`\"\$;&<>|(){}" } || user.endsWith('\\')) strange("has a character in its user name that a shell gives a meaning to")
            }
            val path = if (rest.startsWith("/~")) rest.substring(1) else rest
            if (path.isEmpty()) wrong("has no path")
            if (path.startsWith('-')) strange("has a path that begins with -, which git refuses")
            return SshAddress(user, host, number, path)
        }

        /** [text] with each `%` and two hexadecimal digits as the byte they name, as git decodes it: anything else is as it is. */
        private fun decoded(text: String): String {
            if ('%' !in text) return text
            val bytes = text.encodeToByteArray()
            val out = ByteArray(bytes.size)
            var size = 0
            var i = 0
            while (i < bytes.size) {
                val byte = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) {
                    val high = bytes[i + 1].toInt().toChar().digitToIntOrNull(16)
                    val low = bytes[i + 2].toInt().toChar().digitToIntOrNull(16)
                    if (high != null && low != null) (high shl 4 or low).toByte() else null
                } else {
                    null
                }
                out[size++] = byte ?: bytes[i]
                i += if (byte == null) 1 else 3
            }
            return out.decodeToString(0, size)
        }

        /** A control character, or what stands for bytes that are not text. */
        private fun unprintable(char: Char) = char.isISOControl() || char == '\uFFFD'

        /** [address] as it may appear in an error: without the password it should not have, or what would upset a terminal. */
        fun shown(address: String): String {
            val server = schemes.firstOrNull(address::startsWith)?.let { address.substring(it.length).substringBefore('/') }.orEmpty()
            if (':' in server.substringBeforeLast('@', "")) return "the address given"
            return address.take(PacketReader.MOST_SHOWN).map { if (unprintable(it)) '?' else it }.joinToString("")
        }

        /** [text] as one word of a shell's command, as git quotes it. */
        fun quoted(text: String): String = "'" + text.replace("'", "'\\''").replace("!", "'\\!'") + "'"
    }
}
