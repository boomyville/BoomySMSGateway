package au.com.boomy.smsgateway

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The short-lived ES256 token the boomy-appointments API expects (see "SMS gateway API" in that repo's README).
 * Pure Kotlin with no Android dependencies, so it can be unit tested on a normal JVM. The actual signing is
 * passed in as a function, because the private key lives in the Android Keystore and never leaves it.
 */
object GatewayJwt {
    const val AUDIENCE = "boomy-appointments-api"
    const val LIFETIME_SECONDS = 60L

    private val random = SecureRandom()

    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** The key id the server looks the key up by: lower-case hex SHA-256 of the DER SubjectPublicKeyInfo. */
    fun keyId(spki: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(spki).joinToString("") { "%02x".format(it) }

    /** The public key in the PEM form the server's "add device" form accepts. */
    fun publicKeyPem(spki: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(spki)
        return "-----BEGIN PUBLIC KEY-----\n$body\n-----END PUBLIC KEY-----\n"
    }

    fun newJti(): String = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /**
     * JCA produces ECDSA signatures as an ASN.1 DER SEQUENCE of two integers; JWS wants the raw
     * 32-byte R followed by the 32-byte S.
     */
    fun derToRaw(der: ByteArray, size: Int = 32): ByteArray {
        var i = 0
        fun next(): Int {
            require(i < der.size) { "Truncated ECDSA signature" }
            return der[i++].toInt() and 0xff
        }
        require(next() == 0x30) { "Not a DER ECDSA signature" }
        var length = next()
        if (length and 0x80 != 0) {
            val count = length and 0x7f
            require(count in 1..2) { "Unsupported DER length" }
            length = 0
            repeat(count) { length = (length shl 8) or next() }
        }
        require(length == der.size - i) { "Bad DER length" }

        fun integer(): ByteArray {
            require(next() == 0x02) { "Expected a DER integer" }
            val len = next()
            require(len in 1..(size + 1) && i + len <= der.size) { "Bad DER integer" }
            var start = i
            val end = i + len
            i = end
            while (start < end - 1 && der[start] == 0.toByte()) start++ // drop sign padding
            val value = der.copyOfRange(start, end)
            require(value.size <= size) { "ECDSA integer too large" }
            return ByteArray(size - value.size) + value
        }

        val r = integer()
        val s = integer()
        require(i == der.size) { "Trailing bytes after ECDSA signature" }
        return r + s
    }

    /**
     * Builds and signs a token. [sign] receives the signing input and returns a DER ECDSA signature
     * (what Java's SHA256withECDSA produces).
     */
    fun build(kid: String, nowSeconds: Long, jti: String = newJti(), sign: (ByteArray) -> ByteArray): String {
        val header = """{"alg":"ES256","typ":"JWT","kid":"$kid"}"""
        val claims = """{"aud":"$AUDIENCE","iat":$nowSeconds,"exp":${nowSeconds + LIFETIME_SECONDS},"jti":"$jti"}"""
        val input = base64Url(header.toByteArray()) + "." + base64Url(claims.toByteArray())
        val signature = derToRaw(sign(input.toByteArray()))
        return input + "." + base64Url(signature)
    }
}
