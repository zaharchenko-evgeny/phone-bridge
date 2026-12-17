package bridge.phone

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object DeviceKey {
    private const val alias = "bridge.device.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }
    fun seal(origin: String, token: String) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key())
        updateAAD(origin.toByteArray())
        Base64.encodeToString(iv + doFinal(token.toByteArray()), Base64.NO_WRAP)
    }
    fun open(origin: String, encoded: String) = Cipher.getInstance("AES/GCM/NoPadding").run {
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        updateAAD(origin.toByteArray())
        String(doFinal(data, 12, data.size - 12))
    }
}
