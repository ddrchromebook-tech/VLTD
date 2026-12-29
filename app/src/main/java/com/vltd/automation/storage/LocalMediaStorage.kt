package com.vltd.automation.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.content.FileProvider
import com.vltd.automation.model.SavedFileEntry
import com.vltd.automation.parser.WhatsAppDetailsParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LocalMediaStorage(private val context: Context) {

    private val errorsDir: File
        get() = File(context.filesDir, "vltd_errors").apply { mkdirs() }

    private val receiptsDir: File
        get() = File(context.filesDir, "vltd_receipts").apply { mkdirs() }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * Captures current visible WebView canvas into a PNG bitmap on Main thread,
     * then writes to internal app storage AND public Pictures/VLTD_Errors.
     */
    suspend fun captureWebViewErrorScreenshot(
        webView: WebView,
        tag: String
    ): SavedFileEntry {
        val bitmap = withContext(Dispatchers.Main) {
            val w = webView.width.coerceAtLeast(1)
            val h = webView.height.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            webView.draw(canvas)
            bmp
        }

        return withContext(Dispatchers.IO) {
            val safeTag = WhatsAppDetailsParser.sanitizeForFilename(tag)
            val fileName = "VLTD_Error_${safeTag}_${timestamp()}.png"
            val internalFile = File(errorsDir, fileName)

            val pngBytes = ByteArrayOutputStream().use { baos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, baos)
                baos.toByteArray()
            }
            bitmap.recycle()

            FileOutputStream(internalFile).use { it.write(pngBytes) }

            val publicPath = saveImageToPictures(fileName, pngBytes)
            SavedFileEntry(
                file = internalFile,
                displayName = fileName,
                category = "Error Screenshot",
                publicLocation = publicPath,
                sizeBytes = internalFile.length(),
                modifiedMs = internalFile.lastModified()
            )
        }
    }

    private fun saveImageToPictures(fileName: String, bytes: ByteArray): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/VLTD_Errors"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                "Pictures/VLTD_Errors/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "VLTD_Errors"
                ).apply { mkdirs() }
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                outFile.absolutePath
            }
        }.getOrElse {
            "App Storage/${fileName}"
        }
    }

    /**
     * Downloads a Fitment Receipt PDF using the WebView's active cookies (preserving HttpOnly JSESSIONID)
     * and saves it renamed with the vehicle/chassis number at the end of the filename.
     */
    suspend fun downloadAndRenameReceiptPdf(
        downloadUrl: String,
        userAgent: String?,
        vehicleNo: String
    ): Result<SavedFileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val cookie = CookieManager.getInstance().getCookie(downloadUrl)
            val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/pdf,*/*")
            }

            try {
                val code = connection.responseCode
                if (code !in 200..299) {
                    error("Server returned HTTP $code while downloading receipt")
                }
                val bytes = connection.inputStream.use { it.readBytes() }
                if (bytes.isEmpty()) {
                    error("Downloaded file is empty")
                }
                val contentType = connection.contentType.orEmpty()
                val looksLikePdf = bytes.size >= 4 &&
                    bytes[0] == '%'.code.toByte() &&
                    bytes[1] == 'P'.code.toByte() &&
                    bytes[2] == 'D'.code.toByte() &&
                    bytes[3] == 'F'.code.toByte()

                if (!looksLikePdf && contentType.contains("text/html", ignoreCase = true)) {
                    error("Response was HTML instead of PDF (session may have expired or receipt not found)")
                }

                saveReceiptPdfBytes(bytes, vehicleNo)
            } finally {
                connection.disconnect()
            }
        }
    }

    /**
     * Saves PDF bytes locally with filename ALWAYS ending in _<VEHICLE_NO>.pdf.
     */
    suspend fun saveReceiptPdfBytes(
        bytes: ByteArray,
        vehicleNo: String
    ): SavedFileEntry = withContext(Dispatchers.IO) {
        val safeVehicle = WhatsAppDetailsParser.sanitizeForFilename(vehicleNo)
        val fileName = "Fitment_Receipt_${safeVehicle}.pdf"
        val internalFile = File(receiptsDir, fileName)
        FileOutputStream(internalFile).use { it.write(bytes) }

        val publicPath = savePdfToDownloads(fileName, bytes)
        SavedFileEntry(
            file = internalFile,
            displayName = fileName,
            category = "Fitment Receipt PDF",
            publicLocation = publicPath,
            sizeBytes = internalFile.length(),
            modifiedMs = internalFile.lastModified()
        )
    }

    /**
     * Copies a user-picked PDF Uri into internal receipts folder renamed with _<VEHICLE_NO>.pdf.
     */
    suspend fun importPickedPdf(uri: Uri, vehicleNo: String): Result<SavedFileEntry> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Unable to read selected PDF")
                if (bytes.isEmpty()) error("Selected PDF is empty")
                saveReceiptPdfBytes(bytes, vehicleNo)
            }
        }

    private fun savePdfToDownloads(fileName: String, bytes: ByteArray): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/VLTD_Receipts"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                "Downloads/VLTD_Receipts/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "VLTD_Receipts"
                ).apply { mkdirs() }
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                outFile.absolutePath
            }
        }.getOrElse {
            "App Storage/$fileName"
        }
    }

    suspend fun readFileAsBase64(file: File): String = withContext(Dispatchers.IO) {
        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
    }

    fun getShareableUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun listSavedFiles(): List<SavedFileEntry> {
        val shots = errorsDir.listFiles().orEmpty()
            .filter { it.isFile }
            .map {
                SavedFileEntry(
                    file = it,
                    displayName = it.name,
                    category = "Error Screenshot",
                    publicLocation = "Pictures/VLTD_Errors/${it.name}",
                    sizeBytes = it.length(),
                    modifiedMs = it.lastModified()
                )
            }

        val pdfs = receiptsDir.listFiles().orEmpty()
            .filter { it.isFile }
            .map {
                SavedFileEntry(
                    file = it,
                    displayName = it.name,
                    category = "Fitment Receipt PDF",
                    publicLocation = "Downloads/VLTD_Receipts/${it.name}",
                    sizeBytes = it.length(),
                    modifiedMs = it.lastModified()
                )
            }

        return (shots + pdfs).sortedByDescending { it.modifiedMs }
    }
}
