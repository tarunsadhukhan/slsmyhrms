package com.example.slsHrms.api

import com.google.gson.annotations.SerializedName

// Save/delete answer with the same {status, message, id} shape as leave, so
// those calls reuse LeaveSaveResponse.

data class CanteenListResponse(
    @SerializedName("status")  val status: String?,
    @SerializedName("message") val message: String?,
    @SerializedName("entries") val entries: List<CanteenEntry>?
)

data class CanteenEntry(
    @SerializedName("id")            val id: Int?,
    @SerializedName("eb_id")         val ebId: Int?,
    @SerializedName("emp_code")      val empCode: String?,
    @SerializedName("emp_name")      val empName: String?,
    @SerializedName("tran_date")     val tranDate: String?,
    @SerializedName("no_of_meals")   val noOfMeals: Int?,
    @SerializedName("rate_of_meals") val rateOfMeals: Int?,
    @SerializedName("amount")        val amount: Double?,
    @SerializedName("status_id")     val statusId: Int?,
    @SerializedName("status")        val status: String?
)

data class CanteenSaveRequest(
    @SerializedName("id")          val id: Int?,          // null = new entry
    @SerializedName("eb_id")       val ebId: Int,
    @SerializedName("branch_id")   val branchId: Int,
    @SerializedName("tran_date")   val tranDate: String,
    @SerializedName("no_of_meals") val noOfMeals: Int,
    @SerializedName("user_id")     val userId: Int
)
