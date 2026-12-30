package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory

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

    @Test
    fun `writeLogsZip bundles all files created in orion logs and session diagnostics`() {
        val root = createTempDirectory("diag_zip_test").toFile()
        try {
            val orionLogs = File(root, "orion_logs").apply { mkdirs() }
            File(orionLogs, "re2_2026-12-29.txt").writeText("wine log line\n")
            File(orionLogs, "dxvk_2026.log").writeText("dxvk line\n")
            File(orionLogs, "nested/vkd3d.log").apply { parentFile?.mkdirs(); writeText("vkd3d err\n") }

            val sessions = File(root, "sessions").apply { mkdirs() }
            val sDir = File(sessions, "20261229_214104_abc123").apply { mkdirs() }
            File(sDir, "meta.json").writeText(
                """{"id":"20261229_214104_abc123","game":"Resident Evil 2","container":"C1","status":"ok","startedAt":1700000000000,"features":{"audioDriver":"directaudio"}}""",
            )
            File(sDir, "wine.txt").writeText("0024:err:module failed\n")

            val outZip = File(root, "exports/orion_logs.zip")
            val res = DiagnosticsStore.writeLogsZip(sessions, orionLogs, outZip)
            assertEquals(3, res.logFiles)
            assertEquals(1, res.sessionCount)
            assertTrue(outZip.isFile)

            ZipFile(outZip).use { zf ->
                val names = zf.entries().asSequence().map { it.name }.toSet()
                assertTrue("orion_logs/re2_2026-12-29.txt" in names)
                assertTrue("orion_logs/dxvk_2026.log" in names)
                assertTrue("orion_logs/nested/vkd3d.log" in names)
                assertTrue("diagnostics/20261229_214104_abc123/report.md" in names)
                assertTrue("diagnostics/20261229_214104_abc123/wine.txt" in names)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ignores healthy directaudio xruns=0 heartbeat and benign wine errors while flagging non-zero xruns`() {
        val clean = DiagnosticsAnalyzer.analyze(
            DiagnosticsAnalyzer.AnalysisInput(
                status = "ok",
                exitCode = 137,
                wineLines = listOf(
                    "wine: failed to start L\"C:\\\\windows\\\\sysarm32\\\\rundll32.exe\": c0000135",
                    "err:   readMonitorEdidFromKey: Failed to get EDID reg key size",
                    "err:   DXGI: Failed to parse display metadata + colorimetry info, using blank.",
                    "0024:err:module:import_dll Loading library foo.dll failed",
                ),
                logcatLines = listOf(
                    "12-30 00:11:37.633 18050 18145 I DirectAudio: hb: cb=23000 voices=1 buf=768 cap=4800 xruns=0",
                    "12-30 00:11:42.966 18050 18145 I DirectAudio: hb: cb=24000 voices=1 buf=768 cap=4800 xruns=0",
                ),
            ),
        )
        assertTrue(clean.issues.isEmpty())
        assertEquals("No errors detected", clean.headline)

        val underrun = DiagnosticsAnalyzer.analyze(
            DiagnosticsAnalyzer.AnalysisInput(
                status = "ok",
                logcatLines = listOf(
                    "12-30 00:11:42.966 18050 18145 I DirectAudio: hb: cb=24000 voices=1 buf=768 cap=4800 xruns=4",
                ),
            ),
        )
        assertEquals(1, underrun.issues.size)
        assertEquals("DirectAudio", underrun.issues.first().feature)
    }
}
