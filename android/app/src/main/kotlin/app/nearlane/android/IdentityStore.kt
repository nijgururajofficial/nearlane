package app.nearlane.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.nearlane.core.DeviceIdentity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/** The phone's P-256 identity key. Generated in the Android Keystore and not exportable. */
object IdentityStore {
    private const val ALIAS = "nearlane-identity"

    fun loadOrCreate(): DeviceIdentity {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) generate()
        return DeviceIdentity(store.getKey(ALIAS, null) as PrivateKey, store.getCertificate(ALIAS) as X509Certificate)
    }

    private fun generate() {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hashes the transcript itself, so the platform needs DIGEST_NONE as well.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(X500Principal("CN=Nearlane"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(Date(1735689600000)) // 2025-01-01
            .setCertificateNotAfter(Date(4102444800000)) // 2100-01-01
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
    }
}
