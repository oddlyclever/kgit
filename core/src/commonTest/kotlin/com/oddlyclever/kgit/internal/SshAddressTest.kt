package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshAddressTest {
    private fun parts(address: String) = SshAddress.parse(address).let { "${it.user}|${it.host}|${it.port}|${it.path}" }
    private fun failure(address: String): GitFailure = assertFailsWith<GitException>(address) { SshAddress.parse(address) }.failure

    /** Each as git 2.56 gives it to `ssh`; the JVM's tests ask git itself. */
    @Test
    fun parts_as_git_takes_them() {
        for ((address, expected) in listOf(
            "git@example.com:acme/notes.git" to "git|example.com|null|acme/notes.git",
            "example.com:/srv/notes.git" to "null|example.com|null|/srv/notes.git",
            "example.com:/~bob/notes.git" to "null|example.com|null|~bob/notes.git",
            "example.com:a%20b" to "null|example.com|null|a%20b",
            "[git@example.com:2222]:a" to "git|example.com|2222|a",
            "git@[::1]:a" to "git|::1|null|a",
            "ssh://git@example.com:2222/acme/notes.git" to "git|example.com|2222|/acme/notes.git",
            "ssh://example.com/~/notes.git" to "null|example.com|null|~/notes.git",
            "ssh://us%65r@example.com/a%20b%2Fc%zz" to "user|example.com|null|/a b/c%zz",
            "ssh://git@[fe80::1%25en0]:22/a" to "git|fe80::1%en0|22|/a",
            "git+ssh://example.com:/a" to "null|example.com|null|/a",
            "ssh://a@b@example.com/x" to "a@b|example.com|null|/x",
        )) {
            assertTrue(SshAddress.isOne(address), address)
            assertEquals(expected, parts(address), address)
        }
    }

    @Test
    fun what_is_not_an_ssh_address() {
        for (address in listOf(
            "https://example.com/a", "http://user@localhost:80/a", "file:///a", "/srv/a:b", "./host:a", "a/b:c", "C:/notes", "c:\\notes", "ext::sh -c x",
            "remote::ssh://example.com/a", "SSH://example.com/a", "notes", ":a", "",
        )) assertFalse(SshAddress.isOne(address), address)
    }

    @Test
    fun what_is_refused() {
        for (address in listOf(
            "ssh://-oProxyCommand=touch%20owned/a", "-oProxyCommand=x:a", "ssh://%2doProxyCommand=x/a", "ssh://-x@example.com/a", "-x@example.com:a", "ssh://git@-x/a",
            "example.com:-a", "ssh://ex\$(touch owned).com/a", "ssh://example.com%60x%60/a", "a`b@example.com:x", "a b@example.com:x", "ex ample.com:x",
            "example.com:a\nb", "ssh://example.com/a%0ab", "ssh://example.com/a%00b", "ssh://exa%1bmple.com/a", "ssh://example.com/%ff", "a\\@example.com:x",
        )) assertEquals(GitFailure.Refused, failure(address), address)
        for (address in listOf("ssh://example.com", "ssh:///a", "example.com:", "ssh://example.com:abc/a", "ssh://example.com:99999/a", "ssh://example.com:0/a", "ssh://example.com:+1/a", "ssh://[::1/a", "ssh://user:hunter2@example.com/x")) {
            assertEquals(GitFailure.Unsupported, failure(address), address)
        }
    }

    @Test
    fun errors_never_show_a_password_or_upset_a_terminal() {
        assertFalse("hunter2" in assertFailsWith<GitException> { SshAddress.parse("ssh://user:hunter2@example.com/x") }.message!!)
        assertFalse('\u001b' in assertFailsWith<GitException> { SshAddress.parse("example.com:\u001b[2J") }.message!!)
    }

    @Test
    fun a_path_quoted_for_the_servers_shell() {
        assertEquals("'a b'\\''s'\\!'.git'", SshAddress.quoted("a b's!.git"))
    }
}
