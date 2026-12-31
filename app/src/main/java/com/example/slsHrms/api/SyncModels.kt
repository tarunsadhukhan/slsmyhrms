package com.example.slsHrms.api

import com.google.gson.annotations.SerializedName

/** GET /sync/time — server clock, tunables, and the minimum build we accept. */
data class SyncTimeResponse(
    @SerializedName("status")          val status: String?,
    @SerializedName("server_time")     val serverTime: String?,
    @SerializedName("server_epoch_ms") val serverEpochMs: Long?,
    @SerializedName("model_ver")       val modelVer: String?,
    @SerializedName("min_app_version") val minAppVersion: String?,
    @SerializedName("config")          val config: Map<String, String>?
)

/** One enrolled face in the mobile embedding space. */
data class FaceEmbeddingRow(
    @SerializedName("face_id")    val faceId: Long,
    @SerializedName("eb_id")      val ebId: Int,
    @SerializedName("emp_code")   val empCode: String?,
    @SerializedName("name")       val name: String?,
    @SerializedName("branch_id")  val branchId: Int?,
    @SerializedName("embedding")  val embedding: List<Float>?,
    @SerializedName("model_ver")  val modelVer: String?,
    @SerializedName("updated_at") val updatedAt: String?,
    /** Small JPEG (base64) of the enrolment photo, shown offline after a face match. */
    @SerializedName("thumb")      val thumb: String? = null
)

data class FaceEmbeddingResponse(
    @SerializedName("status")      val status: String?,
    @SerializedName("server_time") val serverTime: String?,
    @SerializedName("model_ver")   val modelVer: String?,
    @SerializedName("rows")        val rows: List<FaceEmbeddingRow>?,
    @SerializedName("deleted")     val deleted: List<Long>?,
    @SerializedName("count")       val count: Int?,
    @SerializedName("has_more")    val hasMore: Boolean?,
    @SerializedName("next_offset") val nextOffset: Int?,
    // Branch totals, independent of paging/`since`. They separate "nothing new
    // since the last pull" from "nothing enrolled at all" and from "enrolled but
    // the server backfill has not run" — three states that need three different
    // actions from three different people. -1 means the server could not tell us.
    @SerializedName("total_enrolled")    val totalEnrolled: Int?,
    @SerializedName("total_with_mobile") val totalWithMobile: Int?,
    @SerializedName("message")     val message: String?
)

data class ReviewCountResponse(
    @SerializedName("status") val status: String?,
    @SerializedName("count")  val count: Int?
)

/** GET /employees/last-entries — every employee's latest dept/designation/machines. */
data class LastEntryRow(
    @SerializedName("emp_code")       val empCode: String?,
    @SerializedName("dept_id")        val deptId: Int?,
    @SerializedName("designation_id") val designationId: Int?,
    @SerializedName("machine_ids")    val machineIds: List<Int>?
)

data class LastEntriesResponse(
    @SerializedName("status") val status: String?,
    @SerializedName("total")  val total: Int?,
    @SerializedName("data")   val rows: List<LastEntryRow>?
)
