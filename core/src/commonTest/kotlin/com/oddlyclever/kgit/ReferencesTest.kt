package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Fixture
import com.oddlyclever.kgit.fixtures.detached
import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.fixtures.together
import com.oddlyclever.kgit.fixtures.unborn
import com.oddlyclever.kgit.fixtures.withPlace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class ReferencesTest {

    private fun said(fixture: Fixture) = fixture.answer("references").lines().map { it.trim() }

    private fun Reference.asGitSays() = "$name $id ${symbolicTarget.orEmpty()}".trim()

    @Test
    fun all_of_them_as_git_lists_them() = runTest {
        // In the second, most are packed together, one of those has moved since, and one is new.
        for (fixture in listOf(everyday, packed)) fixture.everywhere { storage, root ->
            val references = Repository.open(root, storage).references
            val said = said(fixture)
            assertEquals(said, references.all().map { it.asGitSays() })
            assertEquals(said.filter { it.startsWith("refs/heads/") }, references.branches().map { it.asGitSays() })
            assertEquals(said.filter { it.startsWith("refs/remotes/") }, references.remoteBranches().map { it.asGitSays() })
            assertEquals(said.filter { it.startsWith("refs/tags/") }, references.tags().map { it.asGitSays() })
        }
    }

    @Test
    fun short_names() = runTest {
        val references = Repository.open("/", packed.inMemory()).references
        assertEquals(listOf("feature/deep", "main", "newer", "second-root", "side", "zürich"), references.branches().map { it.shortName })
        assertEquals(listOf("origin/HEAD", "origin/feature/deep", "origin/main"), references.remoteBranches().map { it.shortName })
        assertEquals("notes/commits", references.find("refs/notes/commits")?.shortName)
    }

    @Test
    fun a_name_is_looked_for_as_git_does() = runTest {
        for (fixture in listOf(everyday, packed)) {
            val references = Repository.open("/", fixture.inMemory()).references
            for ((name, whole) in mapOf(
                "main" to "refs/heads/main",
                "heads/main" to "refs/heads/main",
                "refs/heads/main" to "refs/heads/main",
                "v1.0" to "refs/tags/v1.0",
                "origin/main" to "refs/remotes/origin/main",
                "origin" to "refs/remotes/origin/HEAD",
                "feature/deep" to "refs/heads/feature/deep",
                "HEAD" to "HEAD",
            )) assertEquals(whole, references.find(name)?.name, name)
            for (name in listOf("", "Main", "feature", "gone", "gone/HEAD", "config", "objects", "refs/heads", "main/", "/main", "v1.0^", "..", "../main", "refs/../config", "refs/heads/../../config", "a b")) {
                assertNull(references.find(name), "\"$name\"")
            }
        }
    }

    @Test
    fun a_tag_comes_before_a_branch_of_the_same_name() = runTest {
        val storage = everyday.inMemory()
        storage.put("/.git/refs/heads/light", everyday.answer("head").encodeToByteArray())
        assertEquals("refs/tags/light", Repository.open("/", storage).references.find("light")?.name)
    }

    @Test
    fun names_resolve_to_ids() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val head = ObjectId.parse(everyday.answer("head"))
        for (name in listOf("HEAD", "@", "main", "$head", "$head".take(9), "$head".uppercase())) assertEquals(head, repository.resolve(name), name)
        for (name in listOf("nothing", "beef1234beef", "main~99999", "", "refs/heads/nothing")) {
            assertEquals(GitFailure.NotFound, assertFailsWith<GitException>(name) { repository.resolve(name) }.failure)
        }
    }

    @Test
    fun what_is_checked_out() = runTest {
        for (fixture in listOf(everyday, packed)) {
            val head = assertIs<Head.Branch>(Repository.open("/", fixture.inMemory()).references.head())
            assertEquals("refs/heads/main" to "main", head.name to head.shortName)
            assertEquals(everyday.answer("head"), head.id.toString())
        }
        assertEquals(detached.answer("head"), assertIs<Head.Detached>(Repository.open("/", detached.inMemory()).references.head()).id.toString())
        val repository = Repository.open("/", unborn.inMemory())
        assertEquals("main", assertIs<Head.Unborn>(repository.references.head()).shortName)
        assertEquals(emptyList(), repository.references.all())
        assertNull(repository.references.find("HEAD"))
    }

    @Test
    fun each_working_tree_has_its_own_head() = runTest {
        together.everywhere { storage, root ->
            val main = Repository.open("$root/main", storage).references
            val linked = Repository.open("$root/linked", storage).references
            assertEquals("main" to together.answer("main"), assertIs<Head.Branch>(main.head()).let { it.shortName to "${it.id}" })
            assertEquals("elsewhere" to together.answer("linked"), assertIs<Head.Branch>(linked.head()).let { it.shortName to "${it.id}" })
            assertEquals(said(together), linked.all().map { it.asGitSays() })
            assertEquals(said(together).filter { "worktree" !in it }, main.all().map { it.asGitSays() })
        }
    }

    @Test
    fun what_else_is_beside_them_is_passed_over() = runTest {
        val storage = everyday.inMemory()
        storage.put("/.git/refs/heads/.DS_Store", "finder".encodeToByteArray())
        storage.put("/.git/refs/heads/main.lock", ByteArray(0))
        storage.put("/.git/refs/heads/main (a conflicted copy)", "x".encodeToByteArray())
        assertEquals(said(everyday), Repository.open("/", storage).references.all().map { it.asGitSays() })
    }

    @Test
    fun a_reference_that_moves_is_seen() = runTest {
        val storage = packed.inMemory()
        val repository = Repository.open("/", storage)
        val light = repository.resolve("light")
        storage.put("/.git/refs/heads/main", "$light\n".encodeToByteArray())
        assertEquals(light, repository.resolve("main"))
    }

    @Test
    fun damaged_ones_are_errors() = runTest {
        for (content in listOf("", "not an id", "1234", "g".repeat(40), "1".repeat(41), "ref: ../../config", "ref: config", "ref: refs/heads/../../config", "ref:")) {
            val storage = everyday.inMemory()
            storage.put("/.git/refs/heads/broken", content.encodeToByteArray())
            val repository = Repository.open("/", storage)
            assertEquals(GitFailure.Damaged, assertFailsWith<GitException>(content) { repository.references.branches() }.failure, content)
            assertEquals(GitFailure.Damaged, assertFailsWith<GitException>(content) { repository.resolve("broken") }.failure, content)
        }
        val storage = everyday.inMemory()
        storage.put("/.git/packed-refs", "nonsense\n".encodeToByteArray())
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { Repository.open("/", storage).references.all() }.failure)
    }

    @Test
    fun a_circle_ends() = runTest {
        val storage = everyday.inMemory()
        storage.put("/.git/refs/heads/one", "ref: refs/heads/other".encodeToByteArray())
        storage.put("/.git/refs/heads/other", "ref: refs/heads/one".encodeToByteArray())
        storage.put("/.git/HEAD", "ref: refs/heads/one".encodeToByteArray())
        val references = Repository.open("/", storage).references
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { references.head() }.failure)
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { references.branches() }.failure)
    }

    @Test
    fun a_link_out_of_the_repository_is_not_followed() = runTest {
        withPlace { place ->
            for ((path, bytes) in everyday.files) if (bytes == null) place.makeDirectory(path) else place.write(path, bytes)
            place.makeDirectory("outside")
            place.write("outside/secret", everyday.answer("head").encodeToByteArray())
            if (!place.link(".git/refs/heads/linked", "${place.root}/outside/secret")) return@withPlace
            place.link(".git/refs/tags/linked", "${place.root}/outside")
            val repository = Repository.open(place.root, place.storage)
            for (attempt in listOf<suspend () -> Any?>(
                { repository.references.branches() }, { repository.references.tags() }, { repository.resolve("refs/heads/linked") }, { repository.resolve("linked/secret") },
            )) assertEquals(GitFailure.Unsupported, assertFailsWith<GitException> { attempt() }.failure)
        }
    }
}
