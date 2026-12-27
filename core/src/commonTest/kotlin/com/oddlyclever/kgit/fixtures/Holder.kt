// Written by fixtures/make-fixtures.py. Do not edit.

package com.oddlyclever.kgit.fixtures

/** A repository with a submodule, `lib`, whose `.git` is a file. */
internal val holder: Fixture = Fixture(
    files = listOf(
        """
            AAQuZ2l0/////wAJLmdpdC9IRUFEAAAAFXJlZjogcmVmcy9oZWFkcy9tYWluCgALLmdpdC9jb25maWcAAADNW2NvcmVdCglyZXBvc2l0b3J5Zm9ybWF0dmVy
            c2lvbiA9IDAKCWZpbGVtb2RlID0gdHJ1ZQoJYmFyZSA9IGZhbHNlCglsb2dhbGxyZWZ1cGRhdGVzID0gdHJ1ZQoJaWdub3JlY2FzZSA9IHRydWUKCXByZWNv
            bXBvc2V1bmljb2RlID0gdHJ1ZQpbc3VibW9kdWxlICJsaWIiXQoJdXJsID0gaHR0cHM6Ly9leGFtcGxlLmNvbS9saWIuZ2l0CglhY3RpdmUgPSB0cnVlCgAJ
            LmdpdC9pbmZv/////wAMLmdpdC9tb2R1bGVz/////wAQLmdpdC9tb2R1bGVzL2xpYv////8AFS5naXQvbW9kdWxlcy9saWIvSEVBRAAAABVyZWY6IHJlZnMv
            aGVhZHMvbWFpbgoAFy5naXQvbW9kdWxlcy9saWIvY29uZmlnAAABPltjb3JlXQoJcmVwb3NpdG9yeWZvcm1hdHZlcnNpb24gPSAwCglmaWxlbW9kZSA9IHRy
            dWUKCWJhcmUgPSBmYWxzZQoJbG9nYWxscmVmdXBkYXRlcyA9IHRydWUKCWlnbm9yZWNhc2UgPSB0cnVlCglwcmVjb21wb3NldW5pY29kZSA9IHRydWUKCXdv
            cmt0cmVlID0gLi4vLi4vLi4vbGliCltyZW1vdGUgIm9yaWdpbiJdCgl1cmwgPSBodHRwczovL2V4YW1wbGUuY29tL2xpYi5naXQKCWZldGNoID0gK3JlZnMv
            aGVhZHMvKjpyZWZzL3JlbW90ZXMvb3JpZ2luLyoKW2JyYW5jaCAibWFpbiJdCglyZW1vdGUgPSBvcmlnaW4KCW1lcmdlID0gcmVmcy9oZWFkcy9tYWluCgAV
            LmdpdC9tb2R1bGVzL2xpYi9pbmZv/////wAYLmdpdC9tb2R1bGVzL2xpYi9vYmplY3Rz/////wAbLmdpdC9tb2R1bGVzL2xpYi9vYmplY3RzLzA4/////wBC
            LmdpdC9tb2R1bGVzL2xpYi9vYmplY3RzLzA4LzU4NTY5MmNlMDY0NTJkYTZmODJhZTY2YjkwZDk4YjU1NTM2ZmNhAAAAMXgBKylKTVUwNmYwNDAwMzFRSNQr
            qShhqJghqZRorfU7QZVF/9ve9q6DM/1aAfzdDioAGy5naXQvbW9kdWxlcy9saWIvb2JqZWN0cy80M/////8AQi5naXQvbW9kdWxlcy9saWIvb2JqZWN0cy80
            My83NjUzMTg5ZjcxNTg1YzRjNjI1ZWJiMzAyYmNmZjFjOTQ5Y2QzZAAAADJ4ASspSk1VMDZmMDQwMDMxUUjUK6koYUisYJ+h1Cu+Xtfkz5Pzez+HhjWrFAEA
            B4oO5gAbLmdpdC9tb2R1bGVzL2xpYi9vYmplY3RzLzYx/////wBCLmdpdC9tb2R1bGVzL2xpYi9vYmplY3RzLzYxLzc4MDc5ODIyOGQxN2FmMmQzNGZjZTRj
            ZmJkZjM1NTU2ODMyNDcyAAAAEXgBS8rJT1IwYkjiAgAOZgJeABsuZ2l0L21vZHVsZXMvbGliL29iamVjdHMvNjL/////AEIuZ2l0L21vZHVsZXMvbGliL29i
            amVjdHMvNjIvODEzODI2YmY4ODRjYmNkMjU1OTliZTk0NWZlZjM3NTVmZDJlYmIAAACBeAGFjcEKwjAQRD3nK/YuhDV11wSKtPQD/IY03aJgGgkp+PmmFHp1
            TjMPZiakGF8FLjc8lSwCaMkSOxME+Upm8jxb44V5dDg5OxJRw3Pwyq/lmTL0GvrdtTvp5Ovj5y06pHjfdqsaRoTz5lSl9a9IhkHDcIT24H/66rGI+gFYHTX+
            ABsuZ2l0L21vZHVsZXMvbGliL29iamVjdHMvNzj/////AEIuZ2l0L21vZHVsZXMvbGliL29iamVjdHMvNzgvOTgxOTIyNjEzYjJhZmI2MDI1MDQyZmY2YmQ4
            NzhhYzE5OTRlODUAAAAReAFLyslPUjBiSOQCAA5kAl0AGy5naXQvbW9kdWxlcy9saWIvb2JqZWN0cy9kYv////8AQi5naXQvbW9kdWxlcy9saWIvb2JqZWN0
            cy9kYi85ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRkN2VlMGNjZgAAAKB4AYWOTQrCMBCFXecUsxdK8zNNAkUsvYIXaCYTFKwpIaLHN1Jw61t974MH
            j/K63ioo6Q61MIPRdkAtnU9WokMyNCjkEHSvAqUkyRtPUUexLYUfFQblpHZqCMk5Q4GiQvQ+sDeYOGmLmKJqe7E86zUXmDqYdhp3c+b3sm537iivJ5C2b7Gq
            7+H4JdFs+1e5wNzB/Cvjz//Zi8sriw+DrEQxAB0uZ2l0L21vZHVsZXMvbGliL29iamVjdHMvaW5mb/////8AHS5naXQvbW9kdWxlcy9saWIvb2JqZWN0cy9w
            YWNr/////wAcLmdpdC9tb2R1bGVzL2xpYi9wYWNrZWQtcmVmcwAAAHAjIHBhY2stcmVmcyB3aXRoOiBwZWVsZWQgZnVsbHktcGVlbGVkIHNvcnRlZCAKZGI5
            ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRkN2VlMGNjZiByZWZzL3JlbW90ZXMvb3JpZ2luL21haW4KABUuZ2l0L21vZHVsZXMvbGliL3JlZnP/////
            ABsuZ2l0L21vZHVsZXMvbGliL3JlZnMvaGVhZHP/////ACAuZ2l0L21vZHVsZXMvbGliL3JlZnMvaGVhZHMvbWFpbgAAAClkYjllNTM1YzFmYjFmM2QyODNm
            YmRmYmYxMTY2ODA2ZGQ3ZWUwY2NmCgAdLmdpdC9tb2R1bGVzL2xpYi9yZWZzL3JlbW90ZXP/////ACQuZ2l0L21vZHVsZXMvbGliL3JlZnMvcmVtb3Rlcy9v
            cmlnaW7/////ACkuZ2l0L21vZHVsZXMvbGliL3JlZnMvcmVtb3Rlcy9vcmlnaW4vSEVBRAAAAB5yZWY6IHJlZnMvcmVtb3Rlcy9vcmlnaW4vbWFpbgoAGi5n
            aXQvbW9kdWxlcy9saWIvcmVmcy90YWdz/////wAMLmdpdC9vYmplY3Rz/////wAPLmdpdC9vYmplY3RzLzY1/////wA2LmdpdC9vYmplY3RzLzY1L2JlNWU4
            OTdkNGYxNjkyYjc4ZTAzY2Q0NzViMDM0MTdmNDhhYTA0AAAATXgBS8rJT1IwM2WILi5Nys1PKc1JVVDKyUxSiuXiLEgsyVCwVQDyuDhLi3KAzIySkoJiK339
            1IrE3IKcVL3k/Fx9oLReemYJFwBfIBerABEuZ2l0L29iamVjdHMvaW5mb/////8AES5naXQvb2JqZWN0cy9wYWNr/////wAJLmdpdC9yZWZz/////wAPLmdp
            dC9yZWZzL2hlYWRz/////wAOLmdpdC9yZWZzL3RhZ3P/////AANsaWL/////AAhsaWIvLmdpdAAAABxnaXRkaXI6IC4uLy5naXQvbW9kdWxlcy9saWIK
        """,
    ),
    answers = mapOf(
        "lib" to listOf(
        """
            ZGI5ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRkN2VlMGNjZg==
        """,
        ),
    ),
)
