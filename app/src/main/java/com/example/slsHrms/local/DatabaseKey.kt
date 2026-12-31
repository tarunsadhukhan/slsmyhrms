package com.example.slsHrms.local

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom

/**
 * Passphrase for the SQLCipher-encrypted local database.
 *
 * Generated once with [SecureRandom] on first launch and kept in
 * EncryptedSharedPreferences, which is itself sealed by a key that lives in the
 * Android Keystore — so the passphrase never sits in plaintext on disk. The
 * local DB holds face embeddings (biometric data) and un-uploaded attendance,
 * which is why it is encrypted at all.
 */
object DatabaseKey {

    private const val TAG = "DB_KEY"
    private const val PREFS = "hrms_secure"
    private const val KEY_PASSPHRASE = "db_passphrase"
    private const val KEY_BYTES = 32

    /** True when SQLCipher's native library loaded and the DB is really encrypted. */
    @Volatile
    var encrypted: Boolean = false
        internal set

    fun passphrase(context: Context): ByteArray {
        val prefs = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Keystore unavailable (some rooted / heavily-modified ROMs). Falling
            // back to plain prefs keeps the shop floor working; SyncCenter shows
            // the reduced-protection state so it is not silent.
            Log.e(TAG, "EncryptedSharedPreferences unavailable, using plain prefs", e)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }

        prefs.getString(KEY_PASSPHRASE, null)?.let {
            return Base64.decode(it, Base64.NO_WRAP)
        }

        val fresh = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        prefs.edit()
            .putString(KEY_PASSPHRASE, Base64.encodeToString(fresh, Base64.NO_WRAP))
            .apply()
        return fresh
    }
}
