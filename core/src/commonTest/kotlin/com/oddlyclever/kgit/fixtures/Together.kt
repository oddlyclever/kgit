// Written by fixtures/make-fixtures.py. Do not edit.

package com.oddlyclever.kgit.fixtures

/** `main` and a second working tree of it, `linked`, whose `.git` is a file. */
internal val together: Fixture = Fixture(
    files = listOf(
        """
            AAZsaW5rZWT/////AAtsaW5rZWQvLmdpdAAAACZnaXRkaXI6IC4uL21haW4vLmdpdC93b3JrdHJlZXMvbGlua2VkCgAJbGlua2VkL2lu/////wAObGlua2Vk
            L2luL3NpZGX/////ABdsaW5rZWQvaW4vc2lkZS9maWxlLnR4dAAAAAVoZXJlCgAEbWFpbv////8ACW1haW4vLmdpdP////8ADm1haW4vLmdpdC9IRUFEAAAA
            FXJlZjogcmVmcy9oZWFkcy9tYWluCgAQbWFpbi8uZ2l0L2NvbmZpZwAAANRbY29yZV0KCXJlcG9zaXRvcnlmb3JtYXR2ZXJzaW9uID0gMQoJZmlsZW1vZGUg
            PSB0cnVlCgliYXJlID0gZmFsc2UKCWxvZ2FsbHJlZnVwZGF0ZXMgPSB0cnVlCglpZ25vcmVjYXNlID0gdHJ1ZQoJcHJlY29tcG9zZXVuaWNvZGUgPSB0cnVl
            Clt3b3JrdHJlZV0KCXVzZVJlbGF0aXZlUGF0aHMgPSB0cnVlCltleHRlbnNpb25zXQoJcmVsYXRpdmVXb3JrdHJlZXMgPSB0cnVlCgAObWFpbi8uZ2l0L2lu
            Zm//////ABFtYWluLy5naXQvb2JqZWN0c/////8AFG1haW4vLmdpdC9vYmplY3RzLzA4/////wA7bWFpbi8uZ2l0L29iamVjdHMvMDgvNTg1NjkyY2UwNjQ1
            MmRhNmY4MmFlNjZiOTBkOThiNTU1MzZmY2EAAAAxeAErKUpNVTA2ZjA0MDAzMVFI1CupKGGomCGplGit9TtBlUX/2972roMz/VoB/N0OKgAUbWFpbi8uZ2l0
            L29iamVjdHMvNDP/////ADttYWluLy5naXQvb2JqZWN0cy80My83NjUzMTg5ZjcxNTg1YzRjNjI1ZWJiMzAyYmNmZjFjOTQ5Y2QzZAAAADJ4ASspSk1VMDZm
            MDQwMDMxUUjUK6koYUisYJ+h1Cu+Xtfkz5Pzez+HhjWrFAEAB4oO5gAUbWFpbi8uZ2l0L29iamVjdHMvNjH/////ADttYWluLy5naXQvb2JqZWN0cy82MS83
            ODA3OTgyMjhkMTdhZjJkMzRmY2U0Y2ZiZGYzNTU1NjgzMjQ3MgAAABF4AUvKyU9SMGJI4gIADmYCXgAUbWFpbi8uZ2l0L29iamVjdHMvNjL/////ADttYWlu
            Ly5naXQvb2JqZWN0cy82Mi84MTM4MjZiZjg4NGNiY2QyNTU5OWJlOTQ1ZmVmMzc1NWZkMmViYgAAAIF4AYWNwQrCMBBEPecr9i6ENXXXBIq09AP8hjTdomAa
            CSn4+aYUenVOMw9mJqQYXwUuNzyVLAJoyRI7EwT5SmbyPFvjhXl0ODk7ElHDc/DKr+WZMvQa+t21O+nk6+PnLTqkeN92qxpGhPPmVKX1r0iGQcNwhPbgf/rq
            sYj6AVgdNf4AFG1haW4vLmdpdC9vYmplY3RzLzc4/////wA7bWFpbi8uZ2l0L29iamVjdHMvNzgvOTgxOTIyNjEzYjJhZmI2MDI1MDQyZmY2YmQ4NzhhYzE5
            OTRlODUAAAAReAFLyslPUjBiSOQCAA5kAl0AFG1haW4vLmdpdC9vYmplY3RzL2Ri/////wA7bWFpbi8uZ2l0L29iamVjdHMvZGIvOWU1MzVjMWZiMWYzZDI4
            M2ZiZGZiZjExNjY4MDZkZDdlZTBjY2YAAACgeAGFjk0KwjAQhV3nFLMXSvMzTQJFLL2CF2gmExSsKSGixzdScOtbfe+DB4/yut4qKOkOtTCD0XZALZ1PVqJD
            MjQo5BB0rwKlJMkbT1FHsS2FHxUG5aR2agjJOUOBokL0PrA3mDhpi5iianuxPOs1F5g6mHYad3Pm97Jud+4oryeQtm+xqu/h+CXRbPtXucDcwfwr48//2YvL
            K4sPg6xEMQAWbWFpbi8uZ2l0L29iamVjdHMvaW5mb/////8AFm1haW4vLmdpdC9vYmplY3RzL3BhY2v/////AA5tYWluLy5naXQvcmVmc/////8AFG1haW4v
            LmdpdC9yZWZzL2hlYWRz/////wAebWFpbi8uZ2l0L3JlZnMvaGVhZHMvZWxzZXdoZXJlAAAAKTYyODEzODI2YmY4ODRjYmNkMjU1OTliZTk0NWZlZjM3NTVm
            ZDJlYmIKABltYWluLy5naXQvcmVmcy9oZWFkcy9tYWluAAAAKWRiOWU1MzVjMWZiMWYzZDI4M2ZiZGZiZjExNjY4MDZkZDdlZTBjY2YKABNtYWluLy5naXQv
            cmVmcy90YWdz/////wATbWFpbi8uZ2l0L3dvcmt0cmVlc/////8AGm1haW4vLmdpdC93b3JrdHJlZXMvbGlua2Vk/////wAlbWFpbi8uZ2l0L3dvcmt0cmVl
            cy9saW5rZWQvQklTRUNUX0xPRwAAAEVnaXQgYmlzZWN0IHN0YXJ0CiMgc3RhdHVzOiB3YWl0aW5nIGZvciBib3RoICdnb29kJyBhbmQgJ2JhZCcgY29tbWl0
            cwoAJ21haW4vLmdpdC93b3JrdHJlZXMvbGlua2VkL0JJU0VDVF9OQU1FUwAAAAEKACdtYWluLy5naXQvd29ya3RyZWVzL2xpbmtlZC9CSVNFQ1RfU1RBUlQA
            AAAKZWxzZXdoZXJlCgAfbWFpbi8uZ2l0L3dvcmt0cmVlcy9saW5rZWQvSEVBRAAAABpyZWY6IHJlZnMvaGVhZHMvZWxzZXdoZXJlCgAkbWFpbi8uZ2l0L3dv
            cmt0cmVlcy9saW5rZWQvY29tbW9uZGlyAAAABi4uLy4uCgAhbWFpbi8uZ2l0L3dvcmt0cmVlcy9saW5rZWQvZ2l0ZGlyAAAAGC4uLy4uLy4uLy4uL2xpbmtl
            ZC8uZ2l0CgAfbWFpbi8uZ2l0L3dvcmt0cmVlcy9saW5rZWQvcmVmc/////8AKG1haW4vLmdpdC93b3JrdHJlZXMvbGlua2VkL3JlZnMvd29ya3RyZWX/////
            AC1tYWluLy5naXQvd29ya3RyZWVzL2xpbmtlZC9yZWZzL3dvcmt0cmVlL21pbmUAAAApNjI4MTM4MjZiZjg4NGNiY2QyNTU5OWJlOTQ1ZmVmMzc1NWZkMmVi
            Ygo=
        """,
    ),
    answers = mapOf(
        "main" to listOf(
        """
            ZGI5ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRkN2VlMGNjZg==
        """,
        ),
        "linked" to listOf(
        """
            NjI4MTM4MjZiZjg4NGNiY2QyNTU5OWJlOTQ1ZmVmMzc1NWZkMmViYg==
        """,
        ),
        "references" to listOf(
        """
            cmVmcy9oZWFkcy9lbHNld2hlcmUgNjI4MTM4MjZiZjg4NGNiY2QyNTU5OWJlOTQ1ZmVmMzc1NWZkMmViYiAKcmVmcy9oZWFkcy9tYWluIGRiOWU1MzVjMWZi
            MWYzZDI4M2ZiZGZiZjExNjY4MDZkZDdlZTBjY2YgCnJlZnMvd29ya3RyZWUvbWluZSA2MjgxMzgyNmJmODg0Y2JjZDI1NTk5YmU5NDVmZWYzNzU1ZmQyZWJi
        """,
        ),
    ),
)
