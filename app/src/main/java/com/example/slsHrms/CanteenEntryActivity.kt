package com.example.slsHrms

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.example.slsHrms.api.*
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Canteen entry as a spreadsheet for one date: EB No | Name | Meals | Rate |
 * Amount | Save. Saved rows lock; saving the last row opens a fresh one below.
 *
 * ponytail: rows are plain inflated views in a ScrollView, not a RecyclerView —
 * EditTexts in recycled holders need watcher bookkeeping. Fine for a few hundred
 * rows a day; switch to RecyclerView if a date ever holds thousands.
 */
class CanteenEntryActivity : AppCompatActivity() {

    // ponytail: mirrors DEFAULT_RATE_OF_MEALS on the server, which is what is
    // actually stored; saved rows show their stored rate instead.
    private val defaultRate = 40

    private val apiDate  = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val dispDate = SimpleDateFormat("dd-MM-yyyy", Locale.getDefault())

    private var branchId = 0
    private var userId   = 0
    private var date     = ""

    private lateinit var container: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvDate: TextView
    private lateinit var tvTotal: TextView

    /** One spreadsheet line; [view] is its inflated item_canteen_row. */
    private inner class Row(val view: View) {
        val etEbNo: EditText  = view.findViewById(R.id.etEbNo)
        val tvName: TextView  = view.findViewById(R.id.tvName)
        val etMeals: EditText = view.findViewById(R.id.etMeals)
        val tvRate: TextView  = view.findViewById(R.id.tvRate)
        val tvAmount: TextView = view.findViewById(R.id.tvAmount)
        val btnSave: ImageView = view.findViewById(R.id.btnSave)
        var ebId = 0
        var rate = defaultRate
        var saved = false
        val meals get() = etMeals.text.toString().toIntOrNull() ?: 0
    }

    private val rows = mutableListOf<Row>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_canteen_entry)

        branchId = intent.getIntExtra("BRANCH_ID", 0)
        userId   = getSharedPreferences("LoginPrefs", MODE_PRIVATE).getInt("user_id", 0)

        val toolbar = findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        toolbar.setNavigationOnClickListener { finish() }

        container   = findViewById(R.id.rowsContainer)
        scroll      = findViewById(R.id.scroll)
        progressBar = findViewById(R.id.progressBar)
        tvDate      = findViewById(R.id.tvDate)
        tvTotal     = findViewById(R.id.tvTotal)

        findViewById<View>(R.id.btnDate).setOnClickListener { pickDate() }
        setDate(apiDate.format(Calendar.getInstance().time))
    }

    private fun pickDate() {
        val cal = Calendar.getInstance()
        try { apiDate.parse(date)?.let { cal.time = it } } catch (_: Exception) {}
        DatePickerDialog(this, { _, y, m, d ->
            cal.set(y, m, d)
            setDate(apiDate.format(cal.time))
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun setDate(newDate: String) {
        date = newDate
        tvDate.text = dispDate.format(apiDate.parse(date)!!)
        loadDate()
    }

    // ── Load the date's saved rows, then one blank row ─────────────────────────

    private fun loadDate() {
        container.removeAllViews()
        rows.clear()
        updateTotal()
        progressBar.visibility = View.VISIBLE
        RetrofitClient.getApiService(this).getCanteenEntries(
            branchId = branchId.takeIf { it > 0 }, fromDate = date, toDate = date
        ).enqueue(object : Callback<CanteenListResponse> {
            override fun onResponse(call: Call<CanteenListResponse>, response: Response<CanteenListResponse>) {
                progressBar.visibility = View.GONE
                if (!response.isSuccessful) {
                    Toast.makeText(this@CanteenEntryActivity, "Could not load entries (${response.code()})", Toast.LENGTH_SHORT).show()
                }
                // Oldest first, so the sheet reads top-down in entry order.
                response.body()?.entries.orEmpty().reversed().forEach { e ->
                    addRow().apply {
                        etEbNo.setText(e.empCode ?: "")   // first: its watcher clears ebId/name
                        ebId = e.ebId ?: 0
                        rate = e.rateOfMeals ?: defaultRate
                        tvName.text = e.empName ?: ""
                        etMeals.setText(e.noOfMeals?.toString() ?: "")
                        lock()
                    }
                }
                addBlankRow()
            }
            override fun onFailure(call: Call<CanteenListResponse>, t: Throwable) {
                progressBar.visibility = View.GONE
                Toast.makeText(this@CanteenEntryActivity, "Error: ${t.localizedMessage}", Toast.LENGTH_SHORT).show()
                addBlankRow()
            }
        })
    }

    private fun addRow(): Row {
        val view = LayoutInflater.from(this).inflate(R.layout.item_canteen_row, container, false)
        container.addView(view)
        return Row(view).also { row ->
            rows += row
            row.tvRate.text = row.rate.toString()
            row.etMeals.doAfterTextChanged { showAmount(row) }
            // Name appears ~0.6 s after typing stops, not only when focus leaves.
            val lookupSoon = Runnable { if (!row.saved) lookup(row) }
            row.etEbNo.doAfterTextChanged {
                if (row.saved) return@doAfterTextChanged
                row.ebId = 0; row.tvName.text = ""
                row.etEbNo.removeCallbacks(lookupSoon)
                if (!it.isNullOrBlank()) row.etEbNo.postDelayed(lookupSoon, 600)
            }
            row.etEbNo.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus && !row.saved) lookup(row) }
            row.etMeals.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) { save(row); true } else false
            }
            row.btnSave.setOnClickListener { save(row) }
        }
    }

    private fun addBlankRow() {
        val row = addRow()
        row.etEbNo.requestFocus()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN); row.etEbNo.requestFocus() }
    }

    private fun showAmount(row: Row) {
        row.tvRate.text = row.rate.toString()
        row.tvAmount.text = if (row.meals > 0) "₹${row.meals * row.rate}" else ""
    }

    private fun Row.lock() {
        saved = true
        showAmount(this)
        etEbNo.isEnabled = false
        etMeals.isEnabled = false
        btnSave.setImageResource(R.drawable.ic_check)
        btnSave.setColorFilter(0xFF2E7D32.toInt())
        btnSave.isClickable = false
        view.setBackgroundColor(0xFFF1F8E9.toInt())
        updateTotal()
    }

    private fun updateTotal() {
        val done = rows.filter { it.saved }
        tvTotal.text = "Saved: ${done.size}   Meals: ${done.sumOf { it.meals }}   Amount: ₹${done.sumOf { it.meals * it.rate }}"
    }

    // ── EB No lookup ───────────────────────────────────────────────────────────

    private fun lookup(row: Row, then: (() -> Unit)? = null) {
        val code = row.etEbNo.text.toString().trim()
        if (code.isEmpty()) return
        row.tvName.text = "Searching…"
        RetrofitClient.getApiService(this).searchEmployees(code, branchId.takeIf { it > 0 })
            .enqueue(object : Callback<EmployeeResponse> {
                override fun onResponse(call: Call<EmployeeResponse>, response: Response<EmployeeResponse>) {
                    // Exact EB No only — a partial match would book meals to the wrong person.
                    val emp = response.body()?.employees?.firstOrNull { it.empCode.equals(code, ignoreCase = true) }
                    if (row.etEbNo.text.toString().trim() != code) return   // typed on since
                    row.ebId = emp?.id ?: 0
                    row.tvName.text = emp?.name ?: "Not found"
                    if (emp != null) then?.invoke()
                }
                override fun onFailure(call: Call<EmployeeResponse>, t: Throwable) {
                    row.tvName.text = "Lookup failed"
                }
            })
    }

    // ── Save one row (status 3 on the server) ──────────────────────────────────

    private fun save(row: Row) {
        if (row.saved) return
        if (branchId <= 0) {
            showAlert("Missing Branch", "Select a branch on the dashboard first", AlertType.WARNING); return
        }
        if (row.etEbNo.text.isNullOrBlank()) {
            showAlert("Missing EB No", "Enter the EB No", AlertType.WARNING); return
        }
        if (row.ebId <= 0) {               // lookup not finished yet: finish it, then save
            lookup(row) { save(row) }; return
        }
        if (row.meals <= 0) {
            showAlert("Missing Meals", "No. of meals must be greater than 0", AlertType.WARNING); return
        }
        if (rows.any { it !== row && it.saved && it.ebId == row.ebId }) {
            showAlert("Already Entered", "${row.tvName.text} already has a canteen entry for this date", AlertType.WARNING); return
        }

        row.btnSave.isEnabled = false
        RetrofitClient.getApiService(this)
            .saveCanteenEntry(CanteenSaveRequest(null, row.ebId, branchId, date, row.meals, userId))
            .enqueue(object : Callback<LeaveSaveResponse> {
                override fun onResponse(call: Call<LeaveSaveResponse>, response: Response<LeaveSaveResponse>) {
                    row.btnSave.isEnabled = true
                    val body = response.body()
                    if (response.isSuccessful && body?.status == "success") {
                        row.lock()
                        if (rows.last() === row) addBlankRow()
                    } else {
                        // On an HTTP error the message is in errorBody, not body.
                        val msg = body?.message
                            ?: response.errorBody()?.string()?.let { extractErrorMessage(it) }
                            ?: "Save failed (${response.code()})"
                        showAlert("Not Saved", msg)
                    }
                }
                override fun onFailure(call: Call<LeaveSaveResponse>, t: Throwable) {
                    row.btnSave.isEnabled = true
                    showAlert("Network Error", t.localizedMessage ?: "Request failed")
                }
            })
    }
}
