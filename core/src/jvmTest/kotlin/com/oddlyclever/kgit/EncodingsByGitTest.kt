package com.oddlyclever.kgit

import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Commits and tags written in other encodings, read as `git log` and `git cat-file` show them, converted to UTF-8. */
class EncodingsByGitTest {
    private val root = Files.createTempDirectory("kgit-encodings").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String): ByteArray {
        val process = ProcessBuilder("git", *arguments).directory(at).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.readBytes()
        val errors = process.errorStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}: $errors" }
        return output
    }

    private val messages = mapOf(
        "ISO-8859-2" to "Łódź, żółw\n\nZażółć gęślą jaźń.\n",
        "SHIFT_JIS" to "日本語のメッセージ\n",
        "KOI8-R" to "Привет, мир\n",
        "windows-1252" to "Café “quoted” — dash\n",
        "EUC-KR" to "안녕하세요\n",
        "ISO-8859-1" to "Ærøskøbing\n",
    )

    @Test
    fun messagesInOtherEncodingsReadAsGitShowsThem() = runTest {
        val at = File(root, "repo").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        val written = LinkedHashMap<String, String>()
        for ((encoding, text) in messages) {
            val file = File(root, "message").apply { writeBytes(text.toByteArray(Charset.forName(encoding))) }
            git(at, "-c", "i18n.commitEncoding=$encoding", "commit", "-q", "--allow-empty", "-F", file.path)
            written[encoding] = String(git(at, "rev-parse", "HEAD")).trim()
        }
        // An encoding nobody knows: git shows the bytes as they are.
        val raw = byteArrayOf(0x41, 0xe9.toByte(), 0x42, 0x0a)
        File(root, "message").writeBytes(raw)
        git(at, "-c", "i18n.commitEncoding=x-no-such-encoding", "commit", "-q", "--allow-empty", "-F", File(root, "message").path)
        val unknown = String(git(at, "rev-parse", "HEAD")).trim()
        File(root, "message").writeBytes("Étiquette\n".toByteArray(Charset.forName("ISO-8859-2")))
        git(at, "-c", "i18n.commitEncoding=ISO-8859-2", "tag", "-a", "v1", "-F", File(root, "message").path)

        val repository = Repository.open(at.path)
        try {
            for ((encoding, id) in written) {
                val commit = repository.objects.commit(ObjectId.parse(id))
                val gits = String(git(at, "log", "-1", "--format=%B", id), Charsets.UTF_8).removeSuffix("\n")
                assertEquals(gits, commit.message, encoding)
                assertTrue(commit.encodingKnown, encoding)
                if (encoding != "UTF-8") assertEquals(encoding, commit.encoding)
            }
            val commit = repository.objects.commit(ObjectId.parse(unknown))
            assertFalse(commit.encodingKnown)
            assertEquals(String(raw, Charsets.UTF_8), commit.message)
            val tag = repository.objects.read(repository.references.find("v1")!!.id) as Tag
            assertEquals(String(git(at, "cat-file", "tag", "v1"), Charsets.UTF_8).substringAfter("\n\n"), tag.message)
            // git writes no `encoding` header on a tag, so its bytes stay as they are, as git shows them.
            assertTrue(tag.encoding == null && tag.encodingKnown)
        } finally {
            repository.close()
        }
    }
}
