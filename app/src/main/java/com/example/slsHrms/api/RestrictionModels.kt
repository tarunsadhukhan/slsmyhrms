package com.example.slsHrms.api

import com.google.gson.annotations.SerializedName

/** A blacklist / suspension blocking an employee. [message] is ready to display. */
data class RestrictionInfo(
    @SerializedName("type")      val type: String?,       // BLACKLIST | SUSPENSION
    @SerializedName("from_date") val fromDate: String?,
    @SerializedName("to_date")   val toDate: String?,
    @SerializedName("message")   val message: String?
) {
    val title: String get() = if (type == "SUSPENSION") "Under Suspension" else "Blacklisted"
}

/** GET /employee-restrictions/active — the branch snapshot kept on the device. */
data class ActiveRestriction(
    @SerializedName("emp_code")  val empCode: String?,
    @SerializedName("type")      val type: String?,
    @SerializedName("from_date") val fromDate: String?,   // null = every date (HR blacklist)
    @SerializedName("to_date")   val toDate: String?,     // null = until lifted
    @SerializedName("message")   val message: String?
)

data class ActiveRestrictionResponse(
    @SerializedName("status")       val status: String?,
    @SerializedName("restrictions") val restrictions: List<ActiveRestriction>?
)
