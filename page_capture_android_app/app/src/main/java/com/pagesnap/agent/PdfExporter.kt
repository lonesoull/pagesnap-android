package com.pagesnap.agent

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PdfExporter {

    fun exportToDownloads(context: Context, imageFiles: List<File>): String {
        require(imageFiles.isNotEmpty()) { "No screenshots to export." }

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "capture_session_$ts.pdf"

        val pdf = PdfDocument()
        try {
            imageFiles.forEachIndexed { idx, file ->
                val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return@forEachIndexed
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(bmp.width, bmp.height, idx + 1).create()
                    val page = pdf.startPage(pageInfo)
                    page.canvas.drawBitmap(bmp, 0f, 0f, null)
                    pdf.finishPage(page)
                } finally {
                    bmp.recycle()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PageSnap")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not create file in Downloads/PageSnap")
                resolver.openOutputStream(uri)?.use { out ->
                    pdf.writeTo(out)
                } ?: error("Failed to open PDF output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "PageSnap"
                )
                dir.mkdirs()
                val outFile = File(dir, filename)
                FileOutputStream(outFile).use { out ->
                    pdf.writeTo(out)
                }
            }
        } finally {
            pdf.close()
        }

        return "Downloads/PageSnap/$filename"
    }
}
