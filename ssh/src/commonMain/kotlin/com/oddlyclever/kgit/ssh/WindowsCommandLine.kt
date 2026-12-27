package com.oddlyclever.kgit.ssh

/**
 * The one line Windows gives a program, that it splits into [arguments] again. None may have a double quote: those are
 * refused before, rather than escaped by rules programs do not all share.
 */
internal fun windowsCommandLine(arguments: List<String>): String = arguments.joinToString(" ") { argument ->
    require('"' !in argument)
    // Backslashes before the closing quote are doubled, so they do not escape it.
    if (argument.isNotEmpty() && argument.none { it == ' ' || it == '\t' }) argument else "\"$argument${"\\".repeat(argument.length - argument.trimEnd('\\').length)}\""
}
