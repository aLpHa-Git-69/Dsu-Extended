package com.dsu.extended.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsuBootLogAnalyzerTest {

    @Test
    fun detectsApexdSecondScreenCrashAndCollapsesVcuSpam() {
        val console = """
            [   45.077570][ T1256] [VCU] Invalid cmd_number 0x4404760b.
            [   45.078806][ T1256] [VCU] Invalid cmd_number 0x4404760b.
            [   45.080712][ T1256] [VCU] Invalid cmd_number 0x4404760b.
            [   45.102959][  T659] apexd: Native process 'camerahalserver' is crashing. Attempting a revert
            [   45.115048][  T659] apexd: Successfully reverted. Time to reboot device.
            [   51.599779][    T1] reboot: Restarting system with command ''
        """.trimIndent()

        val inputs = BootLogInputs(
            generatedAt = "2026-12-28 15:00:00",
            pstoreConsole = console,
        )
        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        assertEquals(DsuBootStage.SECOND_SCREEN_BOOTANIM, diagnosis.stage)
        assertTrue(diagnosis.summary.contains("camerahalserver"))
        assertTrue(diagnosis.highlights.any { it.contains("apexd:") })

        val report = DsuBootLogAnalyzer.formatReport(inputs, diagnosis)
        assertTrue(report.contains("repeated 2 more times"))
    }

    @Test
    fun detectsFirstScreenDmVerityAndFirstStageMountFailure() {
        val inputs = BootLogInputs(
            generatedAt = "2026-12-28 15:00:00",
            pstoreConsole = """
                [    2.120000] init: Failed to load offline vbmeta for /vendor
                [    2.125000] init: Failed to mount /vendor
            """.trimIndent(),
        )
        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        assertEquals(DsuBootStage.FIRST_SCREEN_EARLY_BOOT, diagnosis.stage)
    }

    @Test
    fun detectsFastbootOrRecoveryRedirect() {
        val inputs = BootLogInputs(
            generatedAt = "2026-12-28 15:00:00",
            bootReason = "reboot,fastboot",
            pstoreConsole = "[ 12.100000] reboot: Restarting system with command 'fastboot'",
        )
        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        assertEquals(DsuBootStage.FASTBOOT_OR_RECOVERY, diagnosis.stage)
        assertTrue(diagnosis.summary.contains("fastboot"))
    }

    @Test
    fun detectsBootCompletedFromPersistentStage() {
        val inputs = BootLogInputs(
            generatedAt = "2026-12-28 15:00:00",
            persistentStage = "t=5.12 stage=post-fs\nt=14.30 stage=bootanim_running\nt=38.01 stage=boot_completed\n",
        )
        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        assertEquals(DsuBootStage.BOOT_COMPLETED, diagnosis.stage)
    }

    @Test
    fun detectsFatalTombstoneOnSecondScreen() {
        val inputs = BootLogInputs(
            generatedAt = "2026-12-28 15:00:00",
            persistentStage = "t=6.00 stage=post-fs\n",
            persistentTombstones = """
                Fatal signal 6 (SIGABRT), code -1 in tid 1122 (Binder:1122_1) >>> /system/bin/surfaceflinger <<<
                Abort message: 'Failed to connect to HWC'
            """.trimIndent(),
        )
        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        assertEquals(DsuBootStage.SECOND_SCREEN_BOOTANIM, diagnosis.stage)
        assertTrue(diagnosis.summary.contains("surfaceflinger"))
        assertTrue(diagnosis.summary.contains("Failed to connect to HWC"))
    }
}
