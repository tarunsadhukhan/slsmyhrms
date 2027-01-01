package com.example.slsHrms.local

import android.content.Context
import android.util.Log
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * The local store, on purpose the smallest thing that works.
 *
 * ponytail: only four tables live here — the outbox, the face gallery, the
 * per-employee last-entry row and a key/value sync state. There is
 * deliberately NO mirror of every master table:
 * master reads are served from the OkHttp disk cache (see RetrofitClient), which
 * replays the exact GET each screen already makes. A second, hand-maintained
 * copy of employees/machines/qualities/... would be ~1500 lines that must stay
 * in step with the backend forever, for behaviour the HTTP cache already gives.
 * Upgrade path: the day a screen needs to *query* masters (search across the
 * whole table rather than replay one response), add a table for that one master.
 */

// ── Entities ────────────────────────────────────────────────────────────────

/**
 * One queued write. `payloadJson` is the exact request body that would have gone
 * on the wire, so replaying a row is a plain POST — no per-screen knowledge.
 */
@Entity(
    tableName = "outbox",
    indices = [
        Index(value = ["client_uuid"], unique = true),
        Index(value = ["status", "entity_type", "created_at"])
    ]
)
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "client_uuid") val clientUuid: String,
    @ColumnInfo(name = "entity_type") val entityType: String,
    @ColumnInfo(name = "endpoint") val endpoint: String,
    @ColumnInfo(name = "http_method") val httpMethod: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    /** Offline face capture, app-private path. Deleted the moment we reach SYNCED. */
    @ColumnInfo(name = "attachment_path") val attachmentPath: String? = null,
    /** Human-readable key shown in the Sync Center list. */
    @ColumnInfo(name = "business_key") val businessKey: String,
    @ColumnInfo(name = "branch_id") val branchId: Int,
    @ColumnInfo(name = "tenant") val tenant: String,
    @ColumnInfo(name = "user_id") val userId: Int,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** true = a failure blocks the rest of this entity type, to preserve order. */
    @ColumnInfo(name = "strict_order") val strictOrder: Boolean = false,
    @ColumnInfo(name = "status") val status: String = OutboxStatus.PENDING,
    @ColumnInfo(name = "attempt_count") val attemptCount: Int = 0,
    @ColumnInfo(name = "next_attempt_at") val nextAttemptAt: Long = 0,
    @ColumnInfo(name = "last_attempt_at") val lastAttemptAt: Long? = null,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "server_id") val serverId: Long? = null,
    @ColumnInfo(name = "synced_at") val syncedAt: Long? = null
)

object OutboxStatus {
    const val PENDING = "PENDING"
    const val SENDING = "SENDING"
    const val SYNCED = "SYNCED"
    const val FAILED = "FAILED"      // retryable, but out of automatic attempts
    const val CONFLICT = "CONFLICT"  // server said no; a human must decide
}

/**
 * One enrolled face in the mobile (MobileFaceNet) embedding space. `faceId` is
 * employee_face_mst.emp_face_id, so an employee's up-to-3 faces are separate rows.
 */
@Entity(tableName = "face_embedding", indices = [Index("branch_id"), Index("eb_id")])
data class FaceEmbeddingEntity(
    @PrimaryKey @ColumnInfo(name = "face_id") val faceId: Long,
    @ColumnInfo(name = "eb_id") val ebId: Int,
    @ColumnInfo(name = "emp_code") val empCode: String,
    @ColumnInfo(name = "emp_name") val empName: String,
    @ColumnInfo(name = "branch_id") val branchId: Int,
    /** 192 floats, little-endian, already L2-normalised. */
    @ColumnInfo(name = "vector", typeAffinity = ColumnInfo.BLOB) val vector: ByteArray,
    @ColumnInfo(name = "model_version") val modelVersion: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** ~4 KB JPEG of the enrolment photo, so the operator sees a face offline too. */
    @ColumnInfo(name = "thumb", typeAffinity = ColumnInfo.BLOB) val thumb: ByteArray? = null
) {
    // Room warns about arrays in data classes; identity by primary key is what
    // we actually mean here.
    override fun equals(other: Any?) = other is FaceEmbeddingEntity && other.faceId == faceId
    override fun hashCode() = faceId.hashCode()
}

/**
 * The designation + machines of an employee's LAST attendance entry as this
 * device knows it — refreshed by every save made here and every online lookup
 * (see LastEntryStore). One row per employee, so the table never grows past
 * the workforce, and the offline pre-fill can match the online one.
 */
@Entity(tableName = "last_entry")
data class LastEntryEntity(
    @PrimaryKey @ColumnInfo(name = "emp_code") val empCode: String,
    @ColumnInfo(name = "dept_id") val deptId: Int?,
    @ColumnInfo(name = "designation_id") val designationId: Int?,
    /** Machine ids as "3,17,42"; empty when none were picked. */
    @ColumnInfo(name = "machine_ids") val machineIds: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)

/**
 * One blacklist / suspension / leave of the branch, current or upcoming. Replaced
 * as a whole on every pull; `type` says which (see EmployeeRestrictions).
 */
@Entity(tableName = "employee_restriction")
data class RestrictionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "branch_id") val branchId: Int,
    @ColumnInfo(name = "emp_code") val empCode: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "from_date") val fromDate: String?,
    @ColumnInfo(name = "to_date") val toDate: String?,
    @ColumnInfo(name = "message") val message: String
)

// ── DAOs ────────────────────────────────────────────────────────────────────
// Blocking (non-suspend) on purpose: the OkHttp interceptor that enqueues a
// failed write is already on a background thread and cannot suspend.

@Dao
interface OutboxDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(row: OutboxEntity): Long

    @Query("SELECT * FROM outbox WHERE id = :id")
    fun byId(id: Long): OutboxEntity?

    @Query("SELECT * FROM outbox WHERE client_uuid = :uuid LIMIT 1")
    fun byUuid(uuid: String): OutboxEntity?

    /**
     * Next batch to push: oldest first, skipping rows still in backoff and any
     * entity type whose head is blocked by a strict-order failure.
     */
    @Query(
        """SELECT * FROM outbox
           WHERE status IN ('PENDING','SENDING') AND next_attempt_at <= :now
             AND entity_type NOT IN (
                 SELECT entity_type FROM outbox
                 WHERE strict_order = 1 AND status IN ('FAILED','CONFLICT'))
           ORDER BY created_at LIMIT :limit"""
    )
    fun claimBatch(now: Long, limit: Int): List<OutboxEntity>

    @Query("UPDATE outbox SET status = :status, last_attempt_at = :now WHERE id = :id")
    fun setStatus(id: Long, status: String, now: Long)

    @Query(
        """UPDATE outbox SET status = 'SYNCED', server_id = :serverId, synced_at = :now,
                             last_error = NULL, attachment_path = NULL
           WHERE id = :id"""
    )
    fun markSynced(id: Long, serverId: Long?, now: Long)

    @Query(
        """UPDATE outbox SET status = :status, attempt_count = attempt_count + 1,
                             last_attempt_at = :now, next_attempt_at = :nextAt,
                             last_error = :error
           WHERE id = :id"""
    )
    fun markFailure(id: Long, status: String, now: Long, nextAt: Long, error: String?)

    /** Anything left SENDING by a killed process is retried, not lost. */
    @Query("UPDATE outbox SET status = 'PENDING' WHERE status = 'SENDING'")
    fun reclaimStuck(): Int

    @Query(
        """UPDATE outbox SET status = 'PENDING', attempt_count = 0, next_attempt_at = 0,
                             last_error = NULL
           WHERE status IN ('FAILED','CONFLICT') AND (:id = 0 OR id = :id)"""
    )
    fun retry(id: Long): Int

    @Query("DELETE FROM outbox WHERE id = :id")
    fun delete(id: Long): Int

    @Query("SELECT * FROM outbox WHERE status != 'SYNCED' ORDER BY created_at DESC")
    fun watchOpen(): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox ORDER BY created_at DESC LIMIT :limit")
    fun recent(limit: Int): List<OutboxEntity>

    @Query("SELECT COUNT(*) FROM outbox WHERE status IN ('PENDING','SENDING')")
    fun watchPendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM outbox WHERE status IN ('PENDING','SENDING')")
    fun pendingCount(): Int

    @Query("SELECT COUNT(*) FROM outbox WHERE status = :status")
    fun countByStatus(status: String): Int

    /** Queued rows for one screen, so a summary list can show them inline. */
    @Query(
        """SELECT * FROM outbox WHERE entity_type = :entityType AND status != 'SYNCED'
           ORDER BY created_at"""
    )
    fun openFor(entityType: String): List<OutboxEntity>

    @Query("SELECT attachment_path FROM outbox WHERE attachment_path IS NOT NULL")
    fun attachmentPaths(): List<String>

    /** Synced rows leave the device once the ENTRY is old enough; un-uploaded
     *  rows are never pruned, no matter how old. */
    @Query("DELETE FROM outbox WHERE status = 'SYNCED' AND captured_at < :before")
    fun pruneSynced(before: Long): Int

    /** Photo retention backstop: strip images from stale unresolved rows. */
    @Query(
        """UPDATE outbox SET attachment_path = NULL
           WHERE attachment_path IS NOT NULL AND created_at < :before"""
    )
    fun stripOldAttachments(before: Long): Int
}

@Dao
interface FaceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertAll(rows: List<FaceEmbeddingEntity>)

    @Query("SELECT * FROM face_embedding WHERE branch_id = :branchId")
    fun forBranch(branchId: Int): List<FaceEmbeddingEntity>

    @Query("SELECT COUNT(*) FROM face_embedding WHERE branch_id = :branchId")
    fun countForBranch(branchId: Int): Int

    @Query(
        "SELECT thumb FROM face_embedding WHERE branch_id = :branchId AND emp_code = :empCode " +
            "AND thumb IS NOT NULL ORDER BY updated_at DESC LIMIT 1"
    )
    fun thumbFor(branchId: Int, empCode: String): ByteArray?

    @Query("DELETE FROM face_embedding WHERE face_id IN (:ids)")
    fun deleteIds(ids: List<Long>)

    @Query("DELETE FROM face_embedding WHERE model_version != :modelVersion")
    fun deleteOtherModels(modelVersion: String)

    @Query("DELETE FROM face_embedding")
    fun clear()
}

@Dao
interface LastEntryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(row: LastEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertAll(rows: List<LastEntryEntity>)

    @Query("SELECT * FROM last_entry WHERE emp_code = :empCode")
    fun byCode(empCode: String): LastEntryEntity?

    /** Codes written after [since] — the device's own fresher entries. */
    @Query("SELECT emp_code FROM last_entry WHERE updated_at > :since")
    fun codesNewerThan(since: Long): List<String>

    @Query("DELETE FROM last_entry")
    fun clear()
}

@Dao
interface RestrictionDao {

    @Query("SELECT * FROM employee_restriction WHERE branch_id = :branchId")
    fun forBranch(branchId: Int): List<RestrictionEntity>

    @Insert
    fun insertAll(rows: List<RestrictionEntity>)

    @Query("DELETE FROM employee_restriction")
    fun clear()

    /** The device only ever works in one branch, so the old list goes entirely. */
    @Transaction
    fun replaceAll(rows: List<RestrictionEntity>) {
        clear()
        insertAll(rows)
    }
}

// ── Database ────────────────────────────────────────────────────────────────

@Database(
    entities = [OutboxEntity::class, FaceEmbeddingEntity::class, LastEntryEntity::class,
        RestrictionEntity::class],
    version = 4,
    exportSchema = true
)
abstract class HrmsDatabase : RoomDatabase() {

    abstract fun outbox(): OutboxDao
    abstract fun faces(): FaceDao
    abstract fun lastEntries(): LastEntryDao
    abstract fun restrictions(): RestrictionDao

    companion object {
        private const val TAG = "HRMS_DB"
        private const val NAME = "hrms_offline.db"

        @Volatile private var instance: HrmsDatabase? = null

        fun get(context: Context): HrmsDatabase =
            instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }

        /** v2: face thumbnails for the offline employee card. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE face_embedding ADD COLUMN thumb BLOB")
            }
        }

        /** v3: per-employee last-entry row for the offline pre-fill. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `last_entry` (
                       `emp_code` TEXT NOT NULL, `dept_id` INTEGER,
                       `designation_id` INTEGER, `machine_ids` TEXT NOT NULL,
                       `updated_at` INTEGER NOT NULL, PRIMARY KEY(`emp_code`))"""
                )
            }
        }

        /** v4: blacklist / suspension list for the offline camera check. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `employee_restriction` (
                       `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                       `branch_id` INTEGER NOT NULL, `emp_code` TEXT NOT NULL,
                       `type` TEXT NOT NULL, `from_date` TEXT, `to_date` TEXT,
                       `message` TEXT NOT NULL)"""
                )
            }
        }

        private fun build(context: Context): HrmsDatabase {
            val builder = Room.databaseBuilder(context, HrmsDatabase::class.java, NAME)
                // No destructive fallback: it would silently eat un-uploaded
                // punches. Every schema change ships a real Migration.
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .also { b ->
                    try {
                        System.loadLibrary("sqlcipher")
                        b.openHelperFactory(SupportOpenHelperFactory(DatabaseKey.passphrase(context)))
                        DatabaseKey.encrypted = true
                    } catch (e: Throwable) {
                        // No SQLCipher for this ABI. Keep working (attendance must
                        // not stop) but say so — SyncCenter surfaces the state.
                        Log.e(TAG, "SQLCipher unavailable — local DB is NOT encrypted", e)
                        DatabaseKey.encrypted = false
                    }
                }
            return builder.build()
        }

        /**
         * Wipe cached biometric + master data on logout or branch switch.
         * The outbox is never touched here — losing an unsynced punch is worse
         * than any amount of UX friction (see Safety Rails).
         *
         * Fire-and-forget on a background thread: every caller is a UI callback
         * (logout tap, branch spinner) and Room refuses main-thread queries. The
         * threading lives here rather than at each call site so a new caller
         * cannot reintroduce the crash.
         */
        fun wipeCaches(context: Context) {
            val appContext = context.applicationContext
            kotlin.concurrent.thread {
                runCatching {
                    get(appContext).faces().clear()
                    // Designation/machine ids are branch-scoped, so the
                    // last-entry rows go with the caches too.
                    get(appContext).lastEntries().clear()
                    get(appContext).restrictions().clear()
                    com.example.slsHrms.sync.EmployeeRestrictions.invalidate()
                    SyncState.remove(appContext, SyncKeys.FACE_LAST_PULL)
                    SyncState.remove(appContext, SyncKeys.FACE_GALLERY_BRANCH)
                }.onFailure { Log.e(TAG, "cache wipe failed", it) }
            }
        }
    }
}

/**
 * Sync bookkeeping: last pull cursors, server config, observed clock skew.
 *
 * ponytail: SharedPreferences, not a Room table. These are a dozen small values
 * read from the UI thread (permission staleness, banner state) — a Room read
 * there would throw, and a whole DAO plus suspend plumbing to store "last pull
 * timestamp" is more machinery than the value is worth.
 */
object SyncState {

    private const val PREFS = "sync_state"

    fun put(context: Context, key: String, value: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, value).apply()
    }

    fun get(context: Context, key: String): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null)

    fun remove(context: Context, key: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(key).apply()
    }
}

/** sync_state keys, in one place so nothing is spelled two ways. */
object SyncKeys {
    const val FACE_LAST_PULL = "face_last_pull"
    /** "1" once the gallery has been re-pulled with thumbnails (schema v2). */
    const val FACE_THUMBS_PULLED = "face_thumbs_pulled"
    /** "1" once the gallery has been re-pulled with blacklisted / suspended people. */
    const val FACE_RESTRICTED_PULLED = "face_restricted_pulled"
    const val FACE_GALLERY_BRANCH = "face_gallery_branch"
    const val MASTERS_WARMED_BRANCH = "masters_warmed_branch"
    const val LAST_PUSH_OK = "last_push_ok"
    const val LAST_PULL_OK = "last_pull_ok"
    const val CLOCK_SKEW_SECS = "clock_skew_secs"
    const val PERMISSIONS_CHECKED_AT = "permissions_checked_at"
    const val SERVER_CONFIG = "server_config_json"
    const val MIN_APP_VERSION = "min_app_version"
    const val MODEL_VER = "model_ver"

    /**
     * "1" when the backend answered 404 to the sync endpoints — the server has not had
     * the offline-sync blueprint deployed yet. Distinguishes "nothing downloaded
     * because we never had a network" from "nothing downloaded because the
     * server cannot serve it", which need completely different fixes.
     */
    const val SERVER_SYNC_UNSUPPORTED = "server_sync_unsupported"

    /**
     * Per-table record counts from the last download, shown in the Sync Center.
     * Two keys, not one: the masters worker rewrites its whole block on every
     * progress tick, so a shared key would erase whatever the face worker had
     * already written. The UI joins them.
     */
    const val LAST_DOWNLOAD_LOG = "last_download_log"
    const val LAST_FACE_LOG = "last_face_log"

    /** Branch face totals reported by the server on the last successful pull. */
    const val FACE_TOTAL_ENROLLED = "face_total_enrolled"
    const val FACE_TOTAL_WITH_MOBILE = "face_total_with_mobile"
}
