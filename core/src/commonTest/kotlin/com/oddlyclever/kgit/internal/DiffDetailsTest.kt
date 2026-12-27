package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.WordHunk
import com.oddlyclever.kgit.WordKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * On every target: the words git's porcelain word diff gives for a known change, the function lines of built-in and
 * configured drivers, and POSIX patterns read as git's configuration writes them.
 */
class DiffDetailsTest {
    private fun porcelain(removed: String, added: String, regex: Regex? = null): String {
        val parts = WordDiff.parts(removed, added, regex)
        return WordHunk(1, 1, 1, 1, null, parts).porcelain
    }

    @Test
    fun words_are_told_as_git_tells_them() {
        // What `git diff --word-diff=porcelain` gave for the same text.
        assertEquals(
            " alpha \n-beta\n+BETA\n   gamma \n+delta\n~\n",
            porcelain("alpha beta gamma\n", "alpha BETA  gamma delta\n"),
        )
        assertEquals(" one\n~\n-two\n+TWO\n  three four\n~\n", porcelain("one two\nthree four\n", "one\nTWO three four\n"))
        assertEquals("-five\n+six\n~\n~\n+seven eight\n~\n", porcelain("five\n", "six\n\nseven eight\n"))
        assertEquals(" x = foo(bar,\n-baz\n+qux\n );\n~\n", porcelain("x = foo(bar, baz);\n", "x = foo(bar,qux);\n", Regex(PosixRegex.translate("[a-z]+|[^[:space:]]"))))
        // White space alone changed is no change: the new side's text is told.
        assertEquals(" a b c\n~\n", porcelain("a\tb  c\n", "a b c\n"))
        assertEquals(WordKind.LineBreak, WordDiff.parts("a\n", "b\n", null).last().kind)
    }

    @Test
    fun function_lines_of_built_in_drivers() {
        val java = FunctionLines.builtIn("java")!!
        assertEquals("public void run() {", java.shown("    public void run() {\n"))
        assertEquals("protected static <K> List<K> collect(Map<K, String> map,", java.shown("    protected static <K> List<K> collect(Map<K, String> map,"))
        assertNull(java.shown("        if (items.isEmpty()) {"))
        assertNull(java.shown("        System.out.println(item);"))
        val python = FunctionLines.builtIn("python")!!
        assertEquals("async def fetch(self, url,", python.shown("    async def fetch(self, url,"))
        assertNull(python.shown("    @property"))
        val go = FunctionLines.builtIn("golang")!!
        assertEquals("type Listener interface {", go.shown("type Listener interface { // note"))
        assertEquals("func helper() { // note", go.shown("func helper() { // note"))
        val perl = FunctionLines.builtIn("perl")!!
        assertEquals("BEGIN", perl.shown("BEGIN {"))
        assertNull(FunctionLines.builtIn("no such driver"))
    }

    @Test
    fun configured_function_lines_read_as_git_reads_them() {
        val extended = FunctionLines.of("!^== skip ==$\n^== (.*) ==$")!!
        assertEquals("Heading", extended.shown("== Heading =="))
        assertNull(extended.shown("== skip =="))
        val basic = FunctionLines.of("^section \\([a-z]*\\)", basic = true)!!
        assertEquals("two", basic.shown("section two"))
        val classes = FunctionLines.of("^[[:alpha:]]+[[:space:]]*:")!!
        assertEquals("label :", classes.shown("label :"))
        assertNull(classes.shown("  indented:"))
        assertEquals("[ \\t\\n\\r\\f\\u000b]", PosixRegex.translate("[[:space:]]"))
        assertEquals("a\\(b\\)", PosixRegex.translate("a(b)", basic = true))
        assertEquals("a(b)", PosixRegex.translate("a\\(b\\)", basic = true))
    }
}
