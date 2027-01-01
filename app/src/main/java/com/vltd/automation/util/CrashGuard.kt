package com.vltd.automation.util

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, Keystore-free crash recorder and global uncaught exception guard.
 *
 * - Never touches SharedPreferences or Android Keystore during a crash (avoids recursion/deadlocks).
 * - Masks long digit sequences (IMEI, mobile, SIM numbers) before persisting crash details.
 * - Delegates fatal uncaught exceptions to the system default handler after persisting the report
 *   so Android resets corrupted process state cleanly instead of leaving a broken zombie app.
 */
object CrashGuard {

    internal const val CRASH_DIR_NAME = "crash_logs"
    internal const val CRASH_FILE_NAME = "last_crash.txt"
    internal const val MAX_CRASH_LOG_CHARS = 8_000
    internal const val MAX_SUMMARY_CHARS = 900

    private const val MARKER_FATAL = "[FATAL]"
    private const val MARKER_HANDLED = "[HANDLED]"

    private val installed = AtomicBoolean(false)
    private val handlingFatal = AtomicBoolean(false)
    private val fileLock = Any()

    // Mask standalone 10-20 digit identifiers (phone/IMEI/ICCID/account numbers)
    private val LONG_DIGITS_REGEX = Regex("(?<!\\d)\\d{10,20}(?!\\d)")

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (handlingFatal.compareAndSet(false, true)) {
                try {
                    val report = formatCrashReport(
                        source = MARKER_FATAL,
                        threadName = thread.name,
                        throwable = throwable
                    )
                    writeCrashFile(File(appCtx.filesDir, CRASH_DIR_NAME), report, overwriteHandled = true)
                } catch (_: Throwable) {
                    // Never throw inside uncaught exception handler
                } finally {
                    handlingFatal.set(false)
                }
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            }
        }
    }

    fun recordHandledThrowable(context: Context?, source: String, throwable: Throwable) {
        val ctx = context?.applicationContext ?: return
        runCatching {
            val safeSource = source.trim().ifBlank { "background" }.take(60)
            val report = formatCrashReport(
                source = "$MARKER_HANDLED $safeSource",
                threadName = Thread.currentThread().name,
                throwable = throwable
            )
            // Never overwrite a waiting fatal crash report with a subsequent handled error
            writeCrashFile(File(ctx.filesDir, CRASH_DIR_NAME), report, overwriteHandled = false)
        }
    }

    fun consumeLastCrashSummary(context: Context): String? {
        val dir = File(context.applicationContext.filesDir, CRASH_DIR_NAME)
        return consumeCrashFile(dir)
    }

    internal fun writeCrashFile(dir: File, report: String, overwriteHandled: Boolean) {
        synchronized(fileLock) {
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, CRASH_FILE_NAME)
            if (!overwriteHandled && target.isFile) {
                val existingHead = runCatching {
                    target.inputStream().use { input ->
                        val buf = ByteArray(MARKER_FATAL.length)
                        val n = input.read(buf)
                        if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                    }
                }.getOrDefault("")
                if (existingHead.startsWith(MARKER_FATAL)) return
            }
            val tmp = File(dir, "$CRASH_FILE_NAME.tmp")
            val bounded = report.take(MAX_CRASH_LOG_CHARS)
            tmp.writeText(bounded, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(bounded, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    internal fun consumeCrashFile(dir: File): String? {
        synchronized(fileLock) {
            val target = File(dir, CRASH_FILE_NAME)
            if (!target.isFile || target.length() <= 0L) return null
            val raw = runCatching { target.readText(Charsets.UTF_8) }.getOrNull().orEmpty().trim()
            runCatching { target.delete() }
            if (raw.isBlank()) return null
            val lines = raw.lines()
            val summaryLines = lines.take(10).toMutableList()
            val causedBy = lines.drop(10).firstOrNull { it.trimStart().startsWith("Caused by:") }
            if (causedBy != null) {
                summaryLines.add(causedBy.trim())
            }
            return summaryLines.joinToString("\n").take(MAX_SUMMARY_CHARS)
        }
    }

    internal fun formatSingleLineSummary(summary: String, maxChars: Int = 280): String {
        val lines = summary.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        val parts = mutableListOf<String>()
        parts.add(lines[0])
        val excLine = lines.getOrNull(1)
        if (excLine != null && excLine != lines[0]) {
            parts.add(excLine)
        }
        val causedBy = lines.drop(2).firstOrNull { it.startsWith("Caused by:") }
        if (causedBy != null) {
            parts.add(causedBy)
        }
        return parts.joinToString(" | ").take(maxChars.coerceAtLeast(40))
    }

    internal fun formatCrashReport(
        source: String,
        threadName: String,
        throwable: Throwable,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rawTrace = sw.toString()
        val header = buildString {
            append(source.trim())
            append(" | ")
            append(ts)
            append(" | thread=")
            append(threadName.ifBlank { "unknown" }.take(60))
            append('\n')
            append(throwable.javaClass.name)
            val msg = sanitizeSensitiveText(throwable.message.orEmpty().trim())
            if (msg.isNotEmpty()) {
                append(": ")
                append(msg.take(300))
            }
            append('\n')
        }
        val safeTrace = sanitizeSensitiveText(rawTrace)
        return (header + safeTrace).take(MAX_CRASH_LOG_CHARS)
    }

    internal fun sanitizeSensitiveText(raw: String): String =
        LONG_DIGITS_REGEX.replace(raw) { match ->
            val v = match.value
            if (v.length <= 4) "****" else "***${v.takeLast(4)}"
        }
}
