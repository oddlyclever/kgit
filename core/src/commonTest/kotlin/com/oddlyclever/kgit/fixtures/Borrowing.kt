// Written by fixtures/make-fixtures.py. Do not edit.

package com.oddlyclever.kgit.fixtures

/** `borrower` takes the objects it does not have from `lender`, through a relative path. */
internal val borrowing: Fixture = Fixture(
    files = listOf(
        """
            AAhib3Jyb3dlcv////8ADWJvcnJvd2VyLy5naXT/////ABJib3Jyb3dlci8uZ2l0L0hFQUQAAAAVcmVmOiByZWZzL2hlYWRzL21haW4KABRib3Jyb3dlci8u
            Z2l0L2NvbmZpZwAAAIlbY29yZV0KCXJlcG9zaXRvcnlmb3JtYXR2ZXJzaW9uID0gMAoJZmlsZW1vZGUgPSB0cnVlCgliYXJlID0gZmFsc2UKCWxvZ2FsbHJl
            ZnVwZGF0ZXMgPSB0cnVlCglpZ25vcmVjYXNlID0gdHJ1ZQoJcHJlY29tcG9zZXVuaWNvZGUgPSB0cnVlCgASYm9ycm93ZXIvLmdpdC9pbmZv/////wAVYm9y
            cm93ZXIvLmdpdC9vYmplY3Rz/////wAYYm9ycm93ZXIvLmdpdC9vYmplY3RzLzIy/////wA/Ym9ycm93ZXIvLmdpdC9vYmplY3RzLzIyLzcyNGQxN2ZmMjlm
            Zjk2YWIwZGYwODA5OTI4ZWU0YzEyOWQ5YTJhAAAATXgBKylKTVUws2AwNDAwMzFRSNQrqShhqJghqZRorfU7QZVF/9ve9q6DM/1aoQryy/PASlxEmAInfeqT
            L+T+oPP5aBTPh2h7LQCzcBqpABhib3Jyb3dlci8uZ2l0L29iamVjdHMvNDT/////AD9ib3Jyb3dlci8uZ2l0L29iamVjdHMvNDQvMTQwMjUxOTJmMjhlMWY3
            MTBiZjAyY2YzYzU1YTBjZjA1YjNmMmEAAAATeAFLyslPUjBhyC/P4wIAFY8DUgAYYm9ycm93ZXIvLmdpdC9vYmplY3RzL2M4/////wA/Ym9ycm93ZXIvLmdp
            dC9vYmplY3RzL2M4L2Q1ODhjZmNiOTJjNzJlMzU4YmFhZTRiOTQyYjljYTJhMmI4OTk1AAAAongBhY7NCsIwEIQ95yn2LpR02zRZKGLpycfIzy4Ktik1oo9v
            peDVOX3zwcDEPE23Aoh4KCvzBhbbVFsRJBHqfNBJtNNE6JjbWCMl8ujV4leeC3To6sZhF8S5NoaY0BiiwNQaYWmsMZKQQ1D+Wa55haGCYad+N2d++2m5cxXz
            dILa6i0WtYbjl9Rmt3+FVxgrGH+l//k/e3UpD8ivWX0AxtRFyAAaYm9ycm93ZXIvLmdpdC9vYmplY3RzL2luZm//////ACVib3Jyb3dlci8uZ2l0L29iamVj
            dHMvaW5mby9hbHRlcm5hdGVzAAAAMSMgd2hlcmUgdGhlIHJlc3QgaXMKLi4vLi4vLi4vbGVuZGVyLy5naXQvb2JqZWN0cwoAGmJvcnJvd2VyLy5naXQvb2Jq
            ZWN0cy9wYWNr/////wASYm9ycm93ZXIvLmdpdC9yZWZz/////wAYYm9ycm93ZXIvLmdpdC9yZWZzL2hlYWRz/////wAdYm9ycm93ZXIvLmdpdC9yZWZzL2hl
            YWRzL21haW4AAAApYzhkNTg4Y2ZjYjkyYzcyZTM1OGJhYWU0Yjk0MmI5Y2EyYTJiODk5NQoAF2JvcnJvd2VyLy5naXQvcmVmcy90YWdz/////wAGbGVuZGVy
            /////wALbGVuZGVyLy5naXT/////ABBsZW5kZXIvLmdpdC9IRUFEAAAAFXJlZjogcmVmcy9oZWFkcy9tYWluCgASbGVuZGVyLy5naXQvY29uZmlnAAAAiVtj
            b3JlXQoJcmVwb3NpdG9yeWZvcm1hdHZlcnNpb24gPSAwCglmaWxlbW9kZSA9IHRydWUKCWJhcmUgPSBmYWxzZQoJbG9nYWxscmVmdXBkYXRlcyA9IHRydWUK
            CWlnbm9yZWNhc2UgPSB0cnVlCglwcmVjb21wb3NldW5pY29kZSA9IHRydWUKABBsZW5kZXIvLmdpdC9pbmZv/////wATbGVuZGVyLy5naXQvb2JqZWN0c///
            //8AFmxlbmRlci8uZ2l0L29iamVjdHMvMDj/////AD1sZW5kZXIvLmdpdC9vYmplY3RzLzA4LzU4NTY5MmNlMDY0NTJkYTZmODJhZTY2YjkwZDk4YjU1NTM2
            ZmNhAAAAMXgBKylKTVUwNmYwNDAwMzFRSNQrqShhqJghqZRorfU7QZVF/9ve9q6DM/1aAfzdDioAFmxlbmRlci8uZ2l0L29iamVjdHMvNDP/////AD1sZW5k
            ZXIvLmdpdC9vYmplY3RzLzQzLzc2NTMxODlmNzE1ODVjNGM2MjVlYmIzMDJiY2ZmMWM5NDljZDNkAAAAMngBKylKTVUwNmYwNDAwMzFRSNQrqShhSKxgn6HU
            K75e1+TPk/N7P4eGNasUAQAHig7mABZsZW5kZXIvLmdpdC9vYmplY3RzLzYx/////wA9bGVuZGVyLy5naXQvb2JqZWN0cy82MS83ODA3OTgyMjhkMTdhZjJk
            MzRmY2U0Y2ZiZGYzNTU1NjgzMjQ3MgAAABF4AUvKyU9SMGJI4gIADmYCXgAWbGVuZGVyLy5naXQvb2JqZWN0cy82Mv////8APWxlbmRlci8uZ2l0L29iamVj
            dHMvNjIvODEzODI2YmY4ODRjYmNkMjU1OTliZTk0NWZlZjM3NTVmZDJlYmIAAACBeAGFjcEKwjAQRD3nK/YuhDV11wSKtPQD/IY03aJgGgkp+PmmFHp1TjMP
            ZiakGF8FLjc8lSwCaMkSOxME+Upm8jxb44V5dDg5OxJRw3Pwyq/lmTL0GvrdtTvp5Ovj5y06pHjfdqsaRoTz5lSl9a9IhkHDcIT24H/66rGI+gFYHTX+ABZs
            ZW5kZXIvLmdpdC9vYmplY3RzLzc4/////wA9bGVuZGVyLy5naXQvb2JqZWN0cy83OC85ODE5MjI2MTNiMmFmYjYwMjUwNDJmZjZiZDg3OGFjMTk5NGU4NQAA
            ABF4AUvKyU9SMGJI5AIADmQCXQAWbGVuZGVyLy5naXQvb2JqZWN0cy9kYv////8APWxlbmRlci8uZ2l0L29iamVjdHMvZGIvOWU1MzVjMWZiMWYzZDI4M2Zi
            ZGZiZjExNjY4MDZkZDdlZTBjY2YAAACgeAGFjk0KwjAQhV3nFLMXSvMzTQJFLL2CF2gmExSsKSGixzdScOtbfe+DB4/yut4qKOkOtTCD0XZALZ1PVqJDMjQo
            5BB0rwKlJMkbT1FHsS2FHxUG5aR2agjJOUOBokL0PrA3mDhpi5iianuxPOs1F5g6mHYad3Pm97Jud+4oryeQtm+xqu/h+CXRbPtXucDcwfwr48//2YvLK4sP
            g6xEMQAYbGVuZGVyLy5naXQvb2JqZWN0cy9pbmZv/////wAYbGVuZGVyLy5naXQvb2JqZWN0cy9wYWNr/////wAQbGVuZGVyLy5naXQvcmVmc/////8AFmxl
            bmRlci8uZ2l0L3JlZnMvaGVhZHP/////ABtsZW5kZXIvLmdpdC9yZWZzL2hlYWRzL21haW4AAAApZGI5ZTUzNWMxZmIxZjNkMjgzZmJkZmJmMTE2NjgwNmRk
            N2VlMGNjZgoAFWxlbmRlci8uZ2l0L3JlZnMvdGFnc/////8=
        """,
    ),
    answers = mapOf(
        "head" to listOf(
        """
            YzhkNTg4Y2ZjYjkyYzcyZTM1OGJhYWU0Yjk0MmI5Y2EyYTJiODk5NQ==
        """,
        ),
        "history" to listOf(
        """
            YzhkNTg4Y2ZjYjkyYzcyZTM1OGJhYWU0Yjk0MmI5Y2EyYTJiODk5NQo2MjgxMzgyNmJmODg0Y2JjZDI1NTk5YmU5NDVmZWYzNzU1ZmQyZWJi
        """,
        ),
    ),
)
