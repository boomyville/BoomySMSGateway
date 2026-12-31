package au.com.boomy.smsgateway

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * This phone's identity for the appointments API: an EC P-256 key pair created inside the Android Keystore.
 * The private key never leaves the Keystore (it cannot be read, exported or backed up, not even by this app),
 * so nobody ever has to type it, store it in a file or paste it anywhere. Only the public key is shown, to be
 * registered on the website under Settings > SMS gateway.
 */
object GatewayKeys {
    private const val ALIAS = "boomy_gateway_signing_key"

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun exists(): Boolean = keyStore().containsAlias(ALIAS)

    /** Creates the key pair on first use. Safe to call every time. */
    @Synchronized
    fun ensure() {
        if (!exists()) generate()
    }

    private fun generate() {
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        generator.generateKeyPair()
    }

    /** Throws the old key away and makes a new one. The website must be given the new public key afterwards. */
    @Synchronized
    fun regenerate() {
        keyStore().deleteEntry(ALIAS)
        generate()
    }

    /** DER SubjectPublicKeyInfo (what Android's [java.security.PublicKey.getEncoded] returns). */
    fun publicKeyDer(): ByteArray {
        ensure()
        return keyStore().getCertificate(ALIAS).publicKey.encoded
    }

    fun publicKeyPem(): String = GatewayJwt.publicKeyPem(publicKeyDer())

    fun keyId(): String = GatewayJwt.keyId(publicKeyDer())

    private fun signDer(data: ByteArray): ByteArray {
        ensure()
        val key = keyStore().getKey(ALIAS, null) as PrivateKey
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(data)
            sign()
        }
    }

    /** A fresh single-use token. [nowSeconds] is the phone's clock plus any correction learned from the server. */
    fun newToken(nowSeconds: Long): String = GatewayJwt.build(keyId(), nowSeconds) { signDer(it) }
}
