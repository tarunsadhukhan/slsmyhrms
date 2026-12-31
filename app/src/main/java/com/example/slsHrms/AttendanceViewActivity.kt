package com.example.slsHrms

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.slsHrms.api.AttendanceRecord
import com.example.slsHrms.api.EmployeeFaceResponse
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.databinding.ActivityAttendanceBinding
import com.example.slsHrms.util.setPhotoHtml
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Read-only view of one attendance row, opened by double-tapping the
 * Attendance Checklist.
 *
 * Reuses activity_attendance.xml rather than cloning it: the entry form is
 * 516 lines and a copy would drift the moment either side changed. Every
 * input is disabled, the capture actions are hidden, and Submit becomes Back.
 *
 * No API call — the checklist row already carries every field this shows.
 */
class AttendanceViewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAttendanceBinding

    companion object {
        private const val EX_EMP_CODE = "EMP_CODE"
        private const val EX_EMP_NAME = "EMP_NAME"
        private const val EX_DATE     = "ATT_DATE"
        private const val EX_DEPT     = "DEPARTMENT"
        private const val EX_DESIG    = "DESIGNATION"
        private const val EX_SHIFT    = "SHIFT_NAME"
        private const val EX_TYPE     = "ATT_TYPE"
        private const val EX_SHIFT_H  = "SHIFT_HOURS"
        private const val EX_WORK_H   = "WORKING_HOURS"
        private const val EX_IDLE_H   = "IDLE_HOURS"
        private const val EX_MACHINES = "MACHINE_NOS"
        private const val EX_EB_ID    = "EB_ID"

        fun start(ctx: Context, r: AttendanceRecord, branchId: Int) {
            ctx.startActivity(Intent(ctx, AttendanceViewActivity::class.java).apply {
                putExtra(EX_EB_ID, r.ebId ?: 0)
                putExtra(EX_EMP_CODE, r.empCode)
                putExtra(EX_EMP_NAME, r.empName)
                putExtra(EX_DATE,     r.attendanceDate)
                putExtra(EX_DEPT,     r.departmentName ?: "")
                putExtra(EX_DESIG,    r.designationName ?: "")
                putExtra(EX_SHIFT,    r.shiftName ?: "")
                putExtra(EX_TYPE,     r.attType ?: "R")
                putExtra(EX_SHIFT_H,  r.shiftHours ?: 0.0)
                putExtra(EX_WORK_H,   r.workingHours ?: 0.0)
                putExtra(EX_IDLE_H,   r.idleHours ?: 0.0)
                putExtra(EX_MACHINES, r.machineNos ?: "")
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAttendanceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        binding.toolbar.setNavigationOnClickListener { finish() }

        fill()
        selectTypeTab(intent.getStringExtra(EX_TYPE).orEmpty().trim().uppercase())
        makeReadOnly()
        loadFacePhoto()
    }

    /** The registered face. The checklist row carries every other field but not
     *  the photo — ~49 KB each is too heavy to send per report row, so it is
     *  fetched once here, by eb_id, from the photo-only route. Failure just
     *  leaves the placeholder; a missing face is normal, not an error. */
    private fun loadFacePhoto() {
        val ebId = intent.getIntExtra(EX_EB_ID, 0)
        if (ebId <= 0) return

        RetrofitClient.getApiService(this).getEmployeeFace(ebId)
            .enqueue(object : Callback<EmployeeFaceResponse> {
                override fun onResponse(
                    call: Call<EmployeeFaceResponse>,
                    response: Response<EmployeeFaceResponse>
                ) {
                    binding.ivEmployeePhoto.setPhotoHtml(
                        response.body()?.photoAtt, R.drawable.ic_person)
                }

                override fun onFailure(call: Call<EmployeeFaceResponse>, t: Throwable) {
                    binding.ivEmployeePhoto.setImageResource(R.drawable.ic_person)
                }
            })
    }

    private fun fill() {
        binding.tvDate.text          = displayDate(intent.getStringExtra(EX_DATE).orEmpty())
        binding.etEmployeeCode.setText(intent.getStringExtra(EX_EMP_CODE).orEmpty())
        binding.tvEmployeeName.text  = intent.getStringExtra(EX_EMP_NAME).orEmpty().trim()
        binding.cardEmployeeInfo.visibility = View.VISIBLE

        // Spinners are display-only here, so a one-item adapter is enough to
        // render the stored value — no masters call.
        oneItem(binding.spinnerDepartment,  intent.getStringExtra(EX_DEPT))
        oneItem(binding.spinnerShift,       intent.getStringExtra(EX_SHIFT))
        oneItem(binding.spinnerOccupation,  intent.getStringExtra(EX_DESIG))

        binding.etShiftHours.setText(hours(EX_SHIFT_H))
        binding.etWorkingHours.setText(hours(EX_WORK_H))
        binding.etIdleHours.setText(hours(EX_IDLE_H))

        val machines = intent.getStringExtra(EX_MACHINES).orEmpty()
        binding.tvSelectedMachines.text = machines.ifBlank { "-" }
        binding.tvMachineCount.text =
            if (machines.isBlank()) "0" else machines.split(',').size.toString()
    }

    private fun hours(key: String) =
        String.format(Locale.US, "%.2f", intent.getDoubleExtra(key, 0.0))

    private fun oneItem(spinner: android.widget.Spinner, value: String?) {
        val text = value?.trim().orEmpty().ifBlank { "-" }
        spinner.adapter = ArrayAdapter(this, R.layout.spinner_item_black, listOf(text))
    }

    /** Same styling setupTabs() applies in AttendanceActivity, minus the clicks. */
    private fun selectTypeTab(type: String) {
        val tabs = listOf(binding.tabRegular, binding.tabOT, binding.tabCash)
        tabs.forEach {
            it.setBackgroundResource(R.drawable.bg_tab_unselected)
            it.setTextColor(resources.getColor(R.color.hint_text, theme))
            it.setTypeface(null, Typeface.NORMAL)
        }
        // Leave has no tab on the entry form — relabel the first one rather than
        // leaving all three unselected, which reads as "no type recorded".
        if (type == "L") {
            binding.tabRegular.text = "Leave"
            binding.tabOT.visibility = View.GONE
            binding.tabCash.visibility = View.GONE
        }
        val selected = when (type) {
            "O"       -> binding.tabOT
            "C"       -> binding.tabCash
            else      -> binding.tabRegular      // R and L
        }
        selected.setBackgroundResource(R.drawable.bg_tab_selected)
        selected.setTextColor(resources.getColor(R.color.label_text, theme))
        selected.setTypeface(null, Typeface.BOLD)
    }

    private fun makeReadOnly() {
        // Capture / lookup actions have no meaning on a saved row.
        listOf(binding.btnCheck, binding.btnCamera, binding.btnSearch, binding.btnFaceValidate)
            .forEach { it.visibility = View.GONE }
        binding.layoutMachineNumbers.isClickable = false
        binding.progressBar.visibility = View.GONE

        // Submit becomes Back — the only action on this screen.
        binding.btnSubmit.text = "Back"
        binding.btnSubmit.setOnClickListener { finish() }

        // Disable every input in one pass rather than naming each field, so a
        // future field added to the entry form cannot arrive here still editable.
        disableInputs(binding.root)
    }

    private fun disableInputs(v: View) {
        // Skip the toolbar entirely: its navigation icon is a child ImageButton
        // and disabling it would kill the back arrow. Skip Back for the same
        // reason — it is the one control that must still work.
        if (v === binding.toolbar || v === binding.btnSubmit) return

        // Spinner is itself a ViewGroup, so it has to be handled before the
        // recursion or it would never be disabled — only its children would.
        if (v is android.widget.Spinner) {
            v.isEnabled = false
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) disableInputs(v.getChildAt(i))
            return
        }
        when (v) {
            // Left enabled so the value keeps full contrast; it just loses the
            // caret and the keyboard.
            is android.widget.EditText -> {
                v.isFocusable = false
                v.isFocusableInTouchMode = false
                v.isCursorVisible = false
                v.keyListener = null
            }
            // Button before TextView — Button extends TextView, and a button
            // left enabled here would still be tappable.
            is Button   -> v.isEnabled = false
            is TextView -> Unit
            else        -> v.isEnabled = false
        }
    }

    private fun displayDate(api: String): String = try {
        SimpleDateFormat("dd-MM-yyyy", Locale.getDefault())
            .format(SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).parse(api)!!)
    } catch (_: Exception) { api }
}
