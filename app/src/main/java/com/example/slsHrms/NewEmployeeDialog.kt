package com.example.slsHrms

import android.graphics.Bitmap
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.example.slsHrms.api.*
import com.example.slsHrms.sync.EmployeeRestrictions
import com.google.gson.Gson
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * "Register New Employee": the server gives the EB No, the operator fills the
 * rest and captures the face, and employee + face are saved in one request.
 * Needs a connection — EB Nos cannot be handed out offline.
 */
class NewEmployeeDialog(
    private val activity: AppCompatActivity,
    private val branchId: Int,
    private val ebNo: String,
    private val onCapture: (name: String) -> Unit,
    private val onClosed: () -> Unit,
    private val onCreated: (ebNo: String, message: String) -> Unit
) {
    private val api = RetrofitClient.getApiService(activity)
    private val view = activity.layoutInflater.inflate(R.layout.dialog_new_employee, null)
    private val etName = view.findViewById<EditText>(R.id.etNewName)
    private val spGender = view.findViewById<Spinner>(R.id.spNewGender)
    private val spDepartment = view.findViewById<Spinner>(R.id.spNewDepartment)
    private val spDesignation = view.findViewById<Spinner>(R.id.spNewDesignation)
    private val btnCapture = view.findViewById<Button>(R.id.btnNewCapture)
    private val tvStatus = view.findViewById<TextView>(R.id.tvNewStatus)

    private var departments = emptyList<Department>()
    private var designations = emptyList<Designation>()
    private var photo: String? = null
    private var template: FloatArray? = null
    /** Why the last captured face was refused, until another one is captured. */
    private var faceRejected: String? = null

    private val dialog = AlertDialog.Builder(activity)
        .setTitle("Register New Employee")
        .setView(view)
        .setCancelable(false)               // a stray tap must not lose the form
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Register", null) // real listener below: it must not auto-dismiss
        .setOnDismissListener { onClosed() }
        .create()

    fun show() {
        view.findViewById<TextView>(R.id.tvNewEbNo).text = ebNo
        fill(spGender, "Gender", GENDERS)
        fill(spDepartment, "Department", emptyList())
        fill(spDesignation, "Designation", emptyList())
        spDepartment.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = loadDesignations()
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        btnCapture.setOnClickListener { onCapture(etName.text.toString().trim()) }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { register() }
        loadDepartments()
        EmployeeRestrictions.refresh(activity, branchId)    // for the message when a face matches
    }

    fun dismiss() = dialog.dismiss()

    fun setFace(preview: Bitmap, photoBase64: String, faceTemplate: FloatArray?,
                alreadyKnownAs: String?, knownCode: String?) {
        if (alreadyKnownAs != null) {
            rejectFace("This face is already registered as $alreadyKnownAs.", knownCode)
            return
        }
        photo = photoBase64
        template = faceTemplate
        faceRejected = null
        view.findViewById<ImageView>(R.id.ivNewFace).setImageBitmap(preview)
        tvStatus.text = ""
    }

    /** An already registered person is never saved again: drop the photo, so Register cannot send it. */
    private fun rejectFace(matched: String, code: String?) {
        photo = null
        template = null
        faceRejected = matched
        view.findViewById<ImageView>(R.id.ivNewFace).setImageResource(R.drawable.ic_person)
        tvStatus.text = matched
        // Blacklisted / suspended? The list is in Room, so not on the UI thread.
        thread {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val info = code?.let { EmployeeRestrictions.find(activity, branchId, it, today) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val (title, message) = matchedFaceAlert(matched, info)
                if (photo == null) { faceRejected = message; tvStatus.text = message }
                activity.showAlert(title, message, AlertType.ERROR)
            }
        }
    }

    // ── Lists ────────────────────────────────────────────────────

    /** Position 0 is the field's own name, as a placeholder. */
    private fun fill(spinner: Spinner, label: String, items: List<String>) {
        spinner.adapter = ArrayAdapter(activity, R.layout.spinner_item_black, listOf(label) + items)
            .apply { setDropDownViewResource(R.layout.spinner_dropdown_item_black) }
    }

    private fun loadDepartments() {
        api.getDepartments(branchId = branchId).enqueue(object : Callback<DepartmentResponse> {
            override fun onResponse(call: Call<DepartmentResponse>, response: Response<DepartmentResponse>) {
                departments = response.body()?.departments.orEmpty()
                fill(spDepartment, "Department", departments.map { it.name })
                if (departments.isEmpty()) tvStatus.text = "Could not load departments"
            }
            override fun onFailure(call: Call<DepartmentResponse>, t: Throwable) {
                tvStatus.text = "Could not load departments — check the network, then reopen this form"
            }
        })
    }

    private fun department() = departments.getOrNull(spDepartment.selectedItemPosition - 1)

    private fun loadDesignations() {
        designations = emptyList()
        fill(spDesignation, "Designation", emptyList())
        val dept = department() ?: return
        api.getDesignations(branchId, dept.id).enqueue(object : Callback<DesignationResponse> {
            override fun onResponse(call: Call<DesignationResponse>, response: Response<DesignationResponse>) {
                if (department()?.id != dept.id) return      // changed since
                designations = response.body()?.designations.orEmpty()
                fill(spDesignation, "Designation", designations.map { it.name })
                tvStatus.text = if (designations.isEmpty()) "No designations found for ${dept.name}" else ""
            }
            override fun onFailure(call: Call<DesignationResponse>, t: Throwable) {
                if (department()?.id == dept.id) tvStatus.text = "Could not load designations — select the department again"
            }
        })
    }

    // ── Save ─────────────────────────────────────────────────────

    private fun register() {
        val name = etName.text.toString().trim()
        val gender = GENDERS.getOrNull(spGender.selectedItemPosition - 1)
        val dept = department()
        val desig = designations.getOrNull(spDesignation.selectedItemPosition - 1)
        val face = photo
        val missing = when {
            name.isEmpty() -> "Enter the name"
            gender == null -> "Select the gender"
            dept == null -> "Select the department"
            desig == null -> "Select the designation"
            face == null -> faceRejected ?: "Capture the face"
            else -> null
        }
        if (missing != null) { tvStatus.text = missing; return }

        busy(true)
        tvStatus.text = "Saving…"
        val userId = activity.getSharedPreferences("LoginPrefs", AppCompatActivity.MODE_PRIVATE).getInt("user_id", 0)
        api.createNewEmployee(
            NewEmployeeRequest(
                branchId, name, gender!!, dept!!.id, desig!!.id, face!!,
                template?.toList(), template?.let { OnBoardingActivity.MOBILE_MODEL_VER }, userId
            )
        ).enqueue(object : Callback<NewEmployeeResponse> {
            override fun onResponse(call: Call<NewEmployeeResponse>, response: Response<NewEmployeeResponse>) {
                val body = response.body()
                val code = body?.empCode
                if (response.isSuccessful && body?.status == "success" && code != null) {
                    dialog.dismiss()
                    onCreated(code, body.message ?: "Registered with EB No $code")
                    return
                }
                busy(false)
                val raw = response.errorBody()?.string().orEmpty()
                val error = body?.message ?: extractErrorMessage(raw).takeIf { it.isNotBlank() }
                    ?: "Could not save (HTTP ${response.code()})"
                val matchedCode = runCatching { Gson().fromJson(raw, NewEmployeeResponse::class.java)?.duplicateOf }.getOrNull()
                if (response.code() == 409) rejectFace(error, matchedCode)   // the server matched the face
                else tvStatus.text = error
            }
            override fun onFailure(call: Call<NewEmployeeResponse>, t: Throwable) {
                busy(false)
                // The save may have gone through. Trying again is safe: the server
                // then answers that this face is already enrolled, with its EB No.
                tvStatus.text = "No reply from the server. Check the network and tap Register again."
            }
        })
    }

    private fun busy(on: Boolean) {
        listOf(etName, spGender, spDepartment, spDesignation, btnCapture,
            dialog.getButton(AlertDialog.BUTTON_POSITIVE), dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        ).forEach { it.isEnabled = !on }
    }

    private companion object { val GENDERS = listOf("Male", "Female") }
}

/** Title and text when the captured face belongs to [matched]; [info] when that person is barred today. */
internal fun matchedFaceAlert(matched: String, info: RestrictionInfo?): Pair<String, String> =
    if (info == null) "Already Registered" to "$matched\nA new employee cannot be created."
    else info.title to "${info.message.orEmpty()}.\n$matched\nA new employee cannot be created."
