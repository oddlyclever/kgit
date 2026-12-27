// Written by fixtures/make-fixtures.py. Do not edit.

package com.oddlyclever.kgit.fixtures

/** HEAD at a commit and no branch. */
internal val detached: Fixture = Fixture(
    files = listOf(
        """
            AAQuZ2l0/////wAJLmdpdC9IRUFEAAAAKTYyODEzODI2YmY4ODRjYmNkMjU1OTliZTk0NWZlZjM3NTVmZDJlYmIKAAsuZ2l0L2NvbmZpZwAAAIlbY29yZV0K
            CXJlcG9zaXRvcnlmb3JtYXR2ZXJzaW9uID0gMAoJZmlsZW1vZGUgPSB0cnVlCgliYXJlID0gZmFsc2UKCWxvZ2FsbHJlZnVwZGF0ZXMgPSB0cnVlCglpZ25v
            cmVjYXNlID0gdHJ1ZQoJcHJlY29tcG9zZXVuaWNvZGUgPSB0cnVlCgAJLmdpdC9pbmZv/////wAMLmdpdC9vYmplY3Rz/////wAPLmdpdC9vYmplY3RzLzA4
            /////wA2LmdpdC9vYmplY3RzLzA4LzU4NTY5MmNlMDY0NTJkYTZmODJhZTY2YjkwZDk4YjU1NTM2ZmNhAAAAMXgBKylKTVUwNmYwNDAwMzFRSNQrqShhqJgh
            qZRorfU7QZVF/9ve9q6DM/1aAfzdDioADy5naXQvb2JqZWN0cy80M/////8ANi5naXQvb2JqZWN0cy80My83NjUzMTg5ZjcxNTg1YzRjNjI1ZWJiMzAyYmNm
            ZjFjOTQ5Y2QzZAAAADJ4ASspSk1VMDZmMDQwMDMxUUjUK6koYUisYJ+h1Cu+Xtfkz5Pzez+HhjWrFAEAB4oO5gAPLmdpdC9vYmplY3RzLzYx/////wA2Lmdp
            dC9vYmplY3RzLzYxLzc4MDc5ODIyOGQxN2FmMmQzNGZjZTRjZmJkZjM1NTU2ODMyNDcyAAAAEXgBS8rJT1IwYkjiAgAOZgJeAA8uZ2l0L29iamVjdHMvNjL/
            ////ADYuZ2l0L29iamVjdHMvNjIvODEzODI2YmY4ODRjYmNkMjU1OTliZTk0NWZlZjM3NTVmZDJlYmIAAACBeAGFjcEKwjAQRD3nK/YuhDV11wSKtPQD/IY0
            3aJgGgkp+PmmFHp1TjMPZiakGF8FLjc8lSwCaMkSOxME+Upm8jxb44V5dDg5OxJRw3Pwyq/lmTL0GvrdtTvp5Ovj5y06pHjfdqsaRoTz5lSl9a9IhkHDcIT2
            4H/66rGI+gFYHTX+AA8uZ2l0L29iamVjdHMvNzj/////ADYuZ2l0L29iamVjdHMvNzgvOTgxOTIyNjEzYjJhZmI2MDI1MDQyZmY2YmQ4NzhhYzE5OTRlODUA
            AAAReAFLyslPUjBiSOQCAA5kAl0ADy5naXQvb2JqZWN0cy9kYv////8ANi5naXQvb2JqZWN0cy9kYi85ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRk
            N2VlMGNjZgAAAKB4AYWOTQrCMBCFXecUsxdK8zNNAkUsvYIXaCYTFKwpIaLHN1Jw61t974MHj/K63ioo6Q61MIPRdkAtnU9WokMyNCjkEHSvAqUkyRtPUUex
            LYUfFQblpHZqCMk5Q4GiQvQ+sDeYOGmLmKJqe7E86zUXmDqYdhp3c+b3sm537iivJ5C2b7Gq7+H4JdFs+1e5wNzB/Cvjz//Zi8sriw+DrEQxABEuZ2l0L29i
            amVjdHMvaW5mb/////8AES5naXQvb2JqZWN0cy9wYWNr/////wAJLmdpdC9yZWZz/////wAPLmdpdC9yZWZzL2hlYWRz/////wAULmdpdC9yZWZzL2hlYWRz
            L21haW4AAAApZGI5ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRkN2VlMGNjZgoADi5naXQvcmVmcy90YWdz/////w==
        """,
    ),
    answers = mapOf(
        "head" to listOf(
        """
            NjI4MTM4MjZiZjg4NGNiY2QyNTU5OWJlOTQ1ZmVmMzc1NWZkMmViYg==
        """,
        ),
    ),
)
