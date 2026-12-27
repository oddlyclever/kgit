package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Person

/**
 * What a signed push needs: whether the server must take a certificate ([always]), who pushes and when, the id of the key that signs, and how the certificate's
 * text is signed.
 */
internal class PushCertificate(val always: Boolean, val pusher: Person, val keyId: String, val sign: suspend (String) -> String)
