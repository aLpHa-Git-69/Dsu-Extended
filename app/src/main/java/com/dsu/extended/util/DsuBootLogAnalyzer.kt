package com.dsu.extended.util

import java.util.Locale

enum class DsuBootStage(val label: String) {
    BOOT_COMPLETED("Boot completed"),
    SECOND_SCREEN_BOOTANIM("Second screen (boot animation / userspace)"),
    FIRST_SCREEN_EARLY_BOOT("First screen (early kernel / first_stage_mount)"),
    FASTBOOT_OR_RECOVERY("Redirected to fastboot / recovery"),
    UNKNOWN("Unknown / incomplete"),
}

data class BootLogInputs(
    val generatedAt: String,
    val bootReason: String = "",
    val lastBootReason: String = "",
    val dsuMetadata: String = "",
    val persistentMeta: String = "",
    val persistentStage: String = "",
    val persistentLogcat: String = "",
    val persistentDmesg: String = "",
    val persistentTombstones: String = "",
    val pstoreConsole: String = "",
    val pstoreDmesg: String = "",
    val pstorePmsg: String = "",
    val lastKmsg: String = "",
)

data class BootDiagnosis(
    val stage: DsuBootStage,
    val summary: String,
    val highlights: List<String>,
)

/**
 * Analyzes raw post-reboot logs (pstore/ramoops, last_kmsg, bootreason, and
 * persistent /metadata/gsi/dsu_boot_logs) to determine where a DSU boot got
 * stuck or crashed, and formats a readable diagnostic report.
 */
object DsuBootLogAnalyzer {

    private val apexdRevertRegex = Regex("""apexd:.*Native process '([^']+)' is crashing""", RegexOption.IGNORE_CASE)
    private val serviceCrashRegex = Regex("""init:.*(?:Service|service) '([^']+)' .*?(?:exited with status|killed by signal|restarting)""", RegexOption.IGNORE_CASE)
    private val rebootCmdRegex = Regex("""reboot:\s*Restarting system with command '([^']*)'""", RegexOption.IGNORE_CASE)
    private val fatalProcRegex = Regex("""Fatal signal \d+.*?>>> ([^<]+) <<<""", RegexOption.IGNORE_CASE)
    private val abortMsgRegex = Regex("""Abort message:\s*'([^']+)'""", RegexOption.IGNORE_CASE)

    private val highlightPatterns = listOf(
        "apexd:",
        "kernel panic",
        "unable to handle kernel",
        "internal error:",
        "watchdog",
        "dm-verity",
        "dm_verity",
        "avb",
        "vbmeta",
        "first_stage_mount",
        "transformfstabfordsu",
        "failed to mount",
        "dsu partition layout could not be instantiated",
        "canbootintogsi",
        "cannot link executable",
        "fatal signal",
        "fatal exception",
        "abort message:",
        "system_server",
        "surfaceflinger",
        "zygote",
        "rescueparty",
        "reboot: restarting system",
        "avc: denied",
        "vintf",
        "critical service",
        "updatable_crashing",
    )

    fun analyze(inputs: BootLogInputs): BootDiagnosis {
        val combinedKernel = buildString {
            appendLine(inputs.pstoreConsole)
            appendLine(inputs.pstoreDmesg)
            appendLine(inputs.lastKmsg)
            appendLine(inputs.persistentDmesg)
        }
        val combinedAll = buildString {
            appendLine(combinedKernel)
            appendLine(inputs.persistentStage)
            appendLine(inputs.persistentLogcat)
            appendLine(inputs.persistentTombstones)
            appendLine(inputs.pstorePmsg)
        }
        val lowerAll = combinedAll.lowercase(Locale.ROOT)
        val lowerReason = "${inputs.bootReason} ${inputs.lastBootReason}".lowercase(Locale.ROOT)

        val highlights = extractHighlights(combinedAll)

        // 1. Check if boot completed cleanly.
        if (inputs.persistentStage.contains("stage=boot_completed", ignoreCase = true) ||
            lowerAll.contains("sys.boot_completed=1")
        ) {
            return BootDiagnosis(
                stage = DsuBootStage.BOOT_COMPLETED,
                summary = "DSU reached boot_completed cleanly.",
                highlights = highlights,
            )
        }

        // 2. Check explicit fastboot / recovery redirect.
        val rebootCmd = rebootCmdRegex.find(combinedKernel)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        if (rebootCmd in setOf("bootloader", "fastboot", "recovery", "rescue") ||
            lowerReason.contains("bootloader") ||
            lowerReason.contains("fastboot") ||
            lowerReason.contains("recovery") ||
            lowerAll.contains("rescueparty")
        ) {
            val target = rebootCmd.ifBlank {
                when {
                    lowerReason.contains("fastboot") || lowerReason.contains("bootloader") -> "fastboot/bootloader"
                    else -> "recovery"
                }
            }
            return BootDiagnosis(
                stage = DsuBootStage.FASTBOOT_OR_RECOVERY,
                summary = "Device rebooted into $target during DSU boot.",
                highlights = highlights,
            )
        }

        // 3. Check apexd native-process crash revert (classic 2nd-screen reboot).
        apexdRevertRegex.find(combinedAll)?.let { match ->
            val proc = match.groupValues[1]
            return BootDiagnosis(
                stage = DsuBootStage.SECOND_SCREEN_BOOTANIM,
                summary = "Crashed on 2nd screen: native process '$proc' crash-looped and apexd triggered a reboot.",
                highlights = highlights,
            )
        }

        // 4. Check early kernel panic / first-stage mount / AVB / dm-verity failures (1st screen).
        when {
            lowerAll.contains("kernel panic") || lowerAll.contains("unable to handle kernel") -> {
                return BootDiagnosis(
                    stage = DsuBootStage.FIRST_SCREEN_EARLY_BOOT,
                    summary = "Kernel panic detected during DSU boot.",
                    highlights = highlights,
                )
            }

            lowerAll.contains("dsu partition layout could not be instantiated") ||
                lowerAll.contains("failed to mount /system") ||
                lowerAll.contains("failed to mount /vendor") ||
                lowerAll.contains("first_stage_mount") && lowerAll.contains("fail") -> {
                return BootDiagnosis(
                    stage = DsuBootStage.FIRST_SCREEN_EARLY_BOOT,
                    summary = "Failed on 1st screen: first_stage_mount could not map or mount DSU partitions.",
                    highlights = highlights,
                )
            }

            lowerAll.contains("dm-verity") && (lowerAll.contains("corrupt") || lowerAll.contains("fail") || lowerAll.contains("error")) ||
                lowerAll.contains("failed to load offline vbmeta") ||
                lowerAll.contains("avb") && lowerAll.contains("verification failed") -> {
                return BootDiagnosis(
                    stage = DsuBootStage.FIRST_SCREEN_EARLY_BOOT,
                    summary = "Failed on 1st screen: AVB / dm-verity rejected a DSU partition (disable vbmeta verity/verification).",
                    highlights = highlights,
                )
            }
        }

        // 5. Check userspace / boot animation crashes (2nd screen).
        val fatalProc = fatalProcRegex.find(combinedAll)?.groupValues?.getOrNull(1)?.trim()
        val abortMsg = abortMsgRegex.find(combinedAll)?.groupValues?.getOrNull(1)?.trim()
        val reachedUserspace =
            inputs.persistentStage.isNotBlank() ||
                inputs.persistentLogcat.isNotBlank() ||
                lowerAll.contains("bootanim") ||
                lowerAll.contains("surfaceflinger") ||
                lowerAll.contains("zygote") ||
                lowerAll.contains("system_server") ||
                lowerAll.contains("apexd")

        if (fatalProc != null) {
            val detail = if (!abortMsg.isNullOrBlank()) " ($abortMsg)" else ""
            return BootDiagnosis(
                stage = DsuBootStage.SECOND_SCREEN_BOOTANIM,
                summary = "Crashed on 2nd screen: process '$fatalProc' died$detail.",
                highlights = highlights,
            )
        }

        if (lowerAll.contains("fatal exception") || lowerAll.contains("cannot link executable")) {
            return BootDiagnosis(
                stage = DsuBootStage.SECOND_SCREEN_BOOTANIM,
                summary = "Crashed on 2nd screen: framework or native linker failure detected in logs.",
                highlights = highlights,
            )
        }

        serviceCrashRegex.find(combinedAll)?.let { match ->
            val svc = match.groupValues[1]
            return BootDiagnosis(
                stage = DsuBootStage.SECOND_SCREEN_BOOTANIM,
                summary = "Stuck/crashed on 2nd screen: init service '$svc' repeatedly exited.",
                highlights = highlights,
            )
        }

        if (reachedUserspace) {
            return BootDiagnosis(
                stage = DsuBootStage.SECOND_SCREEN_BOOTANIM,
                summary = "Reached userspace / boot animation before rebooting; inspect logcat, tombstones, and pstore below.",
                highlights = highlights,
            )
        }

        if (combinedKernel.isNotBlank()) {
            return BootDiagnosis(
                stage = DsuBootStage.FIRST_SCREEN_EARLY_BOOT,
                summary = "Kernel logs captured without reaching userspace; check raw pstore / last_kmsg below.",
                highlights = highlights,
            )
        }

        return BootDiagnosis(
            stage = DsuBootStage.UNKNOWN,
            summary = "No pstore, last_kmsg, or persistent DSU boot logs were found from the previous boot.",
            highlights = highlights,
        )
    }

    fun formatReport(inputs: BootLogInputs, diagnosis: BootDiagnosis = analyze(inputs)): String {
        val sb = StringBuilder()
        sb.appendLine("DSU Extended — Persistent DSU Boot Crash & Diagnostic Report")
        sb.appendLine("generated_at=${inputs.generatedAt}")
        sb.appendLine()
        sb.appendLine("=== Diagnosis Summary ===")
        sb.appendLine("stage=${diagnosis.stage.label}")
        sb.appendLine("summary=${diagnosis.summary}")
        if (inputs.bootReason.isNotBlank()) sb.appendLine("ro.boot.bootreason=${inputs.bootReason}")
        if (inputs.lastBootReason.isNotBlank()) sb.appendLine("sys.boot.reason.last=${inputs.lastBootReason}")
        if (diagnosis.highlights.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("--- Key Crash / Boot Lines ---")
            diagnosis.highlights.forEach { sb.appendLine(it) }
        }

        if (inputs.dsuMetadata.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== DSU Metadata (/metadata/gsi/dsu) ===")
            sb.appendLine(inputs.dsuMetadata.trim())
        }

        if (inputs.persistentMeta.isNotBlank() || inputs.persistentStage.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== In-DSU Boot Milestones (/metadata/gsi/dsu_boot_logs) ===")
            if (inputs.persistentMeta.isNotBlank()) sb.appendLine(inputs.persistentMeta.trim())
            if (inputs.persistentStage.isNotBlank()) sb.appendLine(inputs.persistentStage.trim())
        }

        if (inputs.persistentTombstones.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== In-DSU Tombstones ===")
            sb.appendLine(inputs.persistentTombstones.trim())
        }

        if (inputs.persistentLogcat.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== In-DSU Persistent Logcat ===")
            sb.appendLine(collapseRepeatedLines(inputs.persistentLogcat))
        }

        if (inputs.persistentDmesg.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== In-DSU Persistent dmesg ===")
            sb.appendLine(collapseRepeatedLines(inputs.persistentDmesg))
        }

        if (inputs.pstoreConsole.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== Raw /sys/fs/pstore console-ramoops ===")
            sb.appendLine(collapseRepeatedLines(inputs.pstoreConsole))
        }

        if (inputs.pstoreDmesg.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== Raw /sys/fs/pstore dmesg-ramoops ===")
            sb.appendLine(collapseRepeatedLines(inputs.pstoreDmesg))
        }

        if (inputs.pstorePmsg.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== Raw /sys/fs/pstore pmsg-ramoops ===")
            sb.appendLine(inputs.pstorePmsg.trim())
        }

        if (inputs.lastKmsg.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("=== Raw /proc/last_kmsg ===")
            sb.appendLine(collapseRepeatedLines(inputs.lastKmsg))
        }

        return sb.toString()
    }

    internal fun extractHighlights(text: String): List<String> {
        val result = mutableListOf<String>()
        val seenNormalized = HashSet<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase(Locale.ROOT)
            if (highlightPatterns.any { lower.contains(it) }) {
                val key = stripTimestamps(lower)
                if (seenNormalized.add(key)) {
                    result += line
                    if (result.size >= MAX_HIGHLIGHTS) break
                }
            }
        }
        return result
    }

    /**
     * Collapses noisy consecutive identical kernel/driver spam lines (ignoring
     * leading kernel timestamps like `[ 45.077570][ T1256]`) so real crashes
     * stay readable without losing any unique lines.
     */
    internal fun collapseRepeatedLines(text: String): String {
        if (text.isBlank()) return ""
        val out = StringBuilder()
        var prevKey: String? = null
        var prevLine: String? = null
        var repeatCount = 0

        fun flush() {
            val line = prevLine ?: return
            out.appendLine(line)
            if (repeatCount > 1) {
                out.appendLine("  ... (repeated ${repeatCount - 1} more times)")
            }
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trimEnd()
            val key = stripTimestamps(line)
            if (key.isNotEmpty() && key == prevKey) {
                repeatCount++
            } else {
                flush()
                prevKey = key
                prevLine = line
                repeatCount = 1
            }
        }
        flush()
        return out.toString().trimEnd()
    }

    private fun stripTimestamps(line: String): String {
        return line
            .replace(KERNEL_TS_REGEX, "")
            .replace(LOGCAT_TS_REGEX, "")
            .trim()
    }

    private val KERNEL_TS_REGEX = Regex("""^(?:\[\s*[0-9.]+\])+(?:\[\s*[A-Za-z0-9_]+\])?\s*""")
    private val LOGCAT_TS_REGEX = Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+\d+\s+\d+\s+""")
    private const val MAX_HIGHLIGHTS = 80
}
