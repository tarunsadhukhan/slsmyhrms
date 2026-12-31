# Offline-First Attendance & Entries — Implementation Plan

## Overview

Make AppHrms usable with **no network at all**, then heal itself when the connection returns:

- **Face recognition runs on the device** when offline (TFLite embedding model), while the existing server-side `dlib` / `face_recognition` matching stays authoritative when online — a **hybrid** setup.
- **Every entry screen** (attendance + all production entries) writes to a local database first and enqueues the record in a generic **outbox**.
- When the network is available, a background worker **uploads the outbox** (push sync) and **refreshes local masters** (pull sync) automatically — no user action needed.
- Nothing about the operator's workflow changes when the net drops. Only a small "offline / N pending" badge appears.

Decisions taken up front:

| Decision | Choice |
|---|---|
| Offline scope | Attendance **and** all entry screens, via one shared sync framework |
| Face matching | **Hybrid** — server `dlib` when online, on-device TFLite when offline |
| Scale | 500 – 3,000 employees matched per device/branch |
| Local storage | Room (SQLite) + SQLCipher, plus WorkManager for background sync |

---

## Current State (what exists today)

| Piece | Today | Implication |
|---|---|---|
| `FaceValidateActivity.kt` | CameraX + ML Kit detection + blink liveness → base64 JPEG → `POST /check-face` | Liveness and capture are already on-device and reusable. Only the *matching* step is network-bound. |
| `app.py` `/check-face`, `/attendance` | `face_recognition` (dlib, 128-d) compares against `employee_face_mst.face_embedding` (JSON) | dlib cannot run on Android → needs a second, mobile-friendly embedding space. |
| `employee_face_mst` | `eb_id, face_embedding (JSON 128-d), photo_html (base64 JPEG), active` | The original enrolment photo is stored → mobile embeddings can be **backfilled server-side**, no re-enrolment of workers. |
| `mark-attendance` | Inserts `daily_attendance` with `entry_time = server NOW()` | **Must accept a client `entry_time`**, otherwise every offline punch is stamped with the sync time, not the punch time. |
| All entry activities | Direct `RetrofitClient...enqueue { }` per screen; masters loaded on every screen open | No caching layer, no queue. Everything hard-fails offline. |
| Local storage | `SharedPreferences` only (`LoginPrefs`, `api_config`, permissions cache) | No Room, no WorkManager yet — both are new dependencies. |

---

## Target Architecture

```
┌──────────────────────── Activity / UI ────────────────────────┐
│  AttendanceActivity, WindingEntryActivity, SpgDoffEntry1…     │
│  + OfflineBanner, SyncCenterActivity                          │
└────────────────────────────┬──────────────────────────────────┘
                             │  (never calls Retrofit directly)
┌────────────────────────────▼──────────────────────────────────┐
│  Repository layer                                             │
│  MastersRepository · AttendanceRepository · EntryRepository    │
│  read → Room ; write → Room + Outbox                          │
└──────────┬───────────────────────────────┬────────────────────┘
           │                               │
┌──────────▼──────────┐        ┌───────────▼───────────────────┐
│  Room (SQLCipher)   │        │  SyncEngine (WorkManager)     │
│  masters cache      │◄───────┤  MastersPullWorker            │
│  outbox             │───────►│  OutboxPushWorker             │
│  face_embeddings    │        │  ConnectivityObserver         │
└──────────┬──────────┘        └───────────┬───────────────────┘
           │                               │  Retrofit / OkHttp
┌──────────▼──────────┐        ┌───────────▼───────────────────┐
│  FaceEngine         │        │  Flask backend (app.py)       │
│  ML Kit detect      │        │  /sync/masters  /check-face   │
│  + TFLite embed     │        │  existing entry endpoints     │
│  + cosine match     │        │  + client_uuid idempotency    │
└─────────────────────┘        └───────────────────────────────┘
```

**Rule:** after this work, no Activity calls `RetrofitClient` directly. Everything goes through a repository, so "offline" is an implementation detail the screens never see.

---

## Part A — Local Database (Room)

New package `com.infosky.apphrms.local`.

### A1. Outbox — the core table

```kotlin
@Entity(tableName = "outbox", indices = [
    Index(value = ["client_uuid"], unique = true),
    Index(value = ["status", "entity_type", "created_at"])
])
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "client_uuid")   val clientUuid: String,   // UUID v4, generated at capture
    @ColumnInfo(name = "entity_type")   val entityType: String,   // "attendance", "doff_winding", …
    @ColumnInfo(name = "endpoint")      val endpoint: String,     // ApiRoutes constant
    @ColumnInfo(name = "http_method")   val httpMethod: String,   // POST / PUT
    @ColumnInfo(name = "payload_json")  val payloadJson: String,  // exact request body
    @ColumnInfo(name = "attachment_path") val attachmentPath: String? = null, // offline face JPEG
    @ColumnInfo(name = "business_key")  val businessKey: String,  // for display + local dedupe
    @ColumnInfo(name = "branch_id")     val branchId: Int,
    @ColumnInfo(name = "tenant")        val tenant: String,
    @ColumnInfo(name = "user_id")       val userId: Int,
    @ColumnInfo(name = "captured_at")   val capturedAt: Long,     // epoch millis, device clock
    @ColumnInfo(name = "created_at")    val createdAt: Long,
    @ColumnInfo(name = "strict_order")  val strictOrder: Boolean, // block the queue on failure?
    @ColumnInfo(name = "status")        val status: String,       // PENDING/SENDING/SYNCED/FAILED/CONFLICT
    @ColumnInfo(name = "attempt_count") val attemptCount: Int = 0,
    @ColumnInfo(name = "last_attempt_at") val lastAttemptAt: Long? = null,
    @ColumnInfo(name = "last_error")    val lastError: String? = null,
    @ColumnInfo(name = "server_id")     val serverId: Long? = null,
    @ColumnInfo(name = "synced_at")     val syncedAt: Long? = null
)
```

Status machine: `PENDING → SENDING → SYNCED` · `SENDING → FAILED` (retryable) · `SENDING → CONFLICT` (server rejected, needs a human).

### A2. Masters cache tables

One entity per master, all carrying `branch_id` + `updated_at` so pulls can be incremental:

`employees` (eb_id, emp_code, name, branch_id, department_id, designation_id, active) ·
`departments` · `designations` · `spells` · `machines` (with designation_id mapping) ·
`qualities` (doff / winding / spreader / finishing variants) · `trollies` (no + tare + bucket wt) ·
`leave_types` · `status_mst` · `menu_permissions` · `company_branch`.

### A3. Face tables

```kotlin
@Entity(tableName = "face_embedding", primaryKeys = ["eb_id", "slot"])
data class FaceEmbeddingEntity(
    val ebId: Int,
    val slot: Int,                 // up to 3 faces per employee (existing backend limit)
    val empCode: String,
    val empName: String,
    val branchId: Int,
    val vector: ByteArray,         // 192 floats little-endian, L2-normalised
    val modelVersion: String,      // "mobilefacenet-v1"
    val updatedAt: Long
)
```

3,000 employees × 3 slots × 192 floats × 4 bytes ≈ **6.9 MB** — comfortably held in RAM as a flat `FloatArray` for the scan.

### A4. Sync bookkeeping

`sync_state(table_name PK, last_pulled_at, last_server_time, row_count, last_error)`.

### A5. Encryption

Face embeddings are biometric data. The Room DB is opened through **SQLCipher** (`net.zetetic:sqlcipher-android`), with the passphrase generated once and stored in `EncryptedSharedPreferences` (Android Keystore-backed). On logout or branch switch, the DB's face + masters tables are wiped (the outbox is **not** wiped — see "Safety rails").

---

## Part B — Hybrid Face Recognition

### B1. Why two embedding spaces

`face_recognition` (dlib ResNet, 128-d) has no Android build. The mobile path uses **MobileFaceNet** (TFLite, ~5 MB, 112×112 input, 192-d output). The two vector spaces are not comparable, so each face row carries **both**:

| Column | Produced by | Used by |
|---|---|---|
| `face_embedding` (existing) | server, dlib | `/check-face` when the device is online |
| `face_embedding_mobile` (new) | MobileFaceNet | on-device offline matching |
| `mobile_model_ver` (new) | — | lets a future model swap trigger a re-embed |

### B2. Backfill — no worker re-enrolment needed

`employee_face_mst.photo_html` already holds the original base64 enrolment JPEG. A one-off server script re-runs those images through the **same** MobileFaceNet weights (via `onnxruntime` or `tflite-runtime` on the Flask host) and fills `face_embedding_mobile`. New enrolments through `OnBoardingActivity` additionally compute the mobile embedding **on the device** and upload it with `/onboarding/register-face`, so the two paths stay in sync going forward.

### B3. On-device pipeline

Reuse everything `FaceValidateActivity` already does — CameraX, ML Kit detection, the blink liveness gate — and replace only the final step:

1. ML Kit gives the bounding box + landmarks (left eye, right eye, nose, mouth).
2. **Align**: rotate so the eye line is horizontal, crop with a 20% margin, scale to 112×112.
3. **Embed**: TFLite interpreter (NNAPI delegate when available, 2 threads otherwise) → 192-d float vector → L2-normalise.
4. **Match**: cosine similarity against the in-memory `FloatArray` of cached embeddings for the current branch. ~3,000 × 3 comparisons ≈ **5–15 ms** on a mid-range phone.

### B4. Accept / reject thresholds

```
ACCEPT   : bestSim >= 0.62  AND  (bestSim - secondBestSim) >= 0.05
REVIEW   : 0.55 <= bestSim < 0.62      → accept but flag needs_review = 1
REJECT   : bestSim < 0.55              → "Face not recognised — use manual entry"
```

Thresholds go in a `remote_config`-style row in `sync_state` so they can be tuned from the backend without a rebuild. **Calibrate them on real enrolment photos before the pilot** (see Part G).

### B5. Server re-verification of offline matches

An offline match is the weaker of the two engines, so it is never final. **Confirmed policy: the capture JPEG is uploaded for offline matches only** — online matches already go through dlib on the server and need no photo retained.

- The offline capture JPEG is stored locally (app-private, encrypted volume) and uploaded **with** the queued attendance record.
- On sync, the backend re-runs dlib on that image against `face_embedding`. Result is written to `daily_attendance` as `face_verify_status` = `MATCH` / `MISMATCH` / `NO_FACE`.
- `attendance_source` for these rows is `'FaceOffline'`, so reports can distinguish them.
- Mismatches surface in a supervisor review list rather than being auto-deleted — the attendance stands, but it is auditable.
- **Local retention**: the JPEG is deleted the instant the record reaches `SYNCED`. A `CONFLICT`/`FAILED` record keeps its photo until the operator resolves or discards it, with a hard 14-day sweeper that deletes the image but keeps the record.
- **Server retention**: the uploaded JPEG lives in `PHOTO_DIR/offline_verify/<yyyy-mm>/` and is purged by a nightly job after **30 days**, once `face_verify_status` is set. Only the verdict is kept long-term, not the image. Make this window a config constant so the client's data policy can shorten it without a code change.
- Photos are never uploaded for `MANUAL` entries, and never for online face matches.

---

## Part C — Sync Engine

### C1. Push (outbox → server)

`OutboxPushWorker` (WorkManager, `NetworkType.CONNECTED`, unique work `outbox-push`, `ExistingWorkPolicy.KEEP`):

1. Claim up to N (default 25) `PENDING` rows, oldest first, **grouped by `entity_type`**.
2. Per row: POST `payload_json` to `endpoint` with headers `X-Tenant`, `X-Client-Uuid`, `X-Captured-At`.
3. Outcome handling:
   - `2xx` → `SYNCED`, store `server_id`, delete the attachment.
   - `409 Conflict` with `already_exists` → treat as **success** (idempotent replay).
   - `4xx` validation → `CONFLICT`, no retry, message shown in Sync Center.
   - `5xx` / IO / timeout → `attempt_count++`, exponential backoff (30 s → 1 m → 5 m → 15 m → 1 h, cap 6 h). After 10 attempts → `FAILED` (manual retry still possible).
4. `strict_order = true` entity types (anything that mutates running stock: drawing meter, roll stock, spreader issue, trolly weights) **stop the whole queue for that entity type** on the first failure, so records never land out of order. Other types keep flowing.

Triggers: connectivity regained (`ConnectivityObserver` → enqueue), app foreground, after every local save, and a periodic 15-minute safety net.

### C2. Pull (server → masters cache)

New backend endpoint:

```
GET /sync/masters?branch_id=<id>&since=<iso8601>
→ { server_time: "...",
    tables: { employees:[...], departments:[...], spells:[...], machines:[...],
              qualities:[...], trollies:[...], leave_types:[...], status_mst:[...] },
    deleted: { employees:[eb_id...], ... } }
```

- Delta-driven off each table's existing `update_date_time`; tables without one fall back to a full pull (they're all small).
- `MastersPullWorker` runs on app start (if online), on connectivity regained, and every 6 hours.
- Face embeddings pull separately (they're the heavy payload) via
  `GET /sync/face-embeddings?branch_id=&since=` → `[{eb_id, emp_code, name, slot, embedding_mobile:[…], model_ver, updated_at}]`, gzip-compressed, paged 200 rows at a time. ~3,000 employees ≈ 2–3 MB on first pull, near-zero afterwards.

### C3. Idempotency — the piece that makes retries safe

Every transaction table gets a `client_uuid VARCHAR(36) NULL` column with a **UNIQUE index**. Every POST endpoint:

```python
client_uuid = data.get('client_uuid') or request.headers.get('X-Client-Uuid')
if client_uuid:
    cursor.execute("SELECT id FROM daily_attendance WHERE client_uuid=%s", (client_uuid,))
    row = cursor.fetchone()
    if row:                                  # replay of an already-accepted record
        return jsonify({'status':'success','id':row['id'],'duplicate':True}), 200
```

Without this, a response lost on a flaky link produces a double punch on the retry. This is non-negotiable and should land **before** any offline queueing ships.

### C4. Time handling

- `mark-attendance` must accept `entry_time` (ISO-8601 with offset) and use it instead of `NOW()`; keep `NOW()` only as the fallback when the field is absent.
- Store the server receipt time separately (`sync_received_time`) so the gap between punch and sync is visible.
- Guard against a wrong device clock: if `|device_time − server_time|` > 5 minutes at login/sync, show a warning banner and record the observed skew on the queued rows.

### C5. Duplicate punches across devices

An offline device can't know an employee already punched on another device. Server-side dedupe on `(eb_id, attendance_date, spell)`: on collision, keep the **earliest** `entry_time`, mark the later one `is_active = 0, dup_of = <id>`, and return success so the device stops retrying.

---

## Part D — Screen-by-Screen Offline Behaviour

Each screen falls into one of three tiers.

### Tier 1 — Fully offline (capture + read from cache)

| Screen | Notes |
|---|---|
| `AttendanceActivity` | Masters from cache; face match on-device; queue `mark-attendance` |
| `FaceValidateActivity` | Online → `/check-face`; offline → local matcher (same UI) |
| `AttendanceChecklistActivity`, `EmpWiseAttendanceActivity` | Read from cache + local outbox rows |
| `LeaveEntryActivity` | Leave types cached; entry queued |
| `WeightEntryActivity`, `WindingEntryActivity`, `ContWindingEntryActivity`, `NewDoffEntryActivity`, `SpgDoffEntry1Activity`, `SpellWiseFrameEntryActivity`, `SpgRunningHoursActivity` | Machines / qualities / spells cached; entries queued |
| `JuteReceivedActivity`, `OtherEntriesActivity` | Simple inserts, queue directly |

### Tier 2 — Offline with a cached snapshot (server re-validates on sync)

| Screen | What it depends on | Offline approach |
|---|---|---|
| `DrawingMeterEntryActivity` | `drawing/opening-meter` | Cache last closing meter per machine/shed; compute the next opening locally; server recomputes on sync and flags mismatch |
| `RollStockActivity`, `BalesProductionEntryActivity`, `BalesIssueEntryActivity` | live stock balance | Cache the balance snapshot + apply queued deltas locally; show "provisional" tag; server is authoritative |
| `SpreaderProdEntryActivity`, `SpreaderIssueEntryActivity` | `spreader/quality-stock` | Same snapshot + local delta pattern |
| `AssortingEntryActivity` | `assorting/validate-trolly` | Validate against the cached trolly master; server revalidates |
| `DoffLastQualityByMc` lookups | last quality per machine | Cache per machine; user can override |

These screens show a small "provisional — will be confirmed on sync" note so operators know a stock figure may shift.

### Tier 3 — Online only (reports & dashboards)

`DashboardActivity` cards, `AttendanceDashboardActivity`, `AttendanceReportActivity`, `SPG1/WE2 quality-shift reports`, `AttendanceUpdateActivity` (editing historical records).

Behaviour offline: show the **last successfully fetched result** with a "as of <time>" stamp, and a clear "needs connection to refresh" state. Editing historical rows offline is deliberately out of scope — it invites conflicts with no upside for a shop-floor operator.

### Tier 4 — Menu permissions (cache with a staleness ladder)

Permissions are the one cached thing where being stale is a *security* problem, not just a freshness problem — a revoked user stays revoked only after the next pull. But a mill phone that can't open the attendance screen because it hasn't seen the server today is worse. The ladder:

| Cache age | Behaviour |
|---|---|
| 0–7 days | Trust the cached permission set fully, silently |
| 7–14 days | Trust it, but show a "permissions last checked N days ago" banner |
| > 14 days | **Restricted mode**: attendance + the entry screens already granted stay usable (so production never stops), but master-data screens, edits and deletes are locked until one successful sync |

Permissions are re-pulled on every app foreground when online, on login, and as part of `/sync/masters`. A logout, role change or `403` from any endpoint forces an immediate re-pull. Make the 7/14-day numbers server-driven config, not constants.

---

## Part E — UI Changes

1. **Offline banner** — a thin strip added to the shared toolbar: `⚡ Offline · 12 pending`. Tapping opens the Sync Center.
2. **`SyncCenterActivity`** (new):
   - Header: connection state, last successful pull, last successful push.
   - Counters: Pending / Failed / Conflict / Synced today.
   - List grouped by entity type, each row showing business key, capture time, attempt count, last error.
   - Actions: **Sync now**, **Retry** (per row / all failed), **Edit & resend** (opens the source screen pre-filled), **Discard** (confirmation + reason, audit-logged).
3. **Per-row pending marker** — summary lists on entry screens show queued rows inline with a clock icon, so an operator sees their own entry immediately.
4. **First-run gate** — the app refuses to go into offline capture until the first successful masters + face-embedding pull has completed for the branch ("Setup required — connect once to download employee data").
5. **Face screen** — when matching locally the status line reads "Matched offline — will be verified on sync", and low-confidence (REVIEW band) matches ask for a one-tap confirmation of the employee name.
6. **Permission staleness notice** — a one-line banner on the dashboard when the cached menu permissions are older than 7 days ("Permissions last checked 9 days ago — connect to refresh"), escalating to the restricted mode described in Part D.

---

## Part F — Backend Changes (`app.py` + `src/` blueprints)

### F1. Schema migration (`database/migration_offline_sync.sql`)

```sql
-- 1. Idempotency key on every transaction table
ALTER TABLE daily_attendance            ADD COLUMN client_uuid VARCHAR(36) NULL,
                                        ADD COLUMN entry_source_time DATETIME NULL,
                                        ADD COLUMN sync_received_time DATETIME NULL,
                                        ADD COLUMN face_verify_status VARCHAR(12) NULL,
                                        ADD COLUMN needs_review TINYINT(1) DEFAULT 0,
                                        ADD COLUMN dup_of BIGINT NULL,
                                        ADD UNIQUE KEY uq_daily_attendance_uuid (client_uuid);
-- repeat the client_uuid column + unique key for:
--   daily_ebmc_attendance, daily_doff_frames_winding, daily_doff_*, weight_*,
--   spreader_*, balesproduction_*, assorting_*, jute_received_*, drawing_*,
--   leave_transactions

-- 2. Mobile face embeddings
ALTER TABLE employee_face_mst ADD COLUMN face_embedding_mobile MEDIUMTEXT NULL,
                              ADD COLUMN mobile_model_ver VARCHAR(32) NULL,
                              ADD COLUMN mobile_embed_updated DATETIME NULL;

-- 3. Make delta pulls possible where update timestamps are missing
--    (check each master table; add `update_date_time DATETIME` + trigger/default where absent)
```

### F2. New / changed endpoints

| Route | Method | Purpose |
|---|---|---|
| `/sync/masters` | GET | Delta pull of all master tables for a branch |
| `/sync/face-embeddings` | GET | Paged mobile embeddings for a branch |
| `/sync/time` | GET | Server clock, for skew detection |
| `/sync/ack` | POST | Optional batch ack (phase 5 optimisation) |
| `/mark-attendance` | POST | **Changed** — accepts `client_uuid`, `entry_time`, `face_image_b64`, `match_confidence`, `matched_offline` |
| `/check-face` | POST | Unchanged |
| `/onboarding/register-face` | POST | **Changed** — accepts `embedding_mobile` + `mobile_model_ver` from the device |
| all entry POST routes | POST | **Changed** — `client_uuid` idempotency guard (a shared decorator, ~15 lines, applied to each) |

### F3. Backfill script (`tools/backfill_mobile_embeddings.py`)

Iterates `employee_face_mst` rows with `face_embedding_mobile IS NULL`, decodes `photo_html`, detects + aligns the face, runs MobileFaceNet through `onnxruntime`, writes the 192-d vector as JSON. Idempotent, resumable, and safe to re-run after a model version bump.

---

## Part G — Validation Before Rollout

The whole plan rests on one unproven assumption: **that MobileFaceNet matches your enrolled faces well enough**. Test that first, on real data, before writing app code.

1. Export ~200 enrolment photos from `employee_face_mst.photo_html`.
2. Capture 3–5 fresh shop-floor photos each for ~30 of those employees (real lighting, dust, caps, masks).
3. Score every fresh photo against the full 200-person gallery with MobileFaceNet.
4. Report: rank-1 accuracy, false-accept rate at the proposed 0.62 threshold, and the score distribution for genuine vs impostor pairs.
5. Only then fix the thresholds in B4. If rank-1 lands below ~95%, switch to a heavier model (e.g. an ArcFace/ResNet TFLite build, ~25 MB) before proceeding.

This is a half-day of scripting and it de-risks the largest unknown in the project.

---

## Part H — Dependencies

`gradle/libs.versions.toml` additions:

```toml
room = "2.6.1"
work = "2.9.1"
coroutines = "1.8.1"
tflite = "2.16.1"
sqlcipher = "4.6.1"
ksp = "1.9.24-1.0.20"
```

```kotlin
// app/build.gradle.kts
implementation("androidx.room:room-runtime:2.6.1")
implementation("androidx.room:room-ktx:2.6.1")
ksp("androidx.room:room-compiler:2.6.1")
implementation("androidx.work:work-runtime-ktx:2.9.1")
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
implementation("org.tensorflow:tensorflow-lite:2.16.1")
implementation("org.tensorflow:tensorflow-lite-support:0.4.4")
implementation("net.zetetic:sqlcipher-android:4.6.1")
implementation("androidx.security:security-crypto:1.1.0-alpha06")
```

Plus `app/src/main/assets/mobilefacenet.tflite` (~5 MB) and `aaptOptions { noCompress "tflite" }`.

APK size impact: roughly **+7–9 MB**.

---

## Part I — New & Changed Files

### New (Android)

```
local/
  HrmsDatabase.kt, DatabaseKeyProvider.kt
  entity/  OutboxEntity, EmployeeEntity, DepartmentEntity, SpellEntity,
           MachineEntity, QualityEntity, TrollyEntity, FaceEmbeddingEntity,
           SyncStateEntity, MasterSnapshotEntity
  dao/     OutboxDao, MastersDao, FaceDao, SyncStateDao
sync/
  SyncEngine.kt, OutboxPushWorker.kt, MastersPullWorker.kt,
  FaceEmbeddingPullWorker.kt, ConnectivityObserver.kt,
  BackoffPolicy.kt, SyncStatus.kt, IdempotencyKeys.kt
face/
  FaceEmbedder.kt (TFLite), FaceAligner.kt, FaceMatcher.kt, FaceGallery.kt
repo/
  MastersRepository.kt, AttendanceRepository.kt, EntryRepository.kt
ui/
  SyncCenterActivity.kt + activity_sync_center.xml + item_sync_row.xml
  OfflineBannerView.kt
HrmsApp.kt   (Application class — DB init, WorkManager scheduling, observer)
```

### Changed (Android)

`AttendanceActivity`, `FaceValidateActivity`, `OnBoardingActivity`, `DashboardActivity` (banner + Sync Center entry), and every entry activity listed in Part D Tier 1/2 (each becomes a repository call instead of a Retrofit call), `ApiRoutes`, `ApiService`, `RetrofitClient` (add `X-Client-Uuid` interceptor), `AndroidManifest.xml` (Application class, `ACCESS_NETWORK_STATE`).

### New / changed (backend)

`database/migration_offline_sync.sql`, `src/sync/routes.py` (new blueprint), `tools/backfill_mobile_embeddings.py`, `tools/eval_mobile_face_model.py`, and the `client_uuid` decorator applied across `app.py` + existing blueprints.

---

## Part J — Phases

| Phase | Scope | Output | Rough effort |
|---|---|---|---|
| **0. Validate** | Part G model evaluation on real photos | Accuracy report + fixed thresholds | 0.5 day |
| **1. Backend foundation** | Migration, `client_uuid` idempotency everywhere, `entry_time` on mark-attendance, `/sync/time` | Retry-safe API | 2 days |
| **2. Local core** | Room + SQLCipher, outbox, repositories, connectivity observer, WorkManager wiring | Framework, nothing user-visible | 3 days |
| **3. Masters pull** | `/sync/masters`, `/sync/face-embeddings`, pull workers, first-run gate | App opens and works from cache | 2–3 days |
| **4. Attendance offline** | TFLite embedder + aligner + matcher, `FaceValidateActivity` hybrid path, offline mark-attendance, server re-verification | **Attendance works with no net** | 4–5 days |
| **5. Sync Center** | Banner, Sync Center screen, retry / edit / discard, pending rows in summaries | Operators can see and fix the queue | 2 days |
| **6. Entry screens** | Tier 1 screens first, then Tier 2 with snapshot logic | All entries work offline | 5–7 days |
| **7. Hardening** | Encryption audit, purge on logout, clock-skew handling, telemetry, test matrix | Pilot-ready | 2–3 days |

Total ≈ **4–5 weeks** of focused work. Phases 1–4 alone (≈2.5 weeks) deliver the headline capability: attendance that never stops.

---

## Part K — Test Matrix

| # | Scenario | Expected |
|---|---|---|
| 1 | Airplane mode, mark 20 attendances, restore net | All 20 upload once, correct `entry_time` for each, no duplicates |
| 2 | Kill the app mid-upload | Row stays `SENDING`, is reclaimed as `PENDING` on next start, uploads once |
| 3 | Server returns 500 for one record | That record backs off and retries; others still upload |
| 4 | Server returns 400 (bad department) | Record → `CONFLICT`, appears in Sync Center with the message, queue keeps moving |
| 5 | Same employee punched offline on two devices | Server keeps the earliest, flags the later `dup_of`, both devices report success |
| 6 | Duplicate upload of the same `client_uuid` | Second call returns `duplicate: true`, no second row |
| 7 | Offline face match on an unenrolled person | Rejected below threshold, manual entry offered |
| 8 | Offline match of a look-alike pair | Margin rule rejects, or REVIEW band asks for confirmation |
| 9 | Printed photo held to the camera | Blink liveness gate rejects (existing behaviour, must survive the refactor) |
| 10 | Device clock set 2 days back | Skew warning shown, skew recorded, server keeps its own receipt time |
| 11 | 3,000-employee gallery load | Screen opens in < 1.5 s, match in < 50 ms |
| 12 | Reinstall the app with a full outbox | Documented data loss — outbox is app-private; warn before uninstall (see below) |
| 13 | Logout with pending records | Blocked with "N records not yet uploaded — sync first" |
| 14 | Stock screen offline then sync | Provisional local balance reconciles to the server figure; mismatch surfaces |
| 15 | 7 days fully offline | Queue depth and DB size stay sane; no OOM on the pull that follows |
| 16 | Permission cache aged past 14 days | Restricted mode: attendance + granted entry screens still work, master/edit screens locked, banner explains why |
| 17 | User's role revoked server-side while the device is offline | Old permissions apply until the next pull (accepted), then revoke takes effect immediately on first sync; any `403` forces a re-pull |
| 18 | Offline match photo lifecycle | JPEG present until `SYNCED`, gone immediately after; `CONFLICT` row keeps its photo, swept at 14 days |
| 19 | Device running an outdated APK | `min_app_version` warning shown; payloads that no longer match are rejected as `CONFLICT`, not silently retried forever |

---

## Safety Rails

- **Never clear the outbox on logout or branch switch.** Block the action while records are pending, or hand them off to the Sync Center. Losing an unsynced punch is worse than any UX friction.
- **Never auto-discard a `CONFLICT` row.** A human decides; every discard is logged with a reason.
- **Cap local retention**: face JPEGs deleted on `SYNCED`; `SYNCED` outbox rows pruned after 30 days; DB size surfaced in the Sync Center.
- **Biometric hygiene**: embeddings only on device (never raw photos beyond the pending queue), encrypted at rest, wiped on branch change, and the app should carry a short consent/notice line for face capture.
- **Ship idempotency before offline.** If phase 1 slips, phase 4 must not ship — retries without `client_uuid` will create duplicate attendance.
- **Pilot on 2 devices** for a week with dual-entry reconciliation (compare synced offline records against the manual register) before widening to the full 10–12 (Part L).

---

## Part L — Fleet Rollout (10–12 devices)

A dozen devices is small enough to manage by hand, but big enough that a bad build or a bad threshold hits every shop floor at once. Sequence it:

1. **2 devices, 1 week** — one heavy-traffic gate, one quiet one. Run dual entry: every offline punch is also written in the manual register, then reconciled daily.
2. **5–6 devices, 1 week** — add a second branch. Watch the `MISMATCH` rate and the queue depth in Sync Center.
3. **Full 10–12** — only after a week with zero unexplained duplicates and a `MISMATCH` rate under ~2%.

Fleet specifics that matter at this size:

- **Duplicate risk rises with device count.** With 12 devices, two of them offline at the same gate is a realistic scenario, so the server-side `(eb_id, attendance_date, spell)` dedupe (Part C5) is load-bearing, not a nicety. Test it deliberately (matrix #5) before the fleet stage.
- **Device floor**: target 3 GB RAM / Android 9+. The 3,000-face gallery plus a TFLite interpreter is fine there; below 2 GB, expect the gallery load to stutter. Pin a known-good model for the fleet rather than mixing handsets.
- **Model + threshold versioning**: `mobile_model_ver` is already on every embedding row. Ship threshold changes through the server-driven config, so a mis-tuned threshold is a config push, not a 12-device APK reinstall.
- **Build distribution**: your `AppHrms_v<x>.apk` naming plus `install_apk.bat` already works — but for 12 devices add a version-check ping (`/sync/time` can return `min_app_version`) that warns an operator running an outdated build, since an old build with a stale payload shape will fill the outbox with `CONFLICT` rows.
- **Uninstall warning**: the outbox lives in app-private storage. Put a loud "N records not yet uploaded" screen behind logout, and tell whoever manages the devices never to clear app data before Sync Center reads zero.

---

## Decisions (confirmed)

| Question | Decision |
|---|---|
| Fleet size | **10–12 devices**, rolled out 2 → 6 → 12 as above |
| Offline capture photo | **Uploaded for offline matches only**, for server dlib re-verification; deleted locally on sync, purged server-side after 30 days (Part B5) |
| Where `MISMATCH` is reviewed | **Web/ERP side only** — the Android app shows a read-only flag on the attendance row, but the resolve/override action lives where HR already works. Rationale: shop-floor operators shouldn't adjudicate identity, the reviewer needs the full register next to the flag, and it keeps the app's offline surface small. The app just carries a badge count so a supervisor knows something is waiting. |
| Menu permissions offline | **Cache and trust, with a staleness ladder** — full trust for 7 days, banner to 14, then restricted mode that still allows attendance and already-granted entry screens (Part D Tier 4). Rationale: a hard lock would stop production over a network problem, while unbounded trust would leave a revoked user working indefinitely; the ladder fails toward "production continues, privileges shrink". |
