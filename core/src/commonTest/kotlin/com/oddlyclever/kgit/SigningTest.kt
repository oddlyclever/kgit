package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Signing on every target and in memory: a signer's signature placed in a commit's header and after a tag's message,
 * split back out as git splits it, and checked by a verifier; signing with no signer refused.
 */
class SigningTest {
    private val person = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(2_000_000_000L))
    private val armoured = "-----BEGIN PGP SIGNATURE-----\n\niQEzBAABCAAdFiEE\n=abcd\n-----END PGP SIGNATURE-----\n"

    @Test
    fun signatures_are_placed_and_found_as_git_places_them() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            (storage as WritableGitStorage).replace("$top/signed.txt", "signed\n".encodeToByteArray())
            repository.index.stage("signed.txt")
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.commits.create("no signer", person, person, sign = true) }.failure)

            val asked = ArrayList<SigningRequest>()
            repository.signer = Signer { request -> asked += request; armoured }
            repository.verifier = Verifier { signature -> Verification(signature.signature == armoured, "someone") }
            val commit = repository.commits.create("signed", person, person, sign = true)
            assertEquals(SignatureFormat.OpenPgp, asked.single().format)
            assertEquals("C. Committer <committer@example.com>", asked.single().key)
            val signature = assertNotNull(repository.signatures.of(commit.id))
            assertEquals(armoured, signature.signature)
            assertEquals(SignatureFormat.OpenPgp, signature.format)
            assertEquals(asked.single().payload.decodeToString(), signature.payload.decodeToString())
            assertTrue(repository.signatures.verify(commit.id)!!.valid)
            assertEquals("signed\n", repository.objects.commit(commit.id).message)
            assertNull(repository.signatures.of(commit.parents.single()))

            repository.tags.create("signed-tag", commit.id, "A release", person, sign = true)
            val tag = repository.resolve("signed-tag")
            val tagged = assertNotNull(repository.signatures.of(tag))
            assertEquals(armoured, tagged.signature)
            assertEquals(asked.last().payload.decodeToString(), tagged.payload.decodeToString())
            repository.close()
        }
    }
}
