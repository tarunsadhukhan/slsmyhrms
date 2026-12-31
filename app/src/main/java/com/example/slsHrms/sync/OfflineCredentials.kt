package com.example.slsHrms.sync

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Lets an operator sign in with no network, using the credentials they last
 * used successfully on this device.
 *
 * Without this the whole offline feature has a hole in it: a phone that reboots
 * at a gate with no signal is stuck on the login screen, so the attendance
 * screen — the one thing that is supposed to work offline — cannot be reached.
 *
 * WHAT IS STORED
 * The password is NEVER stored, in any reversible form. What is kept is a
 * PBKDF2-HMAC-SHA256 hash over a random 16-byte salt, inside
 * EncryptedSharedPreferences (sealed by an Android Keystore key), so the file
 * is useless if lifted off the device and still reveals nothing if decrypted.
 *
 * WHAT IT DOES NOT DO
 * It cannot know that an account was disabled server-side. That is bounded two
 * ways: the cached credential expires [MAX_AGE_DAYS] days after the last
 * *online* login, and menu permissions keep their own staleness ladder
 * (PermissionManager), which shrinks privileges before this expires. An offline
 * session is therefore always a time-limited continuation of a real one — never
 * a way to get a first session on a device that has never seen the server.
 */
object OfflineCredentials {

    private const val TAG = "OFFLINE_LOGIN"
    private const val PREFS = "offline_login"

    private const val KEY_USERNAME = "username"
    private const val KEY_SALT = "salt"
    private const val KEY_HASH = "hash"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_FULL_NAME = "full_name"
    private const val KEY_TENANT = "tenant"
    private const val KEY_VERIFIED_AT = "verified_at"

    /** How long an offline sign-in stays possible after the last online one. */
    const val MAX_AGE_DAYS = 14L

    private const val ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    private fun prefs(context: Context): SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context, PREFS, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        // Keystore unavailable on some heavily-modified ROMs. The stored value
        // is only a PBKDF2 hash, so plain prefs is a degradation, not a leak.
        Log.e(TAG, "EncryptedSharedPreferences unavailable, using plain prefs", e)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private fun hash(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    /** Constant-time compare so a wrong password cannot be probed byte by byte. */
    private fun matches(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    /**
     * Record a successful ONLINE login so the same person can sign in offline
     * later. Call only after the server accepted the credentials.
     */
    fun remember(
        context: Context,
        username: String,
        password: String,
        userId: Int?,
        fullName: String?,
        tenant: String
    ) {
        try {
            val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
            prefs(context).edit()
                .putString(KEY_USERNAME, username.trim())
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, Base64.encodeToString(hash(password, salt), Base64.NO_WRAP))
                .putInt(KEY_USER_ID, userId ?: 0)
                .putString(KEY_FULL_NAME, fullName.orEmpty())
                .putString(KEY_TENANT, tenant)
                .putLong(KEY_VERIFIED_AT, System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "could not store offline credentials", e)
        }
    }

    data class Session(val userId: Int, val fullName: String, val username: String)

    sealed class Result {
        data class Ok(val session: Session) : Result()
        /** No stored credential for this username on this device. */
        object NotEnrolled : Result()
        /** Stored, but the password does not match. */
        object WrongPassword : Result()
        /** Stored, but it has been too long since a real (online) login. */
        data class Expired(val days: Long) : Result()
        /** Stored for a different server/database than the one configured now. */
        object WrongTenant : Result()
    }

    /**
     * Verify [username]/[password] against what this device remembers.
     * Never grants a session the server has not previously granted.
     */
    fun verify(context: Context, username: String, password: String, tenant: String): Result {
        val p = prefs(context)
        val storedUser = p.getString(KEY_USERNAME, null) ?: return Result.NotEnrolled
        if (!storedUser.equals(username.trim(), ignoreCase = true)) return Result.NotEnrolled

        // A device re-pointed at another mill's database must not accept the
        // old session: the user id and permissions would belong elsewhere.
        val storedTenant = p.getString(KEY_TENANT, "").orEmpty()
        if (storedTenant.isNotEmpty() && !storedTenant.equals(tenant, ignoreCase = true)) {
            return Result.WrongTenant
        }

        val ageMs = System.currentTimeMillis() - p.getLong(KEY_VERIFIED_AT, 0L)
        val ageDays = TimeUnit.MILLISECONDS.toDays(ageMs)
        if (ageDays > MAX_AGE_DAYS) return Result.Expired(ageDays)

        val salt = p.getString(KEY_SALT, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: return Result.NotEnrolled
        val expected = p.getString(KEY_HASH, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: return Result.NotEnrolled

        return if (matches(hash(password, salt), expected)) {
            Result.Ok(
                Session(
                    userId = p.getInt(KEY_USER_ID, 0),
                    fullName = p.getString(KEY_FULL_NAME, "").orEmpty().ifBlank { storedUser },
                    username = storedUser
                )
            )
        } else {
            Result.WrongPassword
        }
    }

    /** Is an offline sign-in possible at all right now? Drives the hint text. */
    fun isAvailable(context: Context): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_HASH, null) == null) return false
        val ageDays = TimeUnit.MILLISECONDS.toDays(
            System.currentTimeMillis() - p.getLong(KEY_VERIFIED_AT, 0L)
        )
        return ageDays <= MAX_AGE_DAYS
    }

    /** Forget the offline credential — called on an explicit logout. */
    fun clear(context: Context) {
        runCatching { prefs(context).edit().clear().apply() }
    }
}
