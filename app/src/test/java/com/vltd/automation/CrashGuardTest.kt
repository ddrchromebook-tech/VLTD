package com.vltd.automation

import com.vltd.automation.util.CrashGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CrashGuardTest {

    @Test
    fun sanitizeSensitiveTextMasksLongDigitIdentifiers() {
        val raw = "Failed for IMEI 867459041234567 and mobile 9876543210 on port 9031"
        val sanitized = CrashGuard.sanitizeSensitiveText(raw)
        assertFalse(sanitized.contains("867459041234567"))
        assertFalse(sanitized.contains("9876543210"))
        assertTrue(sanitized.contains("***4567"))
        assertTrue(sanitized.contains("***3210"))
        assertTrue("Short numbers like ports must remain readable", sanitized.contains("9031"))
    }

    @Test
    fun formatCrashReportIncludesMetadataAndMasksMessage() {
        val ex = IllegalStateException("Bad state for 123456789012345")
        val report = CrashGuard.formatCrashReport(
            source = "[FATAL]",
            threadName = "main",
            throwable = ex,
            timestampMs = 1_700_000_000_000L
        )
        assertTrue(report.startsWith("[FATAL] | "))
        assertTrue(report.contains("thread=main"))
        assertTrue(report.contains("java.lang.IllegalStateException"))
        assertFalse(report.contains("123456789012345"))
        assertTrue(report.contains("***2345"))
        assertTrue(report.length <= CrashGuard.MAX_CRASH_LOG_CHARS)
    }

    @Test
    fun persistAndConsumeLifecycleDeletesReportAndProtectsFatalFromOverwrite() {
        val tempDir: File = Files.createTempDirectory("vltd_crash_guard_test").toFile()
        try {
            assertNull(CrashGuard.consumeCrashFile(tempDir))

            val fatal = CrashGuard.formatCrashReport(
                source = "[FATAL]",
                threadName = "main",
                throwable = RuntimeException("Fatal boom")
            )
            CrashGuard.writeCrashFile(tempDir, fatal, overwriteHandled = true)

            val handled = CrashGuard.formatCrashReport(
                source = "[HANDLED] bg",
                threadName = "worker",
                throwable = IllegalArgumentException("Minor issue")
            )
            CrashGuard.writeCrashFile(tempDir, handled, overwriteHandled = false)

            val summary = CrashGuard.consumeCrashFile(tempDir)
            assertNotNull(summary)
            assertTrue("Fatal crash must not be overwritten by handled error", summary!!.startsWith("[FATAL]"))
            assertTrue(summary.contains("Fatal boom"))

            assertNull("Second consume must return null so alert never loops", CrashGuard.consumeCrashFile(tempDir))
            assertEquals(false, File(tempDir, CrashGuard.CRASH_FILE_NAME).exists())

            CrashGuard.writeCrashFile(tempDir, handled, overwriteHandled = false)
            val handledSummary = CrashGuard.consumeCrashFile(tempDir)
            assertNotNull(handledSummary)
            assertTrue(handledSummary!!.startsWith("[HANDLED] bg"))

            // Verify first "Caused by:" line beyond line 10 is preserved in summary
            val deepTrace = buildString {
                append("[FATAL] | 2027-01-01 17:07:41 | thread=main\n")
                append("android.view.InflateException: Binary XML file line #61\n")
                repeat(12) { append("    at frame$it(Test.kt:$it)\n") }
                append("Caused by: java.lang.IllegalStateException: Bad attr\n")
            }
            CrashGuard.writeCrashFile(tempDir, deepTrace, overwriteHandled = true)
            val deepSummary = CrashGuard.consumeCrashFile(tempDir)
            assertNotNull(deepSummary)
            assertTrue("Expected Caused by line in summary", deepSummary!!.contains("Caused by: java.lang.IllegalStateException"))

            val oneLine = CrashGuard.formatSingleLineSummary(deepSummary)
            assertFalse("Single-line summary must not contain newlines", oneLine.contains("\n"))
            assertTrue(oneLine.contains("2027-01-01 17:07:41"))
            assertTrue(oneLine.contains("InflateException"))
            assertTrue(oneLine.contains("Caused by: java.lang.IllegalStateException"))
            assertTrue(oneLine.length <= 280)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
