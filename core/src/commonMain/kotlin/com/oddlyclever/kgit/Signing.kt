package com.oddlyclever.kgit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The kind of signature git makes, as `gpg.format` names it: OpenPGP by `gpg`, SSH by `ssh-keygen -Y sign`, or X.509
 * by `gpgsm`.
 */
enum class SignatureFormat(internal val text: String) {
    /** `gpg.format = openpgp`, git's default: an armoured OpenPGP signature. */
    OpenPgp("openpgp"),

    /** `gpg.format = ssh`: an armoured SSH signature, in the `git` namespace. */
    Ssh("ssh"),

    /** `gpg.format = x509`: an S/MIME signature, as `gpgsm` makes one. */
    X509("x509");

    internal companion object {
        /** The format `gpg.format` names; OpenPGP when it names none, as git reads it. */
        fun of(text: String?): SignatureFormat = entries.firstOrNull { it.text == text?.lowercase() } ?: OpenPgp

        /** The format of [signature], by the line it begins with, as git tells them apart; null for none git knows. */
        fun ofSignature(signature: String): SignatureFormat? = BEGINNINGS.entries.firstOrNull { (begins, _) -> signature.startsWith(begins) }?.value

        val BEGINNINGS = linkedMapOf(
            "-----BEGIN PGP SIGNATURE-----" to OpenPgp,
            "-----BEGIN PGP MESSAGE-----" to OpenPgp,
            "-----BEGIN SSH SIGNATURE-----" to Ssh,
            "-----BEGIN SIGNED MESSAGE-----" to X509,
        )
    }
}

/**
 * What a [Signer] is asked to sign: [payload], the bytes git would have given its signing program, in [format], with
 * [key], `user.signingKey`, or for OpenPGP and X.509 without one the committer's `Name <email>`, as git chooses the key.
 * For SSH with no `user.signingKey` it is null, and the signer chooses.
 */
class SigningRequest internal constructor(val payload: ByteArray, val format: SignatureFormat, val key: String?)

/**
 * Signs what kgit gives it, where git would run `gpg`, `ssh-keygen` or `gpgsm`, which kgit never runs. It holds the key,
 * or reaches it through the platform's keystore, an agent or a token, and returns the armoured signature git's program
 * would have printed, such as `-----BEGIN SSH SIGNATURE-----` and the lines after; SSH signatures are in the `git`
 * namespace, as git asks for them.
 *
 * ```kotlin
 * repository.signer = Signer { request -> keystore.signArmoured(request.payload, namespace = "git") }
 * repository.commits.create("Signed", author, sign = true)
 * ```
 */
fun interface Signer {
    suspend fun sign(request: SigningRequest): String

    /**
     * The id of the key that signs in [format] by [key], which a signed push names as its pusher, as git names it: for
     * SSH, the key's fingerprint, `SHA256:...`. Null, as unless overridden, names [key] itself, or for OpenPGP and X.509
     * without one the person's `Name <email>`, as git does for those.
     */
    suspend fun keyId(format: SignatureFormat, key: String?): String? = null
}

/**
 * A signed commit's or tag's [payload] and [signature], split as `git verify-commit` and `git verify-tag` split them:
 * the commit without its `gpgsig` header, or the tag up to where its signature begins. [format] is told from the
 * signature's first line, null for one git does not know.
 */
class Signature internal constructor(val payload: ByteArray, val signature: String, val format: SignatureFormat?)

/** What a [Verifier] found: whether [Signature] is good, who signed it as far as it can tell, and anything it said. */
class Verification(val valid: Boolean, val signer: String? = null, val message: String? = null) {
    override fun toString(): String = "Verification(${if (valid) "good" else "bad"}${signer?.let { ", $it" } ?: ""}${message?.let { ", $it" } ?: ""})"
}

/**
 * Checks a signature, where git would run its signing program to verify one, which kgit never runs: it receives the
 * payload and signature as git splits them, and gives its verdict, which [Signatures.verify] returns as it is.
 */
fun interface Verifier {
    suspend fun verify(signature: Signature): Verification
}

/** Whether a push is signed, as `git push --signed` and `push.gpgSign` say. */
enum class SignedPush {
    /** Not signed, git's default. */
    Never,

    /** Signed where the server asks for a certificate, and sent unsigned where it does not: `if-asked`. */
    IfAsked,

    /** Signed, and refused before anything is sent where the server takes no certificate: `true`. */
    Always;

    internal companion object {
        /** `push.gpgSign` as git reads it: a boolean, or `if-asked`. */
        fun of(text: String?): SignedPush? = when (text?.lowercase()) {
            null -> null
            "if-asked" -> IfAsked
            "true", "yes", "on", "1", "" -> Always
            else -> Never
        }
    }
}

/**
 * The signatures on commits and tags: where they are, split as git splits them, and checked by the application's
 * [Repository.verifier]. See [Repository.signatures].
 */
class Signatures internal constructor(private val objects: ObjectDatabase, private val verifier: () -> Verifier?) {
    /**
     * The signature on the commit or annotated tag [id], split from what it signs as git splits it, or null when it has
     * none. A commit's is its `gpgsig` header, a tag's the lines from the last that begins one, as git finds them.
     */
    suspend fun of(id: ObjectId): Signature? = withContext(Dispatchers.Default + StoredObjects) {
        val raw = objects.readRaw(id)
        when (raw.kind) {
            ObjectKind.Commit -> SignedObjects.splitCommit(raw.contents)
            ObjectKind.Tag -> SignedObjects.splitTag(raw.contents)
            else -> null
        }
    }

    /**
     * The verdict of [Repository.verifier] on the signature of [id], as `git verify-commit` and `git verify-tag` check
     * one; null when [id] is not signed.
     *
     * @throws GitException [GitFailure.Refused] when no verifier was given, since kgit checks no signature itself.
     */
    suspend fun verify(id: ObjectId): Verification? {
        val signature = of(id) ?: return null
        val check = verifier() ?: refused("No verifier was given to check signatures with: set Repository.verifier")
        return check.verify(signature)
    }
}

/** Placing signatures in commits and tags, and finding them again, as git does. */
internal object SignedObjects {
    private const val HEADER = "gpgsig"
    private val HEADERS = listOf("gpgsig ", "gpgsig-sha256 ")

    /** [text], a commit as written with no signature, with [signature] as its `gpgsig` header after the others. */
    fun signCommit(text: String, signature: String): String {
        val end = text.indexOf("\n\n")
        require(end >= 0) { "A commit has headers before its message" }
        val lines = signature.trimEnd('\n').split('\n')
        val header = "$HEADER " + lines.joinToString("\n ") + "\n"
        return text.substring(0, end + 1) + header + text.substring(end + 1)
    }

    /** [text], a tag as written with no signature, with [signature] after its message, as `git tag -s` writes it. */
    fun signTag(text: String, signature: String): String = text + signature.let { if (it.endsWith("\n")) it else it + "\n" }

    /** The commit [bytes] without its signature header, and the signature, or null when it has none. */
    fun splitCommit(bytes: ByteArray): Signature? {
        val text = bytes.decodeToString()
        val end = text.indexOf("\n\n").let { if (it < 0) text.length else it + 1 }
        val lines = text.substring(0, end).split('\n').dropLast(1)
        val kept = StringBuilder()
        val signature = StringBuilder()
        var inSignature = false
        var found = false
        for (line in lines) {
            when {
                !found && HEADERS.any { line.startsWith(it) } -> {
                    found = true
                    inSignature = true
                    signature.append(line.substringAfter(' ')).append('\n')
                }
                inSignature && line.startsWith(" ") -> signature.append(line.substring(1)).append('\n')
                else -> {
                    inSignature = false
                    kept.append(line).append('\n')
                }
            }
        }
        if (!found) return null
        val payload = kept.toString() + text.substring(end)
        val value = signature.toString()
        return Signature(payload.encodeToByteArray(), value, SignatureFormat.ofSignature(value))
    }

    /** The tag [bytes] up to the last line that begins a signature, and the signature, or null when it has none. */
    fun splitTag(bytes: ByteArray): Signature? {
        val text = bytes.decodeToString()
        var at = -1
        var start = 0
        while (start < text.length) {
            if (SignatureFormat.BEGINNINGS.keys.any { text.startsWith(it, start) }) at = start
            val next = text.indexOf('\n', start)
            if (next < 0) break
            start = next + 1
        }
        if (at < 0) return null
        val value = text.substring(at)
        return Signature(text.substring(0, at).encodeToByteArray(), value, SignatureFormat.ofSignature(value))
    }
}
