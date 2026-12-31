package com.example.slsHrms.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

/**
 * "Is there a network right now?" plus a callback when one appears.
 *
 * ponytail: no observer class, no LiveData wrapper — ConnectivityManager already
 * is the observable. This is the two calls the rest of the app actually needs.
 */
object Connectivity {

    @Volatile private var registered = false

    // ── Server reachability ─────────────────────────────────────────────────
    // "Android has a network" is not "our server answers". A phone on mobile
    // data at a mill has a validated internet connection and no route at all to
    // the LAN backend — and in that state every request paid the full connect
    // timeout before falling back to cache. Six master GETs on one screen meant
    // a minute of apparent hang, with the banner still reporting "All synced"
    // because the network was, technically, fine.
    //
    // So the first timeout latches the server as unreachable and everything
    // after it takes the offline path immediately. Any success clears the latch,
    // and it expires on its own so a server that comes back is picked up without
    // the user doing anything.
    private const val UNREACHABLE_FOR_MS = 60_000L

    @Volatile private var serverDownSince = 0L

    /** Called by OfflineInterceptor when a request cannot reach the server. */
    fun noteServerUnreachable() {
        serverDownSince = System.currentTimeMillis()
    }

    /** Called by OfflineInterceptor on any completed exchange. */
    fun noteServerReachable() {
        serverDownSince = 0L
    }

    private fun serverRecentlyUnreachable(): Boolean {
        val since = serverDownSince
        if (since == 0L) return false
        if (System.currentTimeMillis() - since > UNREACHABLE_FOR_MS) {
            serverDownSince = 0L   // expired — let the next request re-probe
            return false
        }
        return true
    }

    /**
     * True when the app should behave as if it is online: a network exists AND
     * the server has not just failed to answer.
     */
    fun isOnline(context: Context): Boolean =
        hasNetwork(context) && !serverRecentlyUnreachable()

    /** Network presence only, ignoring whether the server answers. */
    fun hasNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true   // can't tell → assume online and let the request decide
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            // NET_CAPABILITY_VALIDATED is deliberately NOT required. This backend
            // lives on the mill LAN (see ApiConfig's default 192.168.x.x host);
            // Android marks a Wi-Fi with no public-internet uplink as unvalidated,
            // which would make the app queue every write while the server is
            // sitting one hop away and perfectly reachable. "Has a network" is the
            // question here — if the server is actually down, the IOException path
            // queues the write anyway.
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    /** Kick [onAvailable] every time a usable network appears. Call once. */
    fun observe(context: Context, onAvailable: () -> Unit) {
        if (registered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // A different network may well reach the server — drop the
                    // latch so the next request actually tries.
                    noteServerReachable()
                    onAvailable()
                }
            })
            registered = true
        } catch (_: Exception) {
            // Some OEM ROMs throw when too many callbacks are registered; the
            // periodic worker is the fallback trigger, so this is not fatal.
        }
    }
}
