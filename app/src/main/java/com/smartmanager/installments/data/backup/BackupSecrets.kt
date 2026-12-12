package com.smartmanager.installments.data.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.smartmanager.installments.core.backup.RecoveryKey
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Holds the secret used to encrypt automatic backups. */
interface BackupSecretStore {
    fun get(): String?
    fun getOrCreate(): String
    /** True once the owner confirmed they saved the recovery key. */
    var acknowledged: Boolean
}

/**
 * The recovery key is generated on the phone, stored ONLY sealed by an Android-Keystore key (hardware-backed where
 * available), and never leaves the device. The owner copies it from the screen once so they can open backups on a new phone.
 * There is deliberately no plaintext fallback: if the Keystore fails, backups fail loudly.
 */
class KeystoreBackupSecretStore(context: Context) : BackupSecretStore {
    private companion object { const val ALIAS = "smi_backup_secret_key" }
    private val prefs = context.getSharedPreferences("smi_backup_secret", Context.MODE_PRIVATE)

    override var acknowledged: Boolean
        get() = prefs.getBoolean("ack", false)
        set(v) { prefs.edit().putBoolean("ack", v).apply() }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
        )
        return g.generateKey()
    }

    override fun get(): String? {
        val sealed = prefs.getString("sealed", null) ?: return null
        return try {
            val raw = Base64.decode(sealed, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            null // Keystore key lost (e.g. device migration): a new key will be generated and the owner told to save it again
        }
    }

    @Synchronized
    override fun getOrCreate(): String {
        get()?.let { return it }
        val fresh = RecoveryKey.generate()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val sealed = c.iv + c.doFinal(fresh.toByteArray(Charsets.UTF_8))
        prefs.edit().putString("sealed", Base64.encodeToString(sealed, Base64.NO_WRAP)).putBoolean("ack", false).apply()
        return fresh
    }
}
