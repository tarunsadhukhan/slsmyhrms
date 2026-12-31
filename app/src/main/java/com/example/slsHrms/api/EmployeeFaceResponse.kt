package com.example.slsHrms.api

import com.google.gson.annotations.SerializedName

/** Response of GET employee-face/{eb_id} — the registered face, base64, nothing else. */
data class EmployeeFaceResponse(
    @SerializedName("status")    val status: String?,
    @SerializedName("photo_att") val photoAtt: String?
)
