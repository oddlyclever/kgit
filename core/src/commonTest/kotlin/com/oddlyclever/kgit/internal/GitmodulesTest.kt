package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitmodulesTest {
    private fun failure(block: () -> Unit): GitFailure = assertFailsWith<GitException> { block() }.failure

    @Test
    fun read_as_git_reads_it() {
        val modules = Gitmodules.parse(
            """
            [submodule "libs/one"]
            	path = libs/one
            	url = ../one.git
            [submodule "with.dots.in.it"]
            	path = two
            	url = https://example.com/acme/two.git
            	branch = stable
            	update = none
            	ignore = dirty
            [core]
            	bare = false
            """.trimIndent(),
        )
        assertEquals(listOf("libs/one", "with.dots.in.it"), modules.map { it.name })
        assertEquals("two", modules[1].path)
        assertEquals("stable", modules[1].branch)
        assertEquals("none", modules[1].update)
        assertEquals("dirty", modules[1].ignore)
        assertEquals("../one.git", modules[0].url)
    }

    @Test
    fun names_git_refuses() {
        for (name in listOf("", "..", "../x", "a/../b", "a\\..\\b", "x/..")) assertEquals(GitFailure.Refused, failure { Gitmodules.checkName(name) }, name)
        for (name in listOf("a", "a/b", "..a", "a..", "a/.../b")) Gitmodules.checkName(name)
    }

    @Test
    fun paths_git_refuses() {
        for (path in listOf("", "/abs", "C:/x", "a//b", "./a", "a/./b", "a/../b", "..", ".git", "a/.GIT/b", "a/.git./b", "a\\b", "con/x", "a/")) {
            assertEquals(GitFailure.Refused, failure { Gitmodules.checkPath(path) }, path)
        }
        assertEquals("libs/one", Gitmodules.checkPath("libs/one"))
        assertEquals("a/.gitx", Gitmodules.checkPath("a/.gitx"))
    }

    @Test
    fun relative_addresses_as_git_resolves_them() {
        val base = "https://example.com/acme/app.git"
        assertEquals("https://example.com/acme/lib.git", Gitmodules.resolve("../lib.git", base))
        assertEquals("https://example.com/acme/app.git/lib.git", Gitmodules.resolve("./lib.git", base))
        assertEquals("https://example.com/other/lib", Gitmodules.resolve("../../other/lib/", base))
        assertEquals("https://example.com/acme/lib.git", Gitmodules.resolve("./../lib.git", "$base/"))
        assertEquals("https://example.com/x", Gitmodules.resolve("../../x", base))
        assertEquals(GitFailure.Refused, failure { Gitmodules.resolve("../../../x", base) })
        assertEquals(GitFailure.Refused, failure { Gitmodules.resolve("../lib.git", null) })
        assertEquals(GitFailure.Refused, failure { Gitmodules.resolve("../lib.git", "/srv/git/app.git") })
        assertEquals("https://elsewhere.example.com/lib.git", Gitmodules.resolve("https://elsewhere.example.com/lib.git", base))
    }

    @Test
    fun relative_addresses_from_ssh_as_git_resolves_them() {
        for ((base, url, expected) in listOf(
            Triple("git@example.com:acme/app.git", "../lib.git", "git@example.com:acme/lib.git"),
            Triple("git@example.com:acme/app.git", "./lib.git", "git@example.com:acme/app.git/lib.git"),
            Triple("git@example.com:acme/app.git", "../../lib.git", "git@example.com:lib.git"),
            Triple("example.com:app.git", "../lib.git", "example.com:lib.git"),
            Triple("example.com:/srv/app.git", "../lib.git", "example.com:/srv/lib.git"),
            Triple("example.com:/srv/app.git", "../../lib.git", "example.com:/lib.git"),
            Triple("example.com:~/app.git", "../lib.git", "example.com:~/lib.git"),
            Triple("git@example.com:acme/app.git/", "../lib.git/", "git@example.com:acme/lib.git"),
            Triple("[example.com:22]:app.git", "../lib.git", "[example.com:22]:lib.git"),
            Triple("[::1]:acme/app.git", "../lib.git", "[::1]:acme/lib.git"),
            Triple("ssh://git@example.com:22/acme/app.git", "../../lib.git", "ssh://git@example.com:22/lib.git"),
            Triple("ssh://git@example.com/~/app.git", "../lib.git", "ssh://git@example.com/~/lib.git"),
        )) assertEquals(expected, Gitmodules.resolve(url, base), "$base and $url")
        assertEquals(GitFailure.Refused, failure { Gitmodules.resolve("../../../lib.git", "git@example.com:acme/app.git") })
    }

    @Test
    fun addresses_kgit_fetches_from() {
        Gitmodules.checkAddress("https://example.com/acme/lib.git")
        Gitmodules.checkAddress("http://localhost:8765/git/lib.git")
        Gitmodules.checkAddress("ssh://git@example.com/acme/lib.git")
        Gitmodules.checkAddress("git@example.com:acme/lib.git")
        for (url in listOf("ssh://-oProxyCommand=x/lib.git", "-x@example.com:lib.git", "git@example.com:-lib.git", "ssh://a%20b@example.com/x", "ssh://example.com/%0ax")) {
            assertEquals(GitFailure.Refused, failure { Gitmodules.checkAddress(url) }, url)
        }
        assertEquals(GitFailure.Refused, failure { Gitmodules.checkAddress("-uhttps://example.com/x") })
        assertEquals(GitFailure.Refused, failure { Gitmodules.checkAddress("https://example.com/x\ny") })
        for (url in listOf("/srv/git/lib.git", "file:///srv/git/lib.git", "C:/srv/lib.git", "http://example.com/lib.git", "ext::sh -c touch% owned", "lib")) {
            assertEquals(GitFailure.Unsupported, failure { Gitmodules.checkAddress(url) }, url)
        }
    }

    @Test
    fun update_modes() {
        for (mode in listOf(null, "checkout", "none", "rebase", "merge")) Gitmodules.checkUpdate("x", mode)
        assertEquals(GitFailure.Refused, failure { Gitmodules.checkUpdate("x", "!touch owned") })
        assertEquals(GitFailure.Refused, failure { Gitmodules.checkUpdate("x", "sideways") })
    }

    @Test
    fun active_by_pathspec() {
        assertTrue(Gitmodules.activeBy(listOf("."), "libs/one"))
        assertTrue(Gitmodules.activeBy(listOf("libs"), "libs/one"))
        assertTrue(Gitmodules.activeBy(listOf("libs/*"), "libs/one"))
        assertFalse(Gitmodules.activeBy(listOf("other"), "libs/one"))
        assertFalse(Gitmodules.activeBy(listOf(".", ":!libs/one"), "libs/one"))
    }

    @Test
    fun configuration_edited_in_place() {
        val text = "[core]\n\tbare = false\n[submodule \"a\"]\n\turl = https://example.com/a\n[remote \"origin\"]\n\turl = https://example.com/r\n"
        assertEquals("[core]\n\tbare = false\n[remote \"origin\"]\n\turl = https://example.com/r\n", ConfigText.removeSection(text, "submodule", "a"))
        assertEquals(text, ConfigText.removeSection(text, "submodule", "b"))
        val added = ConfigText.addMissing(text, "submodule", "a", listOf("active" to "true", "url" to "https://example.com/other")) { it == "url" }
        assertEquals("[core]\n\tbare = false\n[submodule \"a\"]\n\turl = https://example.com/a\n\tactive = true\n[remote \"origin\"]\n\turl = https://example.com/r\n", added)
        val fresh = ConfigText.addMissing(text, "submodule", "b c", listOf("url" to "https://example.com/b")) { false }
        assertTrue(fresh.endsWith("[submodule \"b c\"]\n\turl = https://example.com/b\n"), fresh)
        assertEquals("https://example.com/b", Config.read(fresh)["submodule.b c.url"])
        assertEquals("[core]\n\tbare = false\n\tworktree = ../x\n", ConfigText.setValue("[core]\n\tbare = false\n", "core", "worktree", "../x"))
        assertEquals("[core]\n\tworktree = ../y\n\tbare = false\n", ConfigText.setValue("[core]\n\tworktree = ../x\n\tbare = false\n", "core", "worktree", "../y"))
    }

    @Test
    fun relative_paths_between_directories() {
        assertEquals("../../.git/modules/libs/one", Paths.relative("/r/libs/one", "/r/.git/modules/libs/one"))
        assertEquals("../../../../libs/one", Paths.relative("/r/.git/modules/libs/one", "/r/libs/one"))
    }
}
