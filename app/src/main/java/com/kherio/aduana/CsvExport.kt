package com.kherio.aduana

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.kherio.aduana.data.LogRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes the history to a CSV file in the public Downloads folder (no storage permission needed). */
object CsvExport {
    private fun esc(s: String?): String {
        val v = s ?: ""
        // Also neutralise spreadsheet formulas coming from host names.
        val safe = if (v.isNotEmpty() && v[0] in "=+-@") "'$v" else v
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }

    fun csv(rows: List<LogRow>): String {
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("time,app,package,proto,ip,port,host\n")
        for (r in rows) {
            sb.append(f.format(Date(r.time))).append(',')
                .append(esc(r.label)).append(',')
                .append(esc(r.pkg)).append(',')
                .append(r.proto).append(',')
                .append(esc(r.ip)).append(',')
                .append(r.port).append(',')
                .append(esc(r.host)).append('\n')
        }
        return sb.toString()
    }

    /** Returns the file name. */
    fun save(ctx: Context, rows: List<LogRow>): String {
        val name = "aduana-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".csv"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("sin acceso a Descargas")
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(csv(rows).toByteArray()) }
        return name
    }
}
