package com.example.slsHrms.util

import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.ImageView

/**
 * photo_html decoding, in one place.
 *
 * The backend stores a face photo in either shape depending on how it was
 * registered:
 *   1) an HTML wrapper — <img src="data:image/jpeg;base64,XXXX" />
 *   2) a raw base64 string — /9j/4AAQSk...
 *
 * AttendanceActivity.showEmployeePhoto() and AttendanceReportAdapter both grew
 * their own version of this; this is the shared one for new callers.
 */
fun base64FromPhotoHtml(photoHtml: String?): String? {
    if (photoHtml.isNullOrBlank()) return null
    val trimmed = photoHtml.trim()
    return when {
        trimmed.contains("base64,") ->
            Regex("""base64,([A-Za-z0-9+/=\s]+)""").find(trimmed)
                ?.groupValues?.get(1)?.replace("\\s".toRegex(), "")
        // No tags at all — treat the whole thing as the payload.
        !trimmed.contains('<') -> trimmed.replace("\\s".toRegex(), "")
        else -> null
    }?.takeIf { it.isNotEmpty() }
}

/**
 * Decode [photoHtml] into this ImageView, falling back to [fallbackRes] when it
 * is missing or unreadable. Decoding is guarded: photo_html is free-form text
 * from the DB and a truncated row must not take the screen down.
 */
fun ImageView.setPhotoHtml(photoHtml: String?, fallbackRes: Int) {
    val b64 = base64FromPhotoHtml(photoHtml)
    if (b64 == null) {
        setImageResource(fallbackRes)
        return
    }
    val bitmap = try {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }
    if (bitmap != null) setImageBitmap(bitmap) else setImageResource(fallbackRes)
}
