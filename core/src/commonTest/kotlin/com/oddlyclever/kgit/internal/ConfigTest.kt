package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConfigTest {
    @Test
    fun as_git_reads_it() {
        // Each of these was checked with `git config -f`.
        val config = Config.read(
            """
            ; a comment
            [core] bare = false # on the line of its section
            	FileMode
            	Name =   spaces  inside   ; and after
            	quoted = "  kept ; whole " tail
            	escaped = a\tb\\c\"d\
            e
            	empty =
            [Remote "Origin \"x\\y"]
            	url = https://example.com/#fragment
            [branch.Old]
            	merge = one
            	merge = two
            """.trimIndent().replace("\n", "\r\n"),
        )
        assertEquals("false", config["core.bare"])
        assertEquals(true, config.boolean("core.filemode"))
        assertEquals("spaces  inside", config["core.name"])
        assertEquals("  kept ; whole  tail", config["core.quoted"])
        assertEquals("a\tb\\c\"de", config["core.escaped"])
        assertEquals("", config["core.empty"])
        assertEquals("https://example.com/", config["remote.Origin \"x\\y.url"])
        assertEquals("two", config["branch.old.merge"])
        assertNull(config["core.none"])
    }

    @Test
    fun yes_and_no() {
        val config = Config.read("[a]\nb = Yes\nc = off\nd = 1\ne = 0\nf =\ng = perhaps\n")
        assertEquals(listOf(true, false, true, false, false), listOf("b", "c", "d", "e", "f").map { config.boolean("a.$it") })
        assertNull(config.boolean("a.z"))
        assertFailsWith<GitException> { config.boolean("a.g") }
    }

    @Test
    fun malformed() {
        for (text in listOf("[", "[a", "[a \"b]", "[a] = b", "b = c", "[a]\nb = \"c", "[a]\nb = \\q", "[a]\n1 = 2", "[]", "[a]\nb c")) {
            assertFailsWith<GitException>(text) { Config.read(text) }
        }
    }
}
