# Offline-First Sync (SLS) — deployment & operations

Implements `plan-offlineFirstSync.prompt.md` for this app (`D:\sls\MyHrms`) against
the live backend at **`d:\vownextjs\vowerp3be`** (tenant database `sls`, host
`3.7.255.145`). Read "Deviations from the plan" at the bottom before comparing
the two documents line by line.

> The backend is multi-tenant: it picks the database per request from the
> `X-Tenant` header / Host subdomain. Every step below that touches SQL must be
> run **once per tenant database you want offline sync on** — `sls` here.

---

## Order of deployment (do not reorder)

Idempotency must be live **before** any device starts queueing, or retries will
create duplicate attendance.

### 1. Database migration

```sql
USE sls;
SOURCE dbqueries/migrations/offline_sync.sql;
```

Adds: `sync_client_uuid` (replay ledger), `sync_client_config` (server-tunable
thresholds), offline columns on `daily_attendance`, mobile-embedding columns on
`employee_face_mst`. Re-running is safe except the `ALTER TABLE` statements,
which error with "Duplicate column name" — ignore those on a re-apply.

The code tolerates the migration *not* having run: `/sync/face-embeddings`
answers with an empty gallery, the replay guard stands aside (and re-probes
every 10 minutes, so migrating a running service needs no restart), and
`mark-attendance` ignores the extra fields.

### 2. Backend

No new Python dependencies. Restart the service, then verify:

```bash
curl -H "X-Tenant: sls" http://<host>:8000/sync/time
```

Expect `server_time`, `server_epoch_ms`, `model_ver`, `min_app_version` and the
`config` block.

The replay guard is installed on the mobile Flask app in
`src/mobileapp/src/__init__.py` and covers every mobile blueprint, including
routes not written yet. Prove it before trusting it:

```bash
python src/mobileapp/tests/test_idempotency.py     # no MySQL needed, runs on SQLite
```

### 3. Validate the face model — Part G, do this before shipping the app

The entire offline **face** feature rests on one unproven assumption: that
MobileFaceNet matches *your* enrolled faces. Test it on real data first.
(Offline attendance by employee code does not depend on this and works today.)

```bash
pip install onnxruntime pillow            # face_recognition + numpy already required
# put the model at tools/models/mobilefacenet.onnx

python tools/offline_sync/eval_mobile_face_model.py export --tenant sls --out gallery/ --limit 200
# photograph ~30 of those people on the shop floor, 3-5 shots each,
# into probes/<emp_code>/
python tools/offline_sync/eval_mobile_face_model.py score --gallery gallery/ --probes probes/
```

Read rank-1 accuracy and the FAR/FRR table. **Under ~95% rank-1: do not ship
offline face matching** — use a heavier model (ArcFace/ResNet TFLite, ~25 MB)
rather than lowering thresholds to hide it.

Then set the thresholds server-side (no rebuild needed):

```sql
USE sls;
UPDATE sync_client_config SET config_value='0.62' WHERE config_key='face_accept_threshold';
UPDATE sync_client_config SET config_value='0.55' WHERE config_key='face_review_threshold';
UPDATE sync_client_config SET config_value='0.05' WHERE config_key='face_margin_threshold';
```

### 4. Backfill the mobile embeddings

No worker re-enrols — the existing enrolment photo in
`employee_face_mst.photo_html` is re-embedded with the mobile model.

```bash
python tools/offline_sync/backfill_mobile_embeddings.py --tenant sls              # idempotent, resumable
python tools/offline_sync/backfill_mobile_embeddings.py --tenant sls --branch 87  # or one branch at a time
```

Rows reported as "skipped (no usable face)" stay online-only until re-enrolled.

New enrolments do not wait for this: `OnBoardingActivity` computes the mobile
embedding on the device and uploads it with `onboarding/register-face`, and the
backend stores it when the columns exist.

### 5. Nightly job

```bash
python tools/offline_sync/purge_offline_photos.py --tenant sls
# honours sync_client_config.offline_photo_keep_days (30)
```

Only the verdict (`daily_attendance.face_verify_status`) is kept long term; the
uploaded image is deleted.

### 6. App

Drop the model in before building — see `app/src/main/assets/README_mobilefacenet.txt`:

```
app/src/main/assets/mobilefacenet.tflite     (~5 MB, same weights as the .onnx)
```

Then:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Without the asset the app still builds and runs; offline face matching is simply
disabled and the screen says so. Everything else — offline attendance by
employee code, the outbox, the Sync Center — works regardless.

**Build the release variant for the fleet** (`assembleRelease`). `BUILD.bat` runs
`assembleDebug`, and a debug-signed APK cannot install over a release-signed one
— Android reports *"App not installed as package conflicts with an existing
package"*. Uninstalling to work around that would destroy any un-uploaded
records in the outbox, so keep the fleet on release builds signed with the same
key (`keystore.properties`, alias `apphrms`).

APK size: ~44 MB debug, about +7 MB for the two native libraries this feature
adds. The build packages only `arm64-v8a` and `armeabi-v7a` — SQLCipher and
TFLite were otherwise shipped four times over, costing ~38 MB for emulator ABIs
no shop-floor phone uses. Add `x86_64` back to `ndk.abiFilters` in
`app/build.gradle.kts` if you need to run on an emulator.

---

## Offline scope — deliberately just two screens

| Screen | Offline |
|---|---|
| **Attendance entry** (`mark-attendance`) | **Yes** — queued and uploaded later |
| **Onboarding / face registration** (`onboarding/register-face`) | **Yes** — queued and uploaded later |
| Everything else — doff, winding, spreader, bales, assorting, drawing, jute, weight, leave, all reports and dashboards | **No** — normal network error, exactly as before this feature |

Production entries stay online-only on purpose: they depend on live stock
balances and on reaching the server in capture order. An entry that looks saved
and then reconciles to a different stock figure days later is worse than a
visible failure at the moment of entry.

The read cache follows the same line. Only the GETs those two screens need
(company, branch, menu permissions, departments, designations, shifts, spells,
machines, employees, and the two employee-code lookups) are served from cache
offline. A production screen fails to load rather than filling with stale
masters and then refusing to save.

Widening the scope later is a one-line change: add the endpoint to `QUEUEABLE`
(writes) or `OFFLINE_READS` (reads) in `sync/SyncEngine.kt`. Do not do it for
anything that moves stock without first building the reconciliation the plan
describes in Part D Tier 2.

## What an operator sees

| Situation | Behaviour |
|---|---|
| Network fine | Identical to before. |
| No network, **attendance or onboarding** | Save works. Orange strip: `⚡ Offline · saving on this device · 3 pending · data as of 14:05`. Tapping it opens the Sync Center. |
| No network, **any other screen** | Grey strip: `⚡ Offline · this screen needs a connection`, shown *before* the operator fills the form. Saving fails with its normal error. |
| No network, attendance by face | The face-validate button matches on the device. A borderline score asks for a one-tap name confirmation. `Matched offline — will be verified on sync`. |
| No network, attendance by photo button | Refused with an explanation — `/attendance` needs the server to identify the person. The face-validate button and manual entry both work offline. |
| No network, onboarding | Employee name/face-count cannot be checked; capture is allowed and the server enforces the 3-face limit and the employee's existence when it uploads. |
| No network, login | Signs in against the credential cached from the last **successful online** login (PBKDF2 hash only, never the password). Expires 14 days after that login, and is refused if the device has been re-pointed at another tenant. |
| A record the server rejects | Red strip: `⚠ N record(s) need attention`. Sync Center shows the server's message with Retry / Discard. |
| Logout with pending records | Blocked, with a prompt to open the Sync Center. |

## Download / Upload

The Sync Center carries the two explicit operator actions:

- **Download data** — pulls everything attendance and onboarding need for this
  branch: employees, departments (both the by-branch and the by-company URL the
  two screens actually request), designations, shifts, spells, machines (per
  designation, capped — the rest cache as operators pick designations, and the
  cap is logged), company/menu permissions, and the face embeddings. Run it
  before a device goes to a gate with no coverage.
- **Upload attendance** — drains the queue of punches and face enrolments.

While either runs, a spinner shows and the record counts stream in as each table
lands, so a two-minute download is never mistaken for a hang:

```
• Departments: 53
• Shifts: 5
• Spells: 5
• Employees: 1708
• Companies: 1
• Permissions: 5
• Designations: 186
• Machines: 0 (10/10 designations of 186) — none linked; they cache as
  operators pick designations
• Faces: 412 of 412
```

The counts persist between visits. The header line states readiness plainly:
*"Ready for offline: 412 face(s) downloaded for branch 87, last refreshed
17 Aug 20:13"*, or the reason it is not — and "0 faces" has four different
causes, so it names the one that applies and who has to act (deploy the backend
/ enrol in Onboarding / run the backfill / tap Download).

Both actions also happen automatically on app foreground and whenever the
network returns; the buttons exist so an operator can force them and see the
result.

**Getting into the Sync Center**: tap the status strip at the bottom of the
Dashboard, Attendance or Onboarding screen. It is always visible on those three
— when the queue is empty it reads *"✓ All synced · tap for Sync Center
(Download / Upload)"*.

**Tell whoever manages the devices: never clear app data while the Sync Center
shows anything other than zero.** The outbox is app-private; clearing data
destroys unsent work.

---

## Rollout (Part L)

1. **2 devices, 1 week** — one busy gate, one quiet. Dual entry against the
   manual register, reconciled daily.
2. **5–6 devices, 1 week** — add a second branch. Watch the `MISMATCH` rate and
   the queue depth.
3. **Full 10–12** — only after a week with zero unexplained duplicates and a
   `MISMATCH` rate under ~2%.

Useful queries (run against `sls`):

```sql
-- offline matches the server could not confirm
SELECT COUNT(*) FROM daily_attendance WHERE needs_review = 1 AND is_active = 1;

-- cross-device duplicates the server collapsed
SELECT COUNT(*) FROM daily_attendance WHERE dup_of IS NOT NULL;

-- how far behind the punches were when they arrived
SELECT AVG(TIMESTAMPDIFF(MINUTE, entry_source_time, sync_received_time))
FROM daily_attendance WHERE entry_source_time IS NOT NULL;
```

Ship a threshold change or a `min_app_version` bump through `sync_client_config` —
it is a config push, not a 12-device reinstall.

---

## Deviations from the plan (deliberate, with reasons)

| Plan said | Built instead | Why |
|---|---|---|
| Room mirror of every master table + `GET /sync/masters` delta protocol + `MastersPullWorker` | OkHttp disk cache replaying the same GETs each screen already makes, warmed by `MastersWarmWorker` | Same capability, ~50 lines instead of ~1500, and no second copy of the backend's schema to keep in step forever. Ceiling: only responses fetched at least once (or warmable from `branch_id` alone) are available offline. Add a real table the day a screen must *query* masters rather than replay one response. |
| `client_uuid` column + unique index on ~12 transaction tables, plus a decorator on ~40 routes | One `sync_client_uuid` ledger and one before/after-request hook on the mobile Flask app | Covers every route including ones not written yet, and replays the original response verbatim. `daily_attendance` still gets its own `client_uuid` column for auditing. Ceiling: the ledger row commits separately from the business insert, so a process kill in the microseconds between them can still let a replay through. |
| Rewrite ~25 entry activities to call repositories | `OfflineInterceptor` queues allowlisted failed writes and returns a synthetic `202` that looks like success | Same behaviour with no per-screen diff, and a screen becomes offline-capable by joining the allowlist. Ceiling: a screen needing the server-assigned id back immediately cannot be served this way. |
| Per-row pending markers inside each summary adapter | Per-screen pending count in the offline strip (`1 from this screen`) | Delivers "the operator can see their own entry" without editing adapters. |
| Offline for **all** entry screens, with Tier-2 stock snapshots and provisional balances | Offline for **attendance + onboarding only**; everything else online-only | Requested scope change. It also removes the riskiest part of the plan: the cached-stock-balance-plus-local-delta logic on drawing meter, roll stock, spreader and bales. Those screens behave exactly as they did before. |
| `sync_state` Room table | SharedPreferences | These values are read from the UI thread (permission staleness, banner state); a Room read there throws. |
| NNAPI delegate for TFLite | CPU, 2 threads | One 112×112 forward pass is tens of milliseconds; NNAPI across a mixed OEM fleet is a reliability problem, not a speed win. |

**Not built, and why:** the `.tflite` / `.onnx` model binaries (external
artifacts — drop them in), and the Part G accuracy numbers (needs your real
enrolment photos, the model, and a shop floor to photograph). Both scripts are
written and ready to run.

Also deliberately out of scope, per the plan: editing historical attendance
offline, and resolving a `MISMATCH` in the app — that decision needs the full
register beside it and lives in the web ERP. The app carries only the count
(`GET /sync/review-count`).

---

## Verification status

| Check | Command | Result |
|---|---|---|
| Android build | `./gradlew :app:assembleDebug` | passing |
| Android policy tests (13) | `./gradlew :app:testDebugUnitTest` | passing |
| Replay guard (6 cases) | `python src/mobileapp/tests/test_idempotency.py` | passing |
| Alignment maths | `python tools/offline_sync/mobileface.py` | passing |
| Backend loads, `/sync/*` registered | `python -c "import src.main"` | passing |

### On-device run — 17 Aug 2026, release build v1.17

Samsung SM-M066B (Android 16, arm64, 3.5 GB), tenant `sls`, branch 87, against
the live backend. Test data was removed afterwards; `sls` was verified back to
its pre-test state.

| Scenario (Part K ref) | Result |
|---|---|
| Online login, masters download (14,327 employees cached) | pass |
| Online attendance submit | pass — server-stamped, offline columns NULL |
| Replay ledger records the write | pass — `http=200` stored against the device id |
| Offline: strip, provisional employee lookup, queued save | pass |
| Offline onboarding — enrol with no server | pass — uploaded and dlib-embedded on sync |
| Offline login from cached credential (#13 variant) | pass |
| Queue drains on reconnect (#1) | pass — `Pending 0 · Uploaded 2` |
| **Punch time survives the offline gap (C4)** | pass — `entry_source_time` 01:27:58 vs `sync_received_time` 01:35:03 |
| **No duplicate under retry (#2, #6)** | pass — 3 attempts incl. a `409`, exactly one row |

Two defects were found and fixed during this run:

- The offline strip was laid out with bottom *padding* for the navigation-bar
  inset, which left the view full-height: its lower half sat in the gesture
  region, so a tap on the middle of the strip opened the launcher instead of the
  Sync Center. Now a bottom *margin* plus a 48 dp minimum height.
- `/sync/face-embeddings` joined `hrms_ed_official_details`, which holds several
  rows per employee in `sls` (583 employees, up to six rows). Branch 87 reported
  2015 enrolled faces instead of 1554, and ~20% of every 200-row gallery page was
  the same faces repeated. Now an `EXISTS` test.

Still not verified — needs the model binaries: on-device match accuracy (Part G)
and the offline face-match path itself.

---

## File map

**App (`D:\sls\MyHrms`)** — new:

```
local/    HrmsDatabase.kt (Room + SQLCipher, outbox + face tables), DatabaseKey.kt
sync/     SyncEngine.kt, OfflineInterceptor.kt, OutboxPushWorker.kt,
          MastersWarmWorker.kt, FaceEmbeddingPullWorker.kt, Connectivity.kt,
          OfflineBanner.kt, OfflineCredentials.kt, OfflinePhotoStore.kt
face/     FaceEngine.kt (TFLite embed), FaceGallery.kt (cosine match + gallery)
api/      SyncModels.kt
          HrmsApp.kt (Application: workers, banner, ActiveBranch)
          SyncCenterActivity.kt + activity_sync_center.xml + item_sync_row.xml
```

changed: `AttendanceActivity`, `FaceValidateActivity`, `OnBoardingActivity`,
`LoginActivity`, `DashboardActivity`, `PermissionManager`, `RetrofitClient`,
`ApiRoutes`, `ApiService`, `MarkAttendanceRequest`, `FaceRecognitionResponse`,
`OnBoardingModels`, `AndroidManifest.xml`, `app/build.gradle.kts`,
`gradle/libs.versions.toml`.

**Backend (`d:\vownextjs\vowerp3be`)** — new:

```
src/mobileapp/src/sync/{__init__,routes,idempotency}.py
src/mobileapp/tests/test_idempotency.py
dbqueries/migrations/offline_sync.sql
tools/offline_sync/{_db,mobileface,backfill_mobile_embeddings,
                    eval_mobile_face_model,purge_offline_photos}.py
```

changed: `src/mobileapp/src/__init__.py` (register blueprint + guard),
`src/mobileapp/src/attendance/attendance.py` (offline replay path on
`mark-attendance`), `src/mobileapp/src/attendance/query.py`,
`src/mobileapp/src/onboarding/onboarding.py`,
`src/mobileapp/src/onboarding/query.py`.
