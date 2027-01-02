package com.vltd.automation.storage

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.PixelCopy
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.vltd.automation.model.SavedFileEntry
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.util.NetworkResilience
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class LocalMediaStorage(context: Context) {

    private val appContext: Context = context.applicationContext

    private val errorsDir: File
        get() = File(appContext.filesDir, "vltd_errors").apply { mkdirs() }

    private val receiptsDir: File
        get() = File(appContext.filesDir, "vltd_receipts").apply { mkdirs() }

    private fun timestampWithMillis(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /**
     * Captures the WebView into a PNG bitmap (using PixelCopy on API 26+ when shown & attached to a Window,
     * falling back safely to scaled software draw on a white canvas), then writes to internal app storage
     * AND public Pictures/VLTD_Errors.
     */
    suspend fun captureWebViewErrorScreenshot(
        webView: WebView,
        tag: String,
        window: Window? = null
    ): SavedFileEntry {
        val bitmap = withContext(Dispatchers.Main) {
            val rawW = webView.width
            val rawH = webView.height
            val displayMetrics = appContext.resources.displayMetrics
            val safeW = if (rawW > 0) rawW else displayMetrics.widthPixels.coerceAtLeast(360)
            val safeH = if (rawH > 0) rawH else displayMetrics.heightPixels.coerceAtLeast(640)

            val scale = minOf(
                1f,
                MAX_SCREENSHOT_DIMENSION.toFloat() / safeW.toFloat(),
                MAX_SCREENSHOT_DIMENSION.toFloat() / safeH.toFloat()
            )
            val targetW = (safeW * scale).toInt().coerceAtLeast(1)
            val targetH = (safeH * scale).toInt().coerceAtLeast(1)

            val pixelCopied = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                window != null &&
                webView.isShown &&
                rawW > 0 &&
                rawH > 0
            ) {
                captureViaPixelCopy(window, webView, rawW, rawH)
            } else {
                null
            }

            if (pixelCopied != null) {
                pixelCopied
            } else {
                val bmp = try {
                    Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                } catch (_: OutOfMemoryError) {
                    val halfW = (targetW / 2).coerceAtLeast(1)
                    val halfH = (targetH / 2).coerceAtLeast(1)
                    Bitmap.createBitmap(halfW, halfH, Bitmap.Config.ARGB_8888)
                }
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                if (rawW > 0 && rawH > 0) {
                    val effScaleX = bmp.width.toFloat() / rawW.toFloat()
                    val effScaleY = bmp.height.toFloat() / rawH.toFloat()
                    if (effScaleX < 1f || effScaleY < 1f) {
                        canvas.scale(effScaleX, effScaleY)
                    }
                    runCatching { webView.draw(canvas) }
                }
                bmp
            }
        }

        return try {
            withContext(Dispatchers.IO) {
                val pngBytes = ByteArrayOutputStream().use { baos ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 95, baos)
                    baos.toByteArray()
                }
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }

                val fileName = buildErrorScreenshotFileName(tag, timestampWithMillis())
                val internalFile = File(errorsDir, fileName)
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
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun captureViaPixelCopy(
        window: Window,
        webView: WebView,
        rawW: Int,
        rawH: Int
    ): Bitmap? {
        val loc = IntArray(2)
        webView.getLocationInWindow(loc)
        val decor = window.decorView
        val left = loc[0].coerceAtLeast(0)
        val top = loc[1].coerceAtLeast(0)
        val right = (loc[0] + rawW).coerceAtMost(decor.width)
        val bottom = (loc[1] + rawH).coerceAtMost(decor.height)
        if (right <= left || bottom <= top) return null

        val srcRect = Rect(left, top, right, bottom)
        val copyScale = minOf(
            1f,
            MAX_SCREENSHOT_DIMENSION.toFloat() / srcRect.width().toFloat(),
            MAX_SCREENSHOT_DIMENSION.toFloat() / srcRect.height().toFloat()
        )
        val copyW = (srcRect.width() * copyScale).toInt().coerceAtLeast(1)
        val copyH = (srcRect.height() * copyScale).toInt().coerceAtLeast(1)
        val bmp = try {
            Bitmap.createBitmap(copyW, copyH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        val abandoned = AtomicBoolean(false)
        val callbackDone = AtomicBoolean(false)
        val recycled = AtomicBoolean(false)
        fun recycleOnce() {
            if (recycled.compareAndSet(false, true) && !bmp.isRecycled) {
                bmp.recycle()
            }
        }

        val success = try {
            withTimeoutOrNull(PIXEL_COPY_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        abandoned.set(true)
                        if (callbackDone.get()) {
                            recycleOnce()
                        }
                    }
                    runCatching {
                        PixelCopy.request(
                            window,
                            srcRect,
                            bmp,
                            { copyResult ->
                                callbackDone.set(true)
                                if (abandoned.get() || !cont.isActive) {
                                    recycleOnce()
                                } else {
                                    cont.resume(copyResult == PixelCopy.SUCCESS)
                                }
                            },
                            Handler(Looper.getMainLooper())
                        )
                    }.onFailure {
                        callbackDone.set(true)
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } == true
        } catch (ce: CancellationException) {
            abandoned.set(true)
            if (callbackDone.get()) {
                recycleOnce()
            }
            throw ce
        }

        return if (success) {
            bmp
        } else {
            // Never recycle while RenderThread may still be copying into bmp; the listener recycles on completion.
            abandoned.set(true)
            if (callbackDone.get()) {
                recycleOnce()
            }
            null
        }
    }

    private fun saveImageToPictures(fileName: String, bytes: ByteArray): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_PICTURES}/VLTD_Errors"
                val resolver = appContext.contentResolver
                deleteExistingMediaStoreEntry(
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    displayName = fileName,
                    relativePath = relPath
                )
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return "App Storage/$fileName"
                try {
                    val out = resolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open MediaStore output stream")
                    out.use { it.write(bytes) }
                    val publishValues = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, publishValues, null, null)
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
                "Pictures/VLTD_Errors/$fileName"
            } else {
                if (!hasLegacyExternalWritePermission()) {
                    return "App Storage/$fileName"
                }
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "VLTD_Errors"
                ).apply { mkdirs() }
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(outFile.absolutePath),
                    arrayOf("image/png"),
                    null
                )
                outFile.absolutePath
            }
        }.getOrElse {
            "App Storage/$fileName"
        }
    }

    /**
     * Downloads a Fitment Receipt PDF using the WebView's active cookies ONLY on strictly validated
     * Vahan/Parivahan HTTPS hops (never forwarding cookies across untrusted redirects) and saves it
     * renamed with the vehicle/chassis number at the end of the filename.
     */
    suspend fun downloadAndRenameReceiptPdf(
        downloadUrl: String,
        userAgent: String?,
        vehicleNo: String,
        refererUrl: String? = null
    ): Result<SavedFileEntry> = withContext(Dispatchers.IO) {
        val activeConnection = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { activeConnection.getAndSet(null)?.disconnect() }
            }
        }
        try {
            val trimmedInitial = downloadUrl.trim()
            if (!UrlValidator.isTrustedVahanDownloadUrl(trimmedInitial)) {
                throw SecurityException("Untrusted receipt download URL blocked.")
            }

            val safeReferer = refererUrl?.trim()?.takeIf { UrlValidator.isTrustedVahanUrl(it) }
            val cleanUserAgent = NetworkResilience.sanitizeWebViewUserAgent(userAgent)

            var lastFailure: Throwable? = null
            for (attempt in 0 until MAX_DOWNLOAD_ATTEMPTS) {
                currentCoroutineContext().ensureActive()
                var conn: HttpURLConnection? = null
                try {
                    conn = openTrustedVahanConnection(
                        initialUrl = trimmedInitial,
                        userAgent = cleanUserAgent,
                        refererUrl = safeReferer,
                        activeConnection = activeConnection
                    )
                    currentCoroutineContext().ensureActive()
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        if (NetworkResilience.isTransientHttpStatus(code) && attempt + 1 < MAX_DOWNLOAD_ATTEMPTS) {
                            lastFailure = IllegalStateException("Server returned HTTP $code while downloading receipt")
                            activeConnection.compareAndSet(conn, null)
                            runCatching { conn.disconnect() }
                            conn = null
                            delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_200L))
                            continue
                        }
                        error("Server returned HTTP $code while downloading receipt")
                    }
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_PDF_BYTES) {
                        error("Receipt PDF exceeds maximum allowed size (15 MB).")
                    }

                    val bytes = conn.inputStream.use { input ->
                        readStreamBounded(input, MAX_PDF_BYTES)
                    }
                    if (bytes.isEmpty()) {
                        error("Downloaded file is empty")
                    }
                    val contentType = conn.contentType.orEmpty()
                    if (!hasPdfMagicBytes(bytes)) {
                        if (contentType.contains("text/html", ignoreCase = true)) {
                            error("Response was HTML instead of PDF (session may have expired or receipt not found)")
                        }
                        error("Downloaded file is not a valid PDF document.")
                    }

                    return@withContext Result.success(saveReceiptPdfBytes(bytes, vehicleNo))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastFailure = t
                    if (NetworkResilience.isTransientException(t) && attempt + 1 < MAX_DOWNLOAD_ATTEMPTS) {
                        delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_200L))
                        continue
                    }
                    throw t
                } finally {
                    if (conn != null) {
                        activeConnection.compareAndSet(conn, null)
                        runCatching { conn.disconnect() }
                    }
                }
            }
            Result.failure(lastFailure ?: IllegalStateException("Receipt download failed after retries"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(t)
        } finally {
            cancelHandle?.dispose()
            runCatching { activeConnection.getAndSet(null)?.disconnect() }
        }
    }

    private suspend fun openTrustedVahanConnection(
        initialUrl: String,
        userAgent: String?,
        refererUrl: String?,
        activeConnection: AtomicReference<HttpURLConnection?>
    ): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            if (!UrlValidator.isTrustedVahanDownloadUrl(currentUrl)) {
                throw SecurityException("Untrusted receipt redirect URL blocked.")
            }
            val parsed = URL(currentUrl)
            val hopCookie = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                if (!hopCookie.isNullOrBlank()) setRequestProperty("Cookie", hopCookie)
                if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                if (!refererUrl.isNullOrBlank()) setRequestProperty("Referer", refererUrl)
                setRequestProperty("Accept", "application/pdf,*/*")
            }
            activeConnection.set(conn)
            try {
                val code = conn.responseCode
                if (code in REDIRECT_HTTP_CODES) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    activeConnection.compareAndSet(conn, null)
                    conn.disconnect()
                    if (loc.isEmpty()) error("Redirect without Location header while downloading receipt")
                    val nextUrl = UrlValidator.resolveAgainst(currentUrl, loc)
                    if (!UrlValidator.isTrustedVahanDownloadUrl(nextUrl)) {
                        throw SecurityException("Untrusted receipt redirect target blocked.")
                    }
                    currentUrl = nextUrl
                    redirects++
                } else {
                    return conn
                }
            } catch (t: Throwable) {
                activeConnection.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
                throw t
            }
        }
        error("Too many redirects while downloading receipt")
    }

    private suspend fun readStreamBounded(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                error("PDF exceeds maximum allowed size (${maxBytes / (1024L * 1024L)} MB).")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Renders the Fitment Receipt / Certificate currently displayed in the WebView onto a
     * SINGLE A4 Portrait PDF page (595 x 842 pt, matching Chrome Print -> Save as PDF) and
     * saves it as `VLTD <CHASSIS_OR_VEHICLE_NO>.pdf`.
     */
    suspend fun captureWebViewAsReceiptPdf(
        webView: WebView,
        vehicleNo: String,
        desktopBoundsJson: String = ""
    ): Result<SavedFileEntry> {
        return try {
            val bounds = runCatching {
                if (desktopBoundsJson.isBlank()) null else org.json.JSONObject(desktopBoundsJson)
            }.getOrNull()

            val doc = withContext(Dispatchers.Main) {
                val displayMetrics = appContext.resources.displayMetrics
                val wvW = webView.width.takeIf { it > 0 } ?: displayMetrics.widthPixels.coerceAtLeast(360)
                val wvH = webView.height.takeIf { it > 0 } ?: displayMetrics.heightPixels.coerceAtLeast(640)
                val crop = computeReceiptCropRect(
                    webViewWidth = wvW,
                    webViewHeight = wvH,
                    density = displayMetrics.density.coerceAtLeast(1f),
                    bounds = bounds
                )

                // Exact A4 Portrait size in PDF points (210mm x 297mm = 595 x 842 pt, matching Chrome Print PDF)
                val pageW = A4_PORTRAIT_WIDTH_PT
                val pageH = A4_PORTRAIT_HEIGHT_PT
                val marginX = 28f
                val marginTop = 24f
                val marginBottom = 24f
                val drawW = pageW - (marginX * 2f)
                val drawH = pageH - marginTop - marginBottom
                val scaleToFit = minOf(drawW / crop.width, drawH / crop.height)
                val renderedW = crop.width * scaleToFit
                val offsetX = marginX + (drawW - renderedW) / 2f
                val offsetY = marginTop

                val savedScrollX = webView.scrollX
                val savedScrollY = webView.scrollY
                val pdfDoc = PdfDocument()
                try {
                    webView.scrollTo(0, 0)
                    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
                    val page = pdfDoc.startPage(pageInfo)
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    canvas.save()
                    canvas.clipRect(marginX, marginTop, pageW - marginX, pageH - marginBottom)
                    canvas.translate(offsetX, offsetY)
                    canvas.scale(scaleToFit, scaleToFit)
                    canvas.translate(-crop.left, -crop.top)
                    webView.draw(canvas)
                    canvas.restore()
                    pdfDoc.finishPage(page)
                    pdfDoc
                } catch (t: Throwable) {
                    runCatching { pdfDoc.close() }
                    throw t
                } finally {
                    webView.scrollTo(savedScrollX, savedScrollY)
                }
            }
            val rawPdfBytes = try {
                withContext(Dispatchers.IO) {
                    ByteArrayOutputStream().use { out ->
                        doc.writeTo(out)
                        out.toByteArray()
                    }
                }
            } finally {
                runCatching { doc.close() }
            }
            val pdfBytes = if (rawPdfBytes.size > PdfSizeOptimizer.TARGET_MAX_BYTES) {
                val compressed = withContext(Dispatchers.IO) {
                    PdfSizeOptimizer.compressSinglePagePdfUnderLimit(
                        appContext,
                        rawPdfBytes,
                        PdfSizeOptimizer.TARGET_MAX_BYTES
                    )
                }
                if (compressed.size <= PdfSizeOptimizer.TARGET_MAX_BYTES) {
                    compressed
                } else {
                    // Fallback: rasterize WebView directly onto an A4 Portrait bitmap using exact clamped crop
                    val directBmp = withContext(Dispatchers.Main) {
                        val displayMetrics = appContext.resources.displayMetrics
                        val wvW = webView.width.takeIf { it > 0 } ?: displayMetrics.widthPixels.coerceAtLeast(360)
                        val wvH = webView.height.takeIf { it > 0 } ?: displayMetrics.heightPixels.coerceAtLeast(640)
                        val crop = computeReceiptCropRect(
                            webViewWidth = wvW,
                            webViewHeight = wvH,
                            density = displayMetrics.density.coerceAtLeast(1f),
                            bounds = bounds
                        )
                        val bmpW = 1190
                        val bmpH = 1684
                        val marginX = 56f
                        val marginY = 48f
                        val scaleFit = minOf((bmpW - 2f * marginX) / crop.width, (bmpH - 2f * marginY) / crop.height)
                        val offsetX = marginX + ((bmpW - 2f * marginX) - (crop.width * scaleFit)) / 2f
                        val savedX = webView.scrollX
                        val savedY = webView.scrollY
                        try {
                            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                            val c = Canvas(bmp)
                            c.drawColor(Color.WHITE)
                            webView.scrollTo(0, 0)
                            c.save()
                            c.clipRect(marginX, marginY, bmpW - marginX, bmpH - marginY)
                            c.translate(offsetX, marginY)
                            c.scale(scaleFit, scaleFit)
                            c.translate(-crop.left, -crop.top)
                            runCatching { webView.draw(c) }
                            c.restore()
                            bmp
                        } catch (_: OutOfMemoryError) {
                            null
                        } finally {
                            webView.scrollTo(savedX, savedY)
                        }
                    }
                    if (directBmp != null) {
                        try {
                            withContext(Dispatchers.IO) {
                                PdfSizeOptimizer.compressBitmapToA4PdfUnderLimit(
                                    directBmp,
                                    PdfSizeOptimizer.TARGET_MAX_BYTES
                                )
                            } ?: compressed
                        } finally {
                            if (!directBmp.isRecycled) directBmp.recycle()
                        }
                    } else {
                        compressed
                    }
                }
            } else {
                rawPdfBytes
            }
            Result.success(saveReceiptPdfBytes(pdfBytes, vehicleNo, allowCompress = false))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(t)
        }
    }

    /**
     * Saves PDF bytes locally as `VLTD <CHASSIS_OR_VEHICLE_NO>.pdf`, automatically compressing
     * single-page PDFs above 80 KB so portal uploads stay reliable and fast.
     */
    suspend fun saveReceiptPdfBytes(
        bytes: ByteArray,
        vehicleNo: String,
        allowCompress: Boolean = true
    ): SavedFileEntry = withContext(Dispatchers.IO) {
        require(bytes.isNotEmpty()) { "PDF content is empty." }
        require(bytes.size.toLong() <= MAX_PDF_BYTES) { "PDF exceeds maximum allowed size (15 MB)." }
        require(hasPdfMagicBytes(bytes)) { "File does not have a valid PDF header." }

        val finalBytes = if (allowCompress && bytes.size > PdfSizeOptimizer.TARGET_MAX_BYTES) {
            PdfSizeOptimizer.compressSinglePagePdfUnderLimit(
                appContext,
                bytes,
                PdfSizeOptimizer.TARGET_MAX_BYTES
            )
        } else {
            bytes
        }

        val fileName = buildReceiptFileName(vehicleNo)
        val internalFile = File(receiptsDir, fileName)
        val tempFile = File.createTempFile("receipt_", ".tmp", receiptsDir)
        try {
            FileOutputStream(tempFile).use { it.write(finalBytes) }
            synchronized(receiptWriteLock) {
                // Atomic same-directory rename on Android ext4/f2fs without pre-deleting existing receipt
                if (!tempFile.renameTo(internalFile)) {
                    tempFile.copyTo(internalFile, overwrite = true)
                    runCatching { tempFile.delete() }
                }
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }

        val publicPath = savePdfToDownloads(fileName, finalBytes)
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
            try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: error("Unable to read selected PDF")
                val bytes = input.use { readStreamBounded(it, MAX_PDF_BYTES) }
                if (bytes.isEmpty()) error("Selected PDF is empty")
                if (!hasPdfMagicBytes(bytes)) error("Selected file is not a valid PDF document.")
                Result.success(saveReceiptPdfBytes(bytes, vehicleNo))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                Result.failure(t)
            }
        }

    private fun savePdfToDownloads(fileName: String, bytes: ByteArray): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/VLTD_Receipts"
                val resolver = appContext.contentResolver
                deleteExistingMediaStoreEntry(
                    collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    displayName = fileName,
                    relativePath = relPath
                )
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "App Storage/$fileName"
                try {
                    val out = resolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open MediaStore output stream")
                    out.use { it.write(bytes) }
                    val publishValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, publishValues, null, null)
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
                "Downloads/VLTD_Receipts/$fileName"
            } else {
                if (!hasLegacyExternalWritePermission()) {
                    return "App Storage/$fileName"
                }
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "VLTD_Receipts"
                ).apply { mkdirs() }
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(outFile.absolutePath),
                    arrayOf("application/pdf"),
                    null
                )
                outFile.absolutePath
            }
        }.getOrElse {
            "App Storage/$fileName"
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun deleteExistingMediaStoreEntry(
        collection: Uri,
        displayName: String,
        relativePath: String
    ) {
        runCatching {
            val normalized = relativePath.trimEnd('/')
            val withSlash = "$normalized/"
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
            appContext.contentResolver.delete(
                collection,
                selection,
                arrayOf(displayName, normalized, withSlash)
            )
        }
    }

    private fun hasLegacyExternalWritePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    private fun isFileInsideDir(file: File, dir: File): Boolean =
        Companion.isFileInsideDir(file, dir)

    fun isValidReceiptFile(file: File): Boolean =
        Companion.isValidReceiptFile(file, receiptsDir)

    suspend fun readFileAsBase64(file: File): String = withContext(Dispatchers.IO) {
        if (!isFileInsideDir(file, receiptsDir)) {
            throw SecurityException("Access denied: file is outside receipts directory.")
        }
        if (!file.exists() || !file.isFile) {
            error("Receipt PDF file does not exist.")
        }
        if (file.length() > MAX_PDF_BYTES) {
            error("Receipt PDF exceeds maximum allowed size (15 MB).")
        }
        val bytes = file.readBytes()
        if (bytes.size.toLong() > MAX_PDF_BYTES) {
            error("Receipt PDF exceeds maximum allowed size (15 MB).")
        }
        if (!hasPdfMagicBytes(bytes)) {
            error("Selected file is not a valid PDF document.")
        }
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun getShareableUri(file: File): Uri {
        if (!isFileInsideDir(file, receiptsDir) && !isFileInsideDir(file, errorsDir)) {
            throw SecurityException("Access denied: file is outside managed storage directories.")
        }
        return FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
    }

    fun deleteSavedFile(file: File): Boolean {
        val inReceipts = isFileInsideDir(file, receiptsDir)
        val inErrors = isFileInsideDir(file, errorsDir)
        if (!inReceipts && !inErrors) return false

        val deleted = runCatching { !file.exists() || file.delete() }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (inReceipts) {
                deleteExistingMediaStoreEntry(
                    collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    displayName = file.name,
                    relativePath = "${Environment.DIRECTORY_DOWNLOADS}/VLTD_Receipts"
                )
            } else if (inErrors) {
                deleteExistingMediaStoreEntry(
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    displayName = file.name,
                    relativePath = "${Environment.DIRECTORY_PICTURES}/VLTD_Errors"
                )
            }
        } else if (hasLegacyExternalWritePermission()) {
            runCatching {
                @Suppress("DEPRECATION")
                val publicDir = if (inReceipts) {
                    File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "VLTD_Receipts"
                    )
                } else {
                    File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                        "VLTD_Errors"
                    )
                }
                val externalFile = File(publicDir, file.name)
                if (isFileInsideDir(externalFile, publicDir) && externalFile.exists() && externalFile.delete()) {
                    MediaScannerConnection.scanFile(
                        appContext,
                        arrayOf(externalFile.absolutePath),
                        null,
                        null
                    )
                }
            }
        }
        return deleted
    }

    suspend fun cleanupOldFiles(maxAgeDays: Int = 14): Int = withContext(Dispatchers.IO) {
        if (maxAgeDays <= 0) return@withContext 0
        val cutoffMs = System.currentTimeMillis() - maxAgeDays.toLong() * 24L * 60L * 60L * 1000L
        var removed = 0
        listOf(errorsDir, receiptsDir).forEach { dir ->
            dir.listFiles().orEmpty()
                .filter { it.isFile && it.lastModified() in 1L until cutoffMs }
                .forEach { file ->
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        removed++
                    }
                }
        }
        removed
    }

    fun listSavedFiles(): List<SavedFileEntry> {
        val hasPublicAccess = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || hasLegacyExternalWritePermission()
        val shots = errorsDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".png", ignoreCase = true) && it.length() > 0L }
            .map {
                SavedFileEntry(
                    file = it,
                    displayName = it.name,
                    category = "Error Screenshot",
                    publicLocation = if (hasPublicAccess) "Pictures/VLTD_Errors/${it.name}" else "App Storage/${it.name}",
                    sizeBytes = it.length(),
                    modifiedMs = it.lastModified()
                )
            }

        val pdfs = receiptsDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".pdf", ignoreCase = true) && it.length() in 1L..MAX_PDF_BYTES }
            .map {
                SavedFileEntry(
                    file = it,
                    displayName = it.name,
                    category = "Fitment Receipt PDF",
                    publicLocation = if (hasPublicAccess) "Downloads/VLTD_Receipts/${it.name}" else "App Storage/${it.name}",
                    sizeBytes = it.length(),
                    modifiedMs = it.lastModified()
                )
            }

        return (shots + pdfs).sortedByDescending { it.modifiedMs }
    }

    internal data class ReceiptCropRect(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float
    )

    companion object {
        internal const val MAX_PDF_BYTES = 15L * 1024L * 1024L
        // Exact live PrimeFaces widget_uploddata1.cfg.maxFileSize on uploadretrofitmentletter.xhtml (~3.67 MiB)
        internal const val MAX_VAHAN_UPLOAD_BYTES = 3_848_112L
        internal const val A4_PORTRAIT_WIDTH_PT = 595
        internal const val A4_PORTRAIT_HEIGHT_PT = 842
        private const val MAX_REDIRECTS = 5
        private const val MAX_DOWNLOAD_ATTEMPTS = 3
        private const val MAX_SCREENSHOT_DIMENSION = 2048
        private const val PIXEL_COPY_TIMEOUT_MS = 3_000L
        private val REDIRECT_HTTP_CODES = setOf(301, 302, 303, 307, 308)
        private val receiptWriteLock = Any()
        private val screenshotSeq = AtomicInteger(0)

        /**
         * Maps measured CSS bounding-box coordinates (`left`, `top`, `right`, `bottom`, `vpW`, `vpH`)
         * into clamped physical WebView pixel coordinates inside `[0..webViewWidth, 0..webViewHeight]`
         * so `WebView.draw(canvas)` never clips any edge of the scaled desktop Fitment Certificate.
         */
        internal fun computeReceiptCropRect(
            webViewWidth: Int,
            webViewHeight: Int,
            density: Float,
            bounds: org.json.JSONObject?
        ): ReceiptCropRect {
            val wvW = webViewWidth.coerceAtLeast(100)
            val wvH = webViewHeight.coerceAtLeast(100)
            val safeDensity = density.coerceAtLeast(1f)

            val vpW = bounds?.optDouble("vpW", 0.0) ?: 0.0
            val vpH = bounds?.optDouble("vpH", 0.0) ?: 0.0
            val pxPerCssX = if (vpW > 50.0) (wvW.toFloat() / vpW.toFloat()) else safeDensity
            val pxPerCssY = if (vpH > 50.0) (wvH.toFloat() / vpH.toFloat()) else pxPerCssX

            val rawLeftCss = bounds?.optDouble("left", 0.0) ?: 0.0
            val rawTopCss = bounds?.optDouble("top", 0.0) ?: 0.0
            val rawRightCss = bounds?.optDouble("right", 0.0) ?: 0.0
            val rawBottomCss = bounds?.optDouble("bottom", 0.0) ?: 0.0
            val hasValidBounds = bounds != null &&
                rawRightCss - rawLeftCss >= 40.0 &&
                rawBottomCss - rawTopCss >= 40.0

            val maxLeft = (wvW - 20).coerceAtLeast(0).toFloat()
            val maxTop = (wvH - 20).coerceAtLeast(0).toFloat()
            val srcLeft = if (hasValidBounds) (rawLeftCss.toFloat() * pxPerCssX).coerceIn(0f, maxLeft) else 0f
            val srcTop = if (hasValidBounds) (rawTopCss.toFloat() * pxPerCssY).coerceIn(0f, maxTop) else 0f
            val srcRight = if (hasValidBounds) {
                (rawRightCss.toFloat() * pxPerCssX).coerceIn(srcLeft + 20f, wvW.toFloat())
            } else {
                wvW.toFloat()
            }
            val srcBottom = if (hasValidBounds) {
                (rawBottomCss.toFloat() * pxPerCssY).coerceIn(srcTop + 20f, wvH.toFloat())
            } else {
                wvH.toFloat()
            }
            return ReceiptCropRect(
                left = srcLeft,
                top = srcTop,
                width = (srcRight - srcLeft).coerceAtLeast(20f),
                height = (srcBottom - srcTop).coerceAtLeast(20f)
            )
        }

        internal fun isFileInsideDir(file: File, dir: File): Boolean = runCatching {
            val canonicalDir = dir.canonicalFile.path
            val canonicalFile = file.canonicalFile.path
            val prefix = if (canonicalDir.endsWith(File.separator)) canonicalDir else "$canonicalDir${File.separator}"
            canonicalFile.startsWith(prefix)
        }.getOrDefault(false)

        internal fun isValidReceiptFile(file: File, receiptsDir: File): Boolean {
            if (!file.exists() ||
                !file.isFile ||
                !file.name.endsWith(".pdf", ignoreCase = true) ||
                file.name.endsWith(".tmp", ignoreCase = true) ||
                file.length() !in 1L..MAX_PDF_BYTES ||
                !isFileInsideDir(file, receiptsDir)
            ) {
                return false
            }
            return runCatching {
                val head = ByteArray(37)
                val read = file.inputStream().use { it.read(head) }
                if (read < 5) false else hasPdfMagicBytes(head.copyOf(read))
            }.getOrDefault(false)
        }

        internal fun hasPdfMagicBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 5) return false
            var offset = 0
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                offset = 3
            }
            while (offset < bytes.size && offset < 32) {
                val b = bytes[offset].toInt()
                if (b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D) {
                    offset++
                } else {
                    break
                }
            }
            if (bytes.size - offset < 5) return false
            return bytes[offset] == '%'.code.toByte() &&
                bytes[offset + 1] == 'P'.code.toByte() &&
                bytes[offset + 2] == 'D'.code.toByte() &&
                bytes[offset + 3] == 'F'.code.toByte() &&
                bytes[offset + 4] == '-'.code.toByte()
        }

        internal fun buildReceiptFileName(vehicleNo: String): String {
            val safeVehicle = WhatsAppDetailsParser.sanitizeForFilename(vehicleNo)
            return "VLTD $safeVehicle.pdf"
        }

        /**
         * Extracts the normalized vehicle/chassis token from a managed receipt filename
         * (supports `VLTD <ID>.pdf`, legacy bracketed `VLTD (<ID>).pdf`, and `Fitment_Receipt_<ID>.pdf`).
         * Returns null if generic (`VEHICLE` / `RECEIPT`) or not matching known patterns.
         */
        internal fun extractVehicleFromReceiptFileName(fileName: String): String? {
            val trimmed = fileName.trim()
            val match = Regex("""^VLTD\s+([A-Z0-9]+)\.pdf$""", RegexOption.IGNORE_CASE).find(trimmed)
                ?: Regex("""^VLTD\s*\(([A-Z0-9]+)\)\.pdf$""", RegexOption.IGNORE_CASE).find(trimmed)
                ?: Regex("""^Fitment_Receipt_([A-Z0-9]+)\.pdf$""", RegexOption.IGNORE_CASE).find(trimmed)
                ?: return null
            val token = match.groupValues[1].uppercase(Locale.US)
            return if (token == "VEHICLE" || token == "RECEIPT") null else token
        }

        internal fun buildErrorScreenshotFileName(tag: String, timestampStr: String): String {
            val safeTag = WhatsAppDetailsParser.sanitizeForFilename(tag)
            val seq = screenshotSeq.incrementAndGet() and 0xFF
            return "VLTD_Error_${safeTag}_${timestampStr}_${seq}.png"
        }
    }
}
