package dev.argus.bench

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.google.gson.GsonBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TAG = "ArgusBench"

/** Collects benchmark rows and writes them as JSON to the app's external files dir. */
class Report(private val context: Context, private val dir: File, val runId: String, val args: Map<String, String>) {

    private val rows = mutableListOf<Map<String, Any?>>()
    private val notes = mutableListOf<String>()
    private val gson = GsonBuilder().setPrettyPrinting().serializeSpecialFloatingPointValues().create()

    @Synchronized
    fun add(suite: String, row: Map<String, Any?>) {
        val full = linkedMapOf<String, Any?>("suite" to suite)
        full.putAll(row)
        rows += full
        Log.i(TAG, "ROW ${gson.newBuilder().create().toJson(full)}")
        flush()
    }

    @Synchronized
    fun note(text: String) {
        notes += text
        Log.i(TAG, "NOTE $text")
        flush()
    }

    @Synchronized
    fun flush(): File {
        dir.mkdirs()
        val file = File(dir, "$runId.json")
        val doc = linkedMapOf<String, Any?>(
            "runId" to runId,
            "args" to args,
            "device" to deviceInfo(context),
            "notes" to notes,
            "rows" to rows,
        )
        file.writeText(gson.toJson(doc))
        return file
    }

    companion object {
        fun newRunId(tag: String): String =
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-" + tag

        fun deviceInfo(context: Context): Map<String, Any?> {
            val am = context.getSystemService(ActivityManager::class.java)
            val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return linkedMapOf(
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
                "socManufacturer" to Build.SOC_MANUFACTURER,
                "socModel" to Build.SOC_MODEL,
                "android" to Build.VERSION.RELEASE,
                "sdk" to Build.VERSION.SDK_INT,
                "build" to Build.DISPLAY,
                "totalRamGb" to "%.1f".format(mem.totalMem / 1e9),
                "availRamGb" to "%.1f".format(mem.availMem / 1e9),
            )
        }
    }
}

object Metrics {

    /** Word error rate after lower-casing and stripping punctuation. */
    fun wer(reference: String, hypothesis: String): Double {
        fun words(s: String) = s.lowercase().replace(Regex("[^a-z0-9' ]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() }
        val r = words(reference)
        val h = words(hypothesis)
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        val d = Array(r.size + 1) { IntArray(h.size + 1) }
        for (i in 0..r.size) d[i][0] = i
        for (j in 0..h.size) d[0][j] = j
        for (i in 1..r.size) for (j in 1..h.size) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (r[i - 1] == h[j - 1]) 0 else 1)
        }
        return d[r.size][h.size].toDouble() / r.size
    }

    /** Share of letters that are Tamil script (U+0B80..U+0BFF). */
    fun tamilRatio(text: String): Double {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return 0.0
        return letters.count { it in '஀'..'௿' }.toDouble() / letters.length
    }

    fun replacementChars(text: String) = text.count { it == '�' }

    fun containsAny(text: String, needles: List<String>) = needles.any { text.lowercase().contains(it.lowercase()) }

    fun words(text: String) = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }

    data class Thermal(val headroom10s: Float, val status: Int, val batteryTempC: Float, val batteryPct: Int)

    fun thermal(context: Context): Thermal {
        val pm = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return Thermal(pm.getThermalHeadroom(10), pm.currentThermalStatus, temp, if (level >= 0) level * 100 / scale else -1)
    }

    fun r(x: Double?, digits: Int = 1): Double? = x?.let { if (it.isNaN()) null else "%.${digits}f".format(Locale.US, it).toDouble() }
}
