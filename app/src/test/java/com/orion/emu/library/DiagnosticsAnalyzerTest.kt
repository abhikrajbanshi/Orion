package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsAnalyzerTest {

    @Test
    fun `detects audio, framegen, and translator faults while ignoring plain wine fixmes`() {
        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "game-crash",
            exitCode = 139,
            appVersion = "1.0.0-beta.6 (37)",
            deviceSummary = "TestPhone",
            features = mapOf(
                "audioDriver" to "directaudio",
                "frameGen" to "LSFG Native 2x",
                "syncMode" to "ntsync",
            ),
            wineLines = listOf(
                "0024:fixme:ntdll:NtQueryInformationProcess dummy stub",
                "0024:err:winedirectaudio:AAudioStream_requestStart failed (-899)",
                "0024:err:seh:raise_exception Unhandled page fault on read access",
            ),
            pulseLines = listOf(
                "E: [pulseaudio] module-oboe-sink.c: Failed to open AAudio stream",
            ),
            logcatLines = listOf(
                "12-29 18:00:01.000 E FrameGen: lsfg shader cache build failed",
                "12-29 18:00:02.000 E AndroidRuntime: Fatal signal 11 (SIGSEGV), code 1",
            ),
        )

        val result = DiagnosticsAnalyzer.analyze(input)
        val features = result.issues.map { it.feature }

        assertTrue(features.contains("DirectAudio"))
        assertTrue(features.contains("PulseAudio"))
        assertTrue(features.contains("Frame Gen"))
        assertTrue(features.contains("Translator / CPU / Sync"))
        assertTrue(features.contains("App / Android Runtime"))
        assertFalse(result.issues.any { issue -> issue.evidence.any { it.contains("fixme:") } })
    }

    @Test
    fun `formats compact paste-ready report with scrubbed secrets and active features`() {
        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "native-crash",
            exitCode = 11,
            exitDescription = "SIGSEGV in /data/user/0/com.orion.mod/files/imagefs/libfoo.so",
            appVersion = "1.0.0-beta.6 (37)",
            features = mapOf("audioDriver" to "pulseaudio", "syncMode" to "auto"),
            logcatLines = List(200) { "12-29 18:00:00.000 E pasink: recreate-sink recover1 failed rc=-12" },
        )

        val report = DiagnosticsAnalyzer.formatReport(input, maxChars = 12_000)
        assertTrue(report.contains("### Orion Diagnostics Report"))
        assertTrue(report.contains("**audioDriver**: `pulseaudio`"))
        assertTrue(report.contains("<app>"))
        assertTrue(report.length <= 12_000)
        assertEquals(DiagnosticsAnalyzer.IssueSeverity.CRASH, DiagnosticsAnalyzer.analyze(input).issues.first().severity)
    }

    @Test
    fun `detects pulseaudio linker failure and keeps clean directaudio info noise free`() {
        val linkerFail = DiagnosticsAnalyzer.analyze(
            DiagnosticsAnalyzer.AnalysisInput(
                status = "ok",
                wineLines = listOf(
                    "CANNOT LINK EXECUTABLE \"/data/user/0/com.orion.mod/files/pulseaudio/pulseaudio\": cannot locate symbol \"backtrace\"",
                ),
            ),
        )
        assertTrue(linkerFail.issues.any { it.feature == "PulseAudio" })

        val cleanDirect = DiagnosticsAnalyzer.analyze(
            DiagnosticsAnalyzer.AnalysisInput(
                status = "ok",
                logcatLines = listOf(
                    "12-29 21:40:00.000 I DirectAudio: config: period 10 ms min 4 ms watchdog 1",
                ),
            ),
        )
        assertTrue(cleanDirect.issues.isEmpty())
    }
}
