package app.solina.player.vault

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object VaultKeys {
    private const val ALIAS = "solina.vault.v1"

    @Suppress("DEPRECATION")
    @Synchronized
    fun unlock(context: Context): VaultStore {
        val root = File(context.noBackupFilesDir, "vault-v1")
        check(root.isDirectory || root.mkdir())
        val envelope = AtomicFile(File(root, "master"))
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keys.getKey(ALIAS, null) as? SecretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = if (envelope.baseFile.exists()) {
            val bytes = envelope.readFully()
            require(bytes.size == 60)
            cipher.init(Cipher.DECRYPT_MODE, checkNotNull(existing), GCMParameterSpec(128, bytes, 0, 12))
            cipher.doFinal(bytes, 12, bytes.size - 12)
        } else {
            check(checkNotNull(root.listFiles()).none { it.isDirectory })
            val wrappingKey = existing ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(true)
                if (Build.VERSION.SDK_INT >= 30) {
                    spec.setUserAuthenticationParameters(30, KeyProperties.AUTH_DEVICE_CREDENTIAL)
                } else spec.setUserAuthenticationValidityDurationSeconds(30)
                init(spec.build())
                generateKey()
            }
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val wrapped = cipher.iv + cipher.doFinal(fresh)
            require(wrapped.size == 60)
            val stream = envelope.startWrite()
            try {
                stream.write(wrapped)
                envelope.finishWrite(stream)
            } catch (e: Exception) {
                envelope.failWrite(stream)
                throw e
            }
            fresh
        }
        try {
            return VaultStore(root, key)
        } finally {
            key.fill(0)
        }
    }
}
