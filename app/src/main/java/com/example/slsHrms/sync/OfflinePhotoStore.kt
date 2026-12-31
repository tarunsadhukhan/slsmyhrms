package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import java.io.File

/**
 * Offline face captures, held only until the record they belong to is uploaded.
 *
 * The image is the raw biometric, so it is written through [EncryptedFile]
 * (Keystore-backed) into app-private storage, never to shared storage, and is
 * deleted the instant its outbox row reaches SYNCED.
 */
object OfflinePhotoStore {

    private const val TAG = "OFFLINE_PHOTO"
    private const val DIR = "offline_faces"

    /** Backstop: an unresolved row keeps its photo for at most this long. */
    const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000

    private fun dir(context: Context): File =
        File(context.filesDir, DIR).apply { mkdirs() }

    private fun masterKey(context: Context) = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private fun encrypted(context: Context, file: File) = EncryptedFile.Builder(
        context, file, masterKey(context),
        EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
    ).build()

    /** Store [jpeg]; returns the absolute path, or null when it could not be written. */
    fun write(context: Context, jpeg: ByteArray): String? = try {
        val file = File(dir(context), "face_${System.currentTimeMillis()}.enc")
        if (file.exists()) file.delete()
        encrypted(context, file).openFileOutput().use { it.write(jpeg) }
        file.absolutePath
    } catch (e: Exception) {
        Log.e(TAG, "write failed", e)
        null
    }

    fun read(context: Context, path: String): ByteArray? = try {
        val file = File(path)
        if (!file.exists()) null
        else encrypted(context, file).openFileInput().use { it.readBytes() }
    } catch (e: Exception) {
        Log.e(TAG, "read failed: $path", e)
        null
    }

    fun delete(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).delete() }
    }

    /**
     * Remove images with no live outbox row, and any image older than
     * [MAX_AGE_MS] whatever its row's state. The record itself is kept.
     */
    fun sweep(context: Context) {
        val referenced = runCatching {
            com.example.slsHrms.local.HrmsDatabase.get(context).outbox().attachmentPaths().toSet()
        }.getOrDefault(emptySet())
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        dir(context).listFiles()?.forEach { file ->
            if (file.absolutePath !in referenced || file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }
}
