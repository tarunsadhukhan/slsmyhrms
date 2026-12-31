package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import com.example.slsHrms.api.ApiConfig
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.OutboxEntity
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.CacheControl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Makes the whole app offline-capable without touching a single screen.
 *
 * Writes: an allowlisted POST/PUT gets a `client_uuid` and the device capture
 * time stamped into its body. If the network is gone the request never leaves —
 * it is stored in the outbox and the caller gets a synthetic `202` that looks
 * exactly like a success, so the operator's workflow does not change.
 *
 * Reads: a GET made while offline is answered from the OkHttp disk cache, which
 * is why the master spinners on every screen still fill.
 *
 * ponytail: one interceptor instead of rewriting ~25 entry activities to go
 * through a repository. Same behaviour, ~1/20th of the diff, and a screen added
 * next month is offline-capable the moment its endpoint joins the allowlist.
 * Ceiling: a screen that needs the server-assigned row id back *immediately*
 * cannot be served this way — those are read back on the next online refresh.
 */
class OfflineInterceptor(private val appContext: Context) : Interceptor {

    companion object {
        private const val TAG = "OFFLINE_SYNC"

        const val HEADER_CLIENT_UUID = "X-Client-Uuid"
        const val HEADER_CAPTURED_AT = "X-Captured-At"
        const val HEADER_DEVICE_ID = "X-Device-Id"

        /** Set by OutboxPushWorker so its own replays are never re-queued. */
        const val HEADER_REPLAY = "X-Outbox-Replay"

        /**
         * Set by a screen that captured a face offline: an app-private file path.
         * Stripped before sending; the worker inlines the JPEG at upload time so
         * a ~200 KB blob never sits in the payload.
         */
        const val HEADER_OFFLINE_PHOTO = "X-Offline-Photo"

        const val FIELD_CLIENT_UUID = "client_uuid"
        const val FIELD_ENTRY_TIME = "entry_time"
        const val FIELD_SKEW = "clock_skew_secs"

        /** Marks a synthetic response so callers can tell "queued" from "saved". */
        const val FIELD_QUEUED = "queued"

        private val ISO: SimpleDateFormat
            get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

        fun isoNow(millis: Long = System.currentTimeMillis()): String =
            ISO.format(java.util.Date(millis))

        /** Cache window for master GETs replayed while offline. */
        private const val OFFLINE_CACHE_DAYS = 30

        /**
         * When the most recent cache-served GET was originally fetched, so the
         * offline banner can say "data as of <time>" on any screen without every
         * screen having to stamp its own reads. 0 = nothing served from cache yet.
         */
        @Volatile
        var lastCachedDataAt: Long = 0L
            private set
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val online = Connectivity.isOnline(appContext)

        if (original.method == "GET") {
            return proceedRead(chain, original, online)
        }

        val queueable = SyncEngine.isQueueable(original.url.encodedPath) &&
            original.header(HEADER_REPLAY) == null

        // Not queueable (or an outbox replay): still the best signal we get about
        // whether the server is answering, so keep the latch honest.
        if (!queueable) {
            return try {
                chain.proceed(original).also { Connectivity.noteServerReachable() }
            } catch (e: IOException) {
                Connectivity.noteServerUnreachable()
                throw e
            }
        }

        val prepared = stampIdempotency(original)
        val photoPath = original.header(HEADER_OFFLINE_PHOTO)
        val toSend = if (photoPath != null) {
            prepared.newBuilder().removeHeader(HEADER_OFFLINE_PHOTO).build()
        } else prepared

        // Known-offline: don't burn a timeout, queue straight away.
        if (!online) return queueAndFake(toSend, photoPath, "offline")

        return try {
            chain.proceed(toSend).also { Connectivity.noteServerReachable() }
        } catch (e: IOException) {
            // Network died mid-request. We cannot know whether the server saw it —
            // that is exactly what client_uuid is for, so queueing is safe.
            Connectivity.noteServerUnreachable()
            Log.w(TAG, "network failure on ${toSend.url.encodedPath}, queueing", e)
            queueAndFake(toSend, photoPath, e.javaClass.simpleName)
        }
    }

    // ── Reads ───────────────────────────────────────────────────────────────

    private fun proceedRead(chain: Interceptor.Chain, request: Request, online: Boolean): Response {
        // Only the attendance/onboarding reads fall back to cache. A production
        // screen must fail offline rather than fill with stale masters and then
        // refuse to save — a visible failure beats a screen that looks usable.
        if (!SyncEngine.isOfflineRead(request.url.encodedPath)) {
            return chain.proceed(request)
        }
        if (online) {
            return try {
                chain.proceed(request).also { Connectivity.noteServerReachable() }
            } catch (e: IOException) {
                // "Connected" but the server is unreachable (mill Wi-Fi with no
                // uplink, or mobile data with no route to the LAN). Fall back to
                // the cache rather than failing the screen — and latch it, so the
                // rest of this screen's requests skip the timeout entirely.
                Connectivity.noteServerUnreachable()
                cachedRead(chain, request)
            }
        }
        return cachedRead(chain, request)
    }

    /**
     * Serve from cache; on a miss (OkHttp answers only-if-cached misses with a
     * 504) retry any broader URL the policy allows, e.g. per-sub-department
     * designations widen to the branch-wide list the warm worker cached.
     */
    private fun cachedRead(chain: Interceptor.Chain, request: Request): Response {
        val response = chain.proceed(forceCache(request))
        if (response.code != 504) return noteCacheAge(response)
        val broader = SyncEngine.broaderCachedUrl(request.url) ?: return response
        response.close()
        return noteCacheAge(chain.proceed(forceCache(request.newBuilder().url(broader).build())))
    }

    private fun noteCacheAge(response: Response): Response {
        if (response.isSuccessful && response.networkResponse == null) {
            // sentRequestAtMillis on a cached response is when it was ORIGINALLY
            // fetched — exactly the "as of" the operator needs to see.
            lastCachedDataAt = response.sentRequestAtMillis
        }
        return response
    }

    private fun forceCache(request: Request): Request = request.newBuilder()
        .cacheControl(
            CacheControl.Builder()
                .onlyIfCached()
                .maxStale(OFFLINE_CACHE_DAYS, TimeUnit.DAYS)
                .build()
        )
        .build()

    // ── Writes ──────────────────────────────────────────────────────────────

    /**
     * Add the idempotency key to the body and headers. Done for online requests
     * too: a response lost on a flaky link is exactly the case the key exists for.
     *
     * The capture time is NOT stamped into the body here. A request that reaches
     * the server live keeps being timestamped by the server clock, as it always
     * was — the device clock is only trusted when it is the only clock we have,
     * i.e. for a record that sat in the queue (see [queueAndFake]).
     */
    private fun stampIdempotency(request: Request): Request {
        val now = System.currentTimeMillis()
        val body = readJsonBody(request)
        val uuid = body?.get(FIELD_CLIENT_UUID)?.takeIf { !it.isJsonNull }?.asString
            ?: UUID.randomUUID().toString()

        val builder = request.newBuilder()
            .header(HEADER_CLIENT_UUID, uuid)
            .header(HEADER_CAPTURED_AT, isoNow(now))
            .header(HEADER_DEVICE_ID, DeviceId.get(appContext))

        if (body != null) {
            body.addProperty(FIELD_CLIENT_UUID, uuid)
            builder.method(
                request.method,
                body.toString().toRequestBody(JSON_MEDIA)
            )
        }
        return builder.build()
    }

    private fun queueAndFake(request: Request, photoPath: String?, reason: String): Response {
        val body = readJsonBody(request) ?: JsonObject()
        val uuid = request.header(HEADER_CLIENT_UUID) ?: UUID.randomUUID().toString()
        val path = request.url.encodedPath
        val now = System.currentTimeMillis()

        // This record will not reach the server for a while, so the device clock
        // is the only record of when it actually happened. Without this, every
        // offline punch would be stamped with its upload time, not its punch time.
        if (!body.has(FIELD_ENTRY_TIME)) body.addProperty(FIELD_ENTRY_TIME, isoNow(now))
        // Carry the observed skew so a wrong device clock is visible in the data
        // rather than silently believed.
        val skew = SyncEngine.clockSkewSecs(appContext)
        if (skew != 0) body.addProperty(FIELD_SKEW, skew)

        val row = OutboxEntity(
            clientUuid = uuid,
            entityType = SyncEngine.entityType(path),
            endpoint = SyncEngine.normalizePath(path),
            httpMethod = request.method,
            payloadJson = body.toString(),
            attachmentPath = photoPath,
            businessKey = businessKey(body),
            branchId = body.intOrNull("branch_id") ?: 0,
            tenant = ApiConfig.getTenant(appContext),
            userId = body.intOrNull("user_id") ?: 0,
            capturedAt = now,
            createdAt = now,
            strictOrder = SyncEngine.isStrictOrder(path)
        )

        try {
            HrmsDatabase.get(appContext).outbox().insert(row)
            SyncEngine.requestPush(appContext)
        } catch (e: Exception) {
            // If we cannot even queue it, the caller must see a real error —
            // silently swallowing an entry is the one unacceptable outcome.
            Log.e(TAG, "outbox insert failed", e)
            throw IOException("Could not save offline: ${e.message}", e)
        }

        Log.i(TAG, "queued ${row.entityType} uuid=$uuid ($reason)")

        // Echo the payload back so screens that display fields from the response
        // ("Attendance marked for {emp_name}") keep working unchanged.
        body.addProperty("status", "success")
        body.addProperty(FIELD_QUEUED, true)
        body.addProperty("message", "Saved offline — will upload automatically")

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(202)
            .message("Queued offline")
            .body(body.toString().toResponseBody(JSON_MEDIA))
            .sentRequestAtMillis(now)
            .receivedResponseAtMillis(now)
            .build()
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun readJsonBody(request: Request): JsonObject? {
        val body = request.body ?: return null
        val type = body.contentType()?.subtype
        if (type != null && !type.contains("json")) return null
        return try {
            val buffer = Buffer()
            body.writeTo(buffer)
            val text = buffer.readUtf8().trim()
            if (!text.startsWith("{")) null
            else JsonParser.parseString(text).asJsonObject
        } catch (e: Exception) {
            null
        }
    }

    /** Short label for the Sync Center list; first field that identifies the row. */
    private fun businessKey(body: JsonObject): String {
        val parts = listOf("emp_code", "mc_no", "trolly_no", "shr_name")
            .mapNotNull { body.strOrNull(it) }
        val date = listOf("attendance_date", "entry_date", "date", "prod_date")
            .firstNotNullOfOrNull { body.strOrNull(it) }
        val label = (parts + listOfNotNull(date)).joinToString(" · ")
        return label.ifBlank { "—" }
    }
}

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaTypeOrNull()

internal fun JsonObject.strOrNull(key: String): String? =
    get(key)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

internal fun JsonObject.intOrNull(key: String): Int? =
    get(key)?.takeIf { !it.isJsonNull }?.let {
        runCatching { it.asInt }.getOrNull()
    }

/** Stable per-install id, so the server can tell which handset sent a record. */
object DeviceId {
    private const val PREFS = "sync_device"
    private const val KEY = "device_id"

    fun get(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it }
        val fresh = UUID.randomUUID().toString().take(16)
        prefs.edit().putString(KEY, fresh).apply()
        return fresh
    }
}
