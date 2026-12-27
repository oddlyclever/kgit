package com.oddlyclever.kgit.internal

import kotlin.test.Test
import kotlin.test.assertEquals

class PathsTest {
    @Test
    fun dots_and_repeated_slashes_are_worked_out() {
        assertEquals("/a/c", Paths.normal("/a/./b/..//c/"))
        assertEquals("/", Paths.normal("/a/../.."))
        assertEquals("/a/b", Paths.normal("a/b"))
    }

    @Test
    fun a_windows_drive_stays_in_front() {
        assertEquals("C:/work/linked", Paths.normal("C:/work/task/../linked/"))
        assertEquals("C:/", Paths.normal("C:/.."))
        assertEquals("C:/", Paths.normal("C:/"))
    }
}
