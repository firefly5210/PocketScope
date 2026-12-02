package com.pocketscope.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ExportedCsv(
    val fileName: String,
    val locationLabel: String,
    val rowCount: Int
)

/**
 * Formats and exports captured waveform snapshots to CSV files compatible with
 * MATLAB (`readtable`) and Python (`pandas.read_csv`).
 */
object CsvExporter {

    const val CSV_HEADER = "index,timestamp_ms,relative_s,raw,filtered"

    /**
     * Converts [snapshot] into a standard UTF-8 CSV string.
     */
    fun formatCsv(snapshot: SampleSnapshot): String {
        val sb = StringBuilder(snapshot.size * 48 + CSV_HEADER.length + 2)
        sb.append(CSV_HEADER).append('\n')
        if (snapshot.isEmpty) return sb.toString()

        val t0 = snapshot.timestampsMs[0]
        for (i in 0 until snapshot.size) {
            val ts = snapshot.timestampsMs[i]
            val relSec = (ts - t0) / 1000.0
            sb.append(i)
                .append(',')
                .append(ts)
                .append(',')
                .append(String.format(Locale.US, "%.4f", relSec))
                .append(',')
                .append(String.format(Locale.US, "%.6f", snapshot.raw[i]))
                .append(',')
                .append(String.format(Locale.US, "%.6f", snapshot.filtered[i]))
                .append('\n')
        }
        return sb.toString()
    }

    /**
     * Writes [snapshot] to `Downloads/PocketScope/` on Android 10+ via MediaStore
     * (no runtime storage permission needed) or app-scoped external Documents on Android 8-9.
     */
    fun export(
        context: Context,
        snapshot: SampleSnapshot,
        sourceTag: String
    ): Result<ExportedCsv> = runCatching {
        require(!snapshot.isEmpty) { "当前缓冲区无数据，无法导出" }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTag = sourceTag.lowercase(Locale.US).replace(Regex("[^a-z0-9_]+"), "_")
        val fileName = "pocketscope_${safeTag}_$stamp.csv"
        val csvBytes = formatCsv(snapshot).toByteArray(Charsets.UTF_8)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PocketScope")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建下载目录 CSV 文件")

            resolver.openOutputStream(uri)?.use { out ->
                out.write(csvBytes)
                out.flush()
            } ?: error("无法打开输出流写入 CSV")

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            ExportedCsv(
                fileName = fileName,
                locationLabel = "Downloads/PocketScope/$fileName",
                rowCount = snapshot.size
            )
        } else {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                ?: context.filesDir
            val outDir = File(baseDir, "PocketScope").apply { mkdirs() }
            val outFile = File(outDir, fileName)
            outFile.writeBytes(csvBytes)

            ExportedCsv(
                fileName = fileName,
                locationLabel = outFile.absolutePath,
                rowCount = snapshot.size
            )
        }
    }
}
