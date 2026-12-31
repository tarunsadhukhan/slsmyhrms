package com.example.slsHrms.face

import android.content.Context

/**
 * Per-device face settings (the ⚙ on the recognise screen) + the punch cooldown clock.
 * Threshold is an operator override of the server-pushed sync_client_config value;
 * null means "use the server's".
 */
object FacePrefs {

    private const val PREFS = "face_camera"
    const val DEFAULT_COOLDOWN_SEC = 60

    private fun sp(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun useFront(context: Context): Boolean = sp(context).getBoolean("front", false)
    fun setUseFront(context: Context, front: Boolean) = sp(context).edit().putBoolean("front", front).apply()

    /** Minimum cosine similarity to accept a match, or null = server value. */
    fun threshold(context: Context): Float? =
        sp(context).getFloat("threshold", -1f).takeIf { it > 0f }

    fun setThreshold(context: Context, value: Float?) = sp(context).edit().apply {
        if (value == null) remove("threshold") else putFloat("threshold", value)
    }.apply()

    /** Do not face-mark the same employee again within this many seconds of a punch. */
    fun cooldownSec(context: Context): Int = sp(context).getInt("cooldown", DEFAULT_COOLDOWN_SEC)
    fun setCooldownSec(context: Context, sec: Int) = sp(context).edit().putInt("cooldown", sec).apply()

    // ponytail: in-memory clock, keyed by emp code. Survives across screen
    // launches (one process), resets on app restart — the server's duplicate
    // rule is the real backstop.
    private val lastPunch = HashMap<String, Long>()

    /** Call when an attendance for [empCode] is actually submitted. */
    @Synchronized
    fun notePunch(empCode: String) { lastPunch[empCode] = System.currentTimeMillis() }

    /** Seconds since [empCode] was last punched from this device, or null if never. */
    @Synchronized
    fun secondsSincePunch(empCode: String): Long? =
        lastPunch[empCode]?.let { (System.currentTimeMillis() - it) / 1000 }
}
