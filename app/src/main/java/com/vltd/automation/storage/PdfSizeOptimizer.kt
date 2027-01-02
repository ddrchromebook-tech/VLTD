package com.vltd.automation.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Ensures single-page Fitment Receipt PDFs stay strictly under 80 KB (80,000 bytes) while keeping
 * exact A4 Portrait dimensions (595 x 842 pt) and crisp, scannable text + QR code.
 */
object PdfSizeOptimizer {

    internal const val TARGET_MAX_BYTES = 80_000
    internal const val A4_WIDTH_PT = 595
    internal const val A4_HEIGHT_PT = 842

    private val JPEG_QUALITIES = intArrayOf(82, 72, 62, 52, 44, 36, 28, 22)
    private val SCALE_FACTORS = floatArrayOf(1.0f, 0.85f, 0.72f, 0.60f, 0.50f)

    /**
     * Compresses a single-page PDF byte array to <= [targetBytes] when possible.
     * Leaves PDFs already <= [targetBytes] untouched. For multi-page PDFs (or on any error),
     * returns the original bytes so pages are never silently lost.
     */
    fun compressSinglePagePdfUnderLimit(
        context: Context,
        pdfBytes: ByteArray,
        targetBytes: Int = TARGET_MAX_BYTES
    ): ByteArray {
        if (pdfBytes.size <= targetBytes || pdfBytes.isEmpty()) return pdfBytes

        val tempFile = runCatching {
            File.createTempFile("pdf_opt_", ".pdf", context.cacheDir)
        }.getOrNull() ?: return pdfBytes

        return try {
            tempFile.writeBytes(pdfBytes)
            val pfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount != 1) return pdfBytes
                    renderer.openPage(0).use { page ->
                        val renderW = 1190
                        val renderH = ((renderW.toDouble() * page.height) / page.width.coerceAtLeast(1))
                            .toInt()
                            .coerceIn(400, 1684)
                        val rendered = try {
                            Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
                        } catch (_: OutOfMemoryError) {
                            return pdfBytes
                        }
                        try {
                            rendered.eraseColor(Color.WHITE)
                            page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            val optimized = compressBitmapToA4PdfUnderLimit(rendered, targetBytes)
                            if (optimized != null && optimized.size < pdfBytes.size) optimized else pdfBytes
                        } finally {
                            if (!rendered.isRecycled) rendered.recycle()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            pdfBytes
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Converts a rendered receipt [Bitmap] into a single-page A4 Portrait (595 x 842 pt) PDF
     * using JPEG (/DCTDecode) compression, stepping down quality and scale until <= [targetBytes].
     */
    fun compressBitmapToA4PdfUnderLimit(
        source: Bitmap,
        targetBytes: Int = TARGET_MAX_BYTES
    ): ByteArray? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null

        val grayscale = toCrispGrayscaleBitmap(source) ?: source
        val ownsGray = grayscale !== source
        var smallestCandidate: ByteArray? = null

        try {
            for (scale in SCALE_FACTORS) {
                val targetW = (grayscale.width * scale).toInt().coerceAtLeast(520).coerceAtMost(grayscale.width)
                val targetH = ((targetW.toDouble() * grayscale.height) / grayscale.width.coerceAtLeast(1))
                    .toInt()
                    .coerceAtLeast(1)

                val working = if (targetW == grayscale.width && targetH == grayscale.height) {
                    grayscale
                } else {
                    try {
                        Bitmap.createScaledBitmap(grayscale, targetW, targetH, true)
                    } catch (_: OutOfMemoryError) {
                        continue
                    }
                }
                val ownsWorking = working !== grayscale

                try {
                    // Binary search over JPEG_QUALITIES (descending quality) to find the highest
                    // crispness <= targetBytes in at most 4 encodes instead of 8 linear tries.
                    var bestAtScale: ByteArray? = null
                    val bestIdx = findBestQualityIndex(JPEG_QUALITIES.size) { idx ->
                        val jpeg = ByteArrayOutputStream().use { baos ->
                            val ok = working.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITIES[idx], baos)
                            if (!ok) return@use null
                            baos.toByteArray()
                        } ?: return@findBestQualityIndex false

                        val pdf = wrapJpegInSinglePageA4Pdf(
                            jpegBytes = jpeg,
                            imgWidth = working.width,
                            imgHeight = working.height,
                            pageWidthPt = A4_WIDTH_PT,
                            pageHeightPt = A4_HEIGHT_PT
                        )
                        if (smallestCandidate == null || pdf.size < smallestCandidate!!.size) {
                            smallestCandidate = pdf
                        }
                        val fits = pdf.size <= targetBytes
                        if (fits) {
                            bestAtScale = pdf
                        }
                        fits
                    }
                    if (bestIdx >= 0 && bestAtScale != null) {
                        return bestAtScale
                    }
                } finally {
                    if (ownsWorking && !working.isRecycled) working.recycle()
                }
            }
            return smallestCandidate
        } finally {
            if (ownsGray && !grayscale.isRecycled) grayscale.recycle()
        }
    }

    /**
     * Binary-searches a descending-quality schedule (index 0 = highest quality/largest,
     * count-1 = lowest quality/smallest) for the lowest index (highest quality) where [fitsLimit]
     * returns true. Probes the smallest quality first so hopeless scales abort in 1 probe.
     */
    internal inline fun findBestQualityIndex(count: Int, fitsLimit: (Int) -> Boolean): Int {
        if (count <= 0) return -1
        if (!fitsLimit(count - 1)) return -1
        var lo = 0
        var hi = count - 1
        var best = count - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (mid == count - 1) {
                // Already probed count - 1 above and confirmed it fits
                best = minOf(best, mid)
                hi = mid - 1
            } else if (fitsLimit(mid)) {
                best = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return best
    }

    private fun toCrispGrayscaleBitmap(source: Bitmap): Bitmap? {
        return try {
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            val cm = ColorMatrix().apply { setSaturation(0f) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(cm)
            }
            canvas.drawBitmap(source, 0f, 0f, paint)
            out
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Pure-Kotlin single-page %PDF-1.4 writer embedding a raw JPEG stream with /DCTDecode
     * inside an exact A4 Portrait (595 x 842 pt) page, preserving aspect ratio and top-aligned.
     */
    internal fun wrapJpegInSinglePageA4Pdf(
        jpegBytes: ByteArray,
        imgWidth: Int,
        imgHeight: Int,
        pageWidthPt: Int = A4_WIDTH_PT,
        pageHeightPt: Int = A4_HEIGHT_PT
    ): ByteArray {
        require(jpegBytes.isNotEmpty()) { "JPEG stream must not be empty" }
        val safeW = imgWidth.coerceAtLeast(1)
        val safeH = imgHeight.coerceAtLeast(1)

        // Preserve aspect ratio, top-aligned on A4 Portrait page
        val scale = minOf(pageWidthPt.toFloat() / safeW.toFloat(), pageHeightPt.toFloat() / safeH.toFloat())
        val drawW = safeW * scale
        val drawH = safeH * scale
        val offsetX = (pageWidthPt - drawW) / 2f
        val offsetY = pageHeightPt - drawH // PDF origin (0,0) is bottom-left

        val contentStream = String.format(
            Locale.US,
            "q\n%.2f 0 0 %.2f %.2f %.2f cm\n/Im0 Do\nQ\n",
            drawW,
            drawH,
            offsetX,
            offsetY
        ).toByteArray(Charsets.US_ASCII)

        val out = ByteArrayOutputStream(jpegBytes.size + 1024)
        val offsets = IntArray(6) // 1-indexed objects 1..5

        fun writeAscii(s: String) {
            out.write(s.toByteArray(Charsets.US_ASCII))
        }

        writeAscii("%PDF-1.4\n")
        // ISO 32000-1 binary comment bytes (>= 128) written raw so US_ASCII never turns them into '?'
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

        offsets[1] = out.size()
        writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        offsets[2] = out.size()
        writeAscii("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")

        offsets[3] = out.size()
        writeAscii(
            "3 0 obj\n" +
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pageWidthPt $pageHeightPt] " +
                "/Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\n" +
                "endobj\n"
        )

        offsets[4] = out.size()
        writeAscii(
            "4 0 obj\n" +
                "<< /Type /XObject /Subtype /Image /Width $safeW /Height $safeH " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpegBytes.size} >>\n" +
                "stream\n"
        )
        out.write(jpegBytes)
        writeAscii("\nendstream\nendobj\n")

        offsets[5] = out.size()
        writeAscii("5 0 obj\n<< /Length ${contentStream.size} >>\nstream\n")
        out.write(contentStream)
        writeAscii("endstream\nendobj\n")

        val xrefOffset = out.size()
        writeAscii("xref\n0 6\n")
        writeAscii("0000000000 65535 f \n")
        for (i in 1..5) {
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeAscii("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
        return out.toByteArray()
    }
}
