package com.novainc.agt.dashboard

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The dashboard password chain (deploy platform, item 15;
 * owner requirement 2026-12-08): the password the owner sets
 * passes through a cryptography chain, hashing and encoding,
 * before anything is kept, and the raw password is never
 * stored and never compared directly.
 *
 * The chain, step by step:
 * 1. A per install random salt (16 bytes from SecureRandom)
 *    is drawn when the password is set. Two installs of the
 *    same password therefore store different forms.
 * 2. Hashing: PBKDF2 with HmacSHA256 over the password and
 *    the salt, [ITERATIONS] rounds, a 256 bit derived key.
 *    The iteration count travels with the record, so a future
 *    build can raise the count without invalidating a
 *    password set under the old one.
 * 3. Encoding: the derived key is Base64 encoded.
 * 4. Onward: SHA-256 over the salt followed by the encoded
 *    form. Only this final digest is stored, Base64 encoded,
 *    beside the salt and the iteration count.
 *
 * Sign in runs the presented password through the same chain
 * with the stored salt and count, and compares the two final
 * digests with MessageDigest.isEqual, the constant time
 * equality check, so the comparison itself leaks nothing
 * about how many leading bytes matched.
 *
 * Session tokens ride the same discipline one step down: a
 * token is 32 random bytes, Base64 URL safe in the cookie,
 * and only its SHA-256 hex is stored on the device, so a read
 * of the dashboard's own settings file yields no usable
 * token.
 *
 * Pure JVM (java.util.Base64, never android.util), so the
 * unit tests exercise exactly the code the phone runs.
 */
object PasswordChain {

    /** The stored form of one set password: everything the
     * chain needs to re-run itself, and nothing that can be
     * reversed into the password. */
    data class Record(
        val saltB64: String,
        val iterations: Int,
        val hashB64: String
    )

    const val SALT_BYTES = 16
    const val TOKEN_BYTES = 32
    const val KEY_BITS = 256

    /** PBKDF2 rounds for a newly set password: the OWASP
     * cheat sheet's current recommendation for
     * PBKDF2-HmacSHA256. Verification uses the count stored
     * on the record, never this constant, so records written
     * under an older count keep verifying. */
    const val ITERATIONS = 600_000

    /** Run a raw password through the chain once and keep
     * only the chain's output. The password itself is used
     * for this call and never retained. */
    fun create(
        password: String,
        random: SecureRandom = SecureRandom(),
        iterations: Int = ITERATIONS
    ): Record {
        val salt = ByteArray(SALT_BYTES)
        random.nextBytes(salt)
        val digest = runChain(password, salt, iterations)
        return Record(
            saltB64 = Base64.getEncoder().encodeToString(salt),
            iterations = iterations,
            hashB64 = Base64.getEncoder().encodeToString(digest)
        )
    }

    /** True when [password] runs through the chain to the
     * record's stored digest. A malformed record (a salt or
     * hash that does not decode, a non-positive count)
     * verifies nothing rather than throwing: the sign in
     * page's answer to a damaged record is a refusal. */
    fun verify(password: String, record: Record): Boolean {
        if (record.iterations <= 0) return false
        val salt = try {
            Base64.getDecoder().decode(record.saltB64)
        } catch (e: Exception) {
            return false
        }
        val expected = try {
            Base64.getDecoder().decode(record.hashB64)
        } catch (e: Exception) {
            return false
        }
        if (salt.isEmpty() || expected.isEmpty()) return false
        val actual = runChain(password, salt, record.iterations)
        return MessageDigest.isEqual(actual, expected)
    }

    /** One fresh session token: random bytes, Base64 URL
     * safe with no padding, safe to carry in a cookie value
     * exactly as returned. */
    fun newSessionToken(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The stored form of a session token: its SHA-256 as
     * lowercase hex. The token itself is never stored. */
    fun hashToken(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** The chain itself, steps 2 to 4. The derived key and
     * its encoding exist only inside this call. */
    private fun runChain(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        val derived = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        val encoded = Base64.getEncoder().encodeToString(derived)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(salt)
        return md.digest(encoded.toByteArray(Charsets.UTF_8))
    }
}
