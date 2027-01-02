package com.example.slsHrms

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.slsHrms.local.HrmsDatabase
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Support tool, not a test: writes a DECRYPTED copy of the offline database to
 * the app's external files dir so it can be pulled over adb. Only SELECTs run
 * against the live database.
 *
 * Skipped unless asked for with `-e exportDb true`, so run.ps1 never leaves a
 * plaintext copy on a phone. Face data is left out: no face_embedding table, and
 * face/photo fields inside queued payloads are replaced with a marker.
 */
@RunWith(AndroidJUnit4::class)
class DbExportTest {

    private val tables = listOf("outbox", "last_entry", "employee_restriction")
    private val faceField = Regex("face_?image|image|photo|embedding|vector|thumb|base64|b64", RegexOption.IGNORE_CASE)

    @Test
    fun exportWithoutFaceData() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("exportDb") == "true")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(ctx.getExternalFilesDir(null), "hrms_export.db")
        SQLiteDatabase.deleteDatabase(out)

        val src = HrmsDatabase.get(ctx).openHelper.readableDatabase
        SQLiteDatabase.openOrCreateDatabase(out, null).use { dst ->
            dst.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            for (table in tables) {
                src.query("SELECT sql FROM sqlite_master WHERE type='table' AND name='$table'").use {
                    check(it.moveToFirst()) { "table $table missing" }
                    dst.execSQL(it.getString(0))
                }
                var copied = 0L
                src.query("SELECT * FROM `$table`").use { c ->
                    while (c.moveToNext()) {
                        dst.insertOrThrow(table, null, row(c))
                        copied++
                    }
                }
                dst.rawQuery("SELECT COUNT(*) FROM `$table`", null).use {
                    it.moveToFirst()
                    assertEquals(table, copied, it.getLong(0))
                }
            }
        }
    }

    private fun row(c: Cursor) = ContentValues().apply {
        for (i in 0 until c.columnCount) {
            val name = c.getColumnName(i)
            when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> putNull(name)
                Cursor.FIELD_TYPE_INTEGER -> put(name, c.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> put(name, c.getDouble(i))
                Cursor.FIELD_TYPE_BLOB -> put(name, c.getBlob(i))
                else -> put(name, if (name == "payload_json") redact(c.getString(i)) else c.getString(i))
            }
        }
    }

    private fun redact(json: String): String = runCatching {
        JsonParser.parseString(json).also(::strip).toString()
    }.getOrDefault("[unparseable payload omitted]")

    private fun strip(e: JsonElement) {
        if (e.isJsonArray) e.asJsonArray.forEach(::strip)
        if (e.isJsonObject) {
            val o = e.asJsonObject
            for (key in o.keySet().toList()) {
                val v = o.get(key)
                if (faceField.containsMatchIn(key) && !v.isJsonNull) o.addProperty(key, "[removed]") else strip(v)
            }
        }
    }
}
