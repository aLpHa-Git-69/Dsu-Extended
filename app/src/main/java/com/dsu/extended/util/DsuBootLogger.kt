package com.dsu.extended.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.dsu.extended.IPrivilegedService
import com.dsu.extended.MainActivity
import com.dsu.extended.R
import com.topjohnwu.superuser.Shell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Manages persistent cross-boot DSU logging via `/metadata/gsi/dsu_boot_logs`
 * (which is unencrypted, mounted during first_stage_mount, and shared between
 * the DSU guest and the host OS) plus full raw `/sys/fs/pstore` & `/proc/last_kmsg`
 * collection on return to the host OS.
 */
object DsuBootLogger {

    private const val TAG = "DsuBootLogger"
    const val LOG_DIR = "/metadata/gsi/dsu_boot_logs"
    const val PENDING_MARKER = "$LOG_DIR/pending"
    private const val CHANNEL_ID = "dsu_boot_logs"
    private const val NOTIFICATION_ID = 4201

    /**
     * Called right before rebooting into DSU (Root mode).
     * 1. Prepares `/metadata/gsi/dsu_boot_logs` and writes the `pending` marker
     *    so the host OS automatically captures pstore + persistent logs upon return.
     * 2. If [enableInDsuRecorder] is true and a writable ext4 DSU backing image
     *    (without AVB footer or shared_blocks) exists, installs a lightweight
     *    oneshot early-boot logger inside that DSU image so live logcat, dmesg,
     *    boot milestones, and tombstones are persisted to `/metadata` even if
     *    the guest hangs on the boot animation or reboots to fastboot/recovery.
     */
    fun prepareBeforeDsuReboot(
        service: IPrivilegedService? = null,
        enableInDsuRecorder: Boolean = true,
    ): Boolean {
        val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        if (!isRoot && service == null) return false

        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val setupResult = Shell.cmd(
            "mkdir -p $LOG_DIR && chmod 0775 $LOG_DIR",
            "rm -f $LOG_DIR/stage.txt $LOG_DIR/logcat.log $LOG_DIR/dmesg.log $LOG_DIR/tombstones.log $LOG_DIR/meta.txt",
            "printf 'armed_at=%s\\n' '$now' > $PENDING_MARKER",
            "printf 'armed_at=%s\\ninjector_requested=%s\\n' '$now' '$enableInDsuRecorder' > $LOG_DIR/meta.txt",
            "ls -1 /data/gsi/dsu/dsu/ 2>/dev/null | sed 's/^/backing=/' >> $LOG_DIR/meta.txt || true",
            "sync",
        ).exec()

        if (!setupResult.isSuccess) {
            AppLogger.w(TAG, "Failed to prepare $LOG_DIR")
            return false
        }

        if (enableInDsuRecorder) {
            val status = runCatching { service?.injectDsuBootLogger() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: injectRecorderIntoWritableDsuImage()
            Shell.cmd("printf 'injector_status=%s\\n' '${status.replace("'", "")}' >> $LOG_DIR/meta.txt && sync").exec()
            AppLogger.i(TAG, "In-DSU boot logger injection result", "status" to status)
        }
        return true
    }

    /**
     * Checks if a DSU boot capture is pending after returning to the host OS.
     * Safe to call from both `BOOT_COMPLETED` and `MainActivity.onCreate()`.
     */
    @Synchronized
    fun collectIfPending(context: Context): StoredLogEntry? {
        if (DevicePropUtils.isGsiRunning()) {
            return null
        }
        val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        if (!isRoot) return null

        val hasPending = Shell.cmd("[ -f $PENDING_MARKER ]").exec().isSuccess
        if (!hasPending) return null

        val result = captureBootLogsNow(context, clearPending = true)
        val entry = result.getOrNull() ?: return null
        val diagnosisSummary = LogsStore.readLog(entry.filePath)
            .lineSequence()
            .firstOrNull { it.startsWith("summary=") }
            ?.removePrefix("summary=")
            .orEmpty()
        postCapturedNotification(context, entry.title, diagnosisSummary)
        return entry
    }

    /**
     * Captures full raw pstore, last_kmsg, bootreason, DSU metadata, and any
     * persistent files under `/metadata/gsi/dsu_boot_logs/` right now, runs the
     * crash/stage analyzer, and stores the report under [StoredLogType.BOOT].
     */
    fun captureBootLogsNow(
        context: Context,
        clearPending: Boolean = false,
    ): Result<StoredLogEntry> = runCatching {
        val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        val inputs = BootLogInputs(
            generatedAt = now,
            bootReason = runCmd("getprop ro.boot.bootreason").trim(),
            lastBootReason = runCmd("getprop sys.boot.reason.last").trim(),
            dsuMetadata = if (isRoot) readDsuMetadata() else "Root unavailable; skipped /metadata/gsi/dsu.",
            persistentMeta = if (isRoot) readFileLimited("$LOG_DIR/meta.txt", 32_768) else "",
            persistentStage = if (isRoot) readFileLimited("$LOG_DIR/stage.txt", 32_768) else "",
            persistentLogcat = if (isRoot) readFileLimited("$LOG_DIR/logcat.log", 2_621_440) else "",
            persistentDmesg = if (isRoot) readFileLimited("$LOG_DIR/dmesg.log", 1_048_576) else "",
            persistentTombstones = if (isRoot) readFileLimited("$LOG_DIR/tombstones.log", 524_288) else "",
            pstoreConsole = if (isRoot) readPstoreFiles("console-ramoops*") else "",
            pstoreDmesg = if (isRoot) readPstoreFiles("dmesg-ramoops*") else "",
            pstorePmsg = if (isRoot) readPstorePrintable("pmsg-ramoops*") else "",
            lastKmsg = if (isRoot) readFileLimited("/proc/last_kmsg", 524_288) else "",
        )

        val diagnosis = DsuBootLogAnalyzer.analyze(inputs)
        val report = DsuBootLogAnalyzer.formatReport(inputs, diagnosis)

        val title = when (diagnosis.stage) {
            DsuBootStage.BOOT_COMPLETED -> context.getString(R.string.boot_log_title_completed)
            DsuBootStage.SECOND_SCREEN_BOOTANIM -> context.getString(R.string.boot_log_title_second_screen)
            DsuBootStage.FIRST_SCREEN_EARLY_BOOT -> context.getString(R.string.boot_log_title_first_screen)
            DsuBootStage.FASTBOOT_OR_RECOVERY -> context.getString(R.string.boot_log_title_fastboot_recovery)
            DsuBootStage.UNKNOWN -> context.getString(R.string.boot_log_title_generic)
        }

        val entry = LogsStore.writeLog(
            context = context,
            type = StoredLogType.BOOT,
            title = title,
            content = report,
        )

        if (isRoot && clearPending) {
            Shell.cmd(
                "rm -f $PENDING_MARKER $LOG_DIR/stage.txt $LOG_DIR/logcat.log $LOG_DIR/dmesg.log $LOG_DIR/tombstones.log $LOG_DIR/meta.txt",
                "sync",
            ).exec()
        }

        entry
    }

    /**
     * Injects the lightweight early-boot logger into a specific already-mapped
     * block device path (called from root [PrivilegedService] while the image is
     * mapped via `IImageService.mapImageDevice`).
     */
    fun injectIntoMappedDevice(devicePath: String, partitionName: String): String {
        val script = buildInjectionShellScript(
            explicitDevicePath = devicePath,
            explicitPartitionName = partitionName,
        )
        return runCatching {
            val process = ProcessBuilder("/system/bin/sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exit = process.waitFor()
            output.lineSequence()
                .lastOrNull { it.startsWith("INJECT_RESULT=") }
                ?.removePrefix("INJECT_RESULT=")
                ?: if (exit == 0) "ok" else "failed_exit_$exit"
        }.getOrElse { "error_${it.javaClass.simpleName}" }
    }

    /**
     * Attempts to inject our lightweight early-boot logger into a writable ext4
     * DSU backing image (`vendor_gsi` or `system_gsi`) ONLY when it has no AVB
     * footer, no shared_blocks, and enough free space. Never modifies host partitions.
     */
    private fun injectRecorderIntoWritableDsuImage(): String {
        val script = buildInjectionShellScript(
            explicitDevicePath = null,
            explicitPartitionName = null,
        )
        val result = Shell.cmd(script).exec()
        val line = result.out.lastOrNull { it.startsWith("INJECT_RESULT=") }
            ?.removePrefix("INJECT_RESULT=")
        return line ?: if (result.isSuccess) "ok" else "failed"
    }

    private fun buildInjectionShellScript(
        explicitDevicePath: String?,
        explicitPartitionName: String?,
    ): String {
        val targetSetup = if (!explicitDevicePath.isNullOrBlank() && !explicitPartitionName.isNullOrBlank()) {
            """
            TARGET_DEV="$explicitDevicePath"
            TARGET_PART="$explicitPartitionName"
            """.trimIndent()
        } else {
            """
            TARGET_DEV=""
            TARGET_PART=""
            for p in vendor_gsi system_gsi; do
                if [ -b "/dev/block/mapper/${'$'}p" ]; then
                    TARGET_DEV="/dev/block/mapper/${'$'}p"
                    TARGET_PART="${'$'}p"
                    break
                fi
            done
            """.trimIndent()
        }
        return """
            MNT=/data/local/tmp/dsu_bootlog_mnt
            mkdir -p "${'$'}MNT"
            umount "${'$'}MNT" 2>/dev/null || true

            $targetSetup

            if [ -z "${'$'}TARGET_DEV" ] || [ ! -b "${'$'}TARGET_DEV" ]; then
                echo "INJECT_RESULT=skipped_no_mapped_device"
                exit 0
            fi

            if [ "${'$'}(blockdev --getro "${'$'}TARGET_DEV" 2>/dev/null)" != "0" ]; then
                echo "INJECT_RESULT=skipped_readonly_blockdev"
                exit 0
            fi

            if tail -c 4096 "${'$'}TARGET_DEV" 2>/dev/null | grep -q "AVBf"; then
                echo "INJECT_RESULT=skipped_avb_footer_present"
                exit 0
            fi

            TUNE="${'$'}(tune2fs -l "${'$'}TARGET_DEV" 2>/dev/null || true)"
            if ! echo "${'$'}TUNE" | grep -qi "Filesystem features:"; then
                echo "INJECT_RESULT=skipped_not_ext4"
                exit 0
            fi
            if echo "${'$'}TUNE" | grep -qi "shared_blocks"; then
                echo "INJECT_RESULT=skipped_shared_blocks"
                exit 0
            fi
            FREE_BLOCKS="${'$'}(echo "${'$'}TUNE" | awk '/Free blocks:/ {print ${'$'}3; exit}')"
            if [ -z "${'$'}FREE_BLOCKS" ] || [ "${'$'}FREE_BLOCKS" -lt 256 ] 2>/dev/null; then
                echo "INJECT_RESULT=skipped_low_free_space"
                exit 0
            fi

            if ! mount -t ext4 -o rw "${'$'}TARGET_DEV" "${'$'}MNT" 2>/dev/null; then
                echo "INJECT_RESULT=skipped_mount_failed"
                exit 0
            fi

            if [ "${'$'}TARGET_PART" = "vendor_gsi" ]; then
                RC_DIR="${'$'}MNT/etc/init"
                BIN_DIR="${'$'}MNT/bin"
                BIN_RUNTIME="/vendor/bin/dsu_extended_bootlog.sh"
                RC_CTX="u:object_r:vendor_configs_file:s0"
                BIN_CTX="u:object_r:vendor_file:s0"
            else
                if [ -d "${'$'}MNT/system/etc/init" ]; then
                    RC_DIR="${'$'}MNT/system/etc/init"
                    BIN_DIR="${'$'}MNT/system/bin"
                else
                    RC_DIR="${'$'}MNT/etc/init"
                    BIN_DIR="${'$'}MNT/bin"
                fi
                BIN_RUNTIME="/system/bin/dsu_extended_bootlog.sh"
                RC_CTX="u:object_r:system_file:s0"
                BIN_CTX="u:object_r:system_file:s0"
            fi

            if [ ! -d "${'$'}RC_DIR" ] || [ ! -d "${'$'}BIN_DIR" ]; then
                umount "${'$'}MNT" 2>/dev/null || true
                echo "INJECT_RESULT=skipped_missing_init_dirs"
                exit 0
            fi

            cat << 'RC_EOF' > "${'$'}RC_DIR/dsu_extended_bootlog.rc"
on post-fs
    start dsu_ext_bootlog

service dsu_ext_bootlog BIN_RUNTIME_PLACEHOLDER
    class core
    user root
    group root log readproc system
    oneshot
    disabled
RC_EOF
            sed -i "s|BIN_RUNTIME_PLACEHOLDER|${'$'}BIN_RUNTIME|g" "${'$'}RC_DIR/dsu_extended_bootlog.rc"

            cat << 'SH_EOF' > "${'$'}BIN_DIR/dsu_extended_bootlog.sh"
#!/system/bin/sh
# DSU Extended persistent early-boot logger (runs only inside DSU)
[ -f /metadata/gsi/dsu/booted ] || exit 0

OUT=/metadata/gsi/dsu_boot_logs
mkdir -p "${'$'}OUT" 2>/dev/null || exit 0
STAGE="${'$'}OUT/stage.txt"
DMESG="${'$'}OUT/dmesg.log"
LOGCAT="${'$'}OUT/logcat.log"
TOMBS="${'$'}OUT/tombstones.log"

log_stage() {
    UP="${'$'}(cut -d' ' -f1 /proc/uptime 2>/dev/null || echo '?')"
    echo "t=${'$'}UP stage=${'$'}1" >> "${'$'}STAGE"
}

log_stage "post-fs"
dmesg > "${'$'}DMESG" 2>/dev/null
sync

# Wait briefly for logd, then stream logcat capped at ~2 MiB
(
    i=0
    while [ ${'$'}i -lt 30 ]; do
        [ -e /dev/socket/logdw ] && break
        sleep 1
        i=${'$'}((i + 1))
    done
    if [ -e /dev/socket/logdw ]; then
        log_stage "logd_ready"
        logcat -b main,system,crash,events -v threadtime 2>/dev/null | head -c 2097152 > "${'$'}LOGCAT"
    fi
) &
LOGCAT_PID=${'$'}!

SEEN_ANIM=0
SEEN_DATA=0
SEEN_BOOT=0
TICKS=0
while [ ${'$'}TICKS -lt 90 ]; do
    sleep 2
    TICKS=${'$'}((TICKS + 1))

    if [ ${'$'}SEEN_DATA -eq 0 ] && [ -d /data/system ]; then
        SEEN_DATA=1
        log_stage "post-fs-data"
    fi

    if [ ${'$'}SEEN_ANIM -eq 0 ]; then
        ANIM="${'$'}(getprop init.svc.bootanim 2>/dev/null)"
        if [ "${'$'}ANIM" = "running" ] || [ "${'$'}ANIM" = "stopped" ]; then
            SEEN_ANIM=1
            log_stage "bootanim_${'$'}ANIM"
        fi
    fi

    # Snapshot dmesg (capped at 1 MiB) and tombstones every ~4s
    if [ ${'$'}((TICKS % 2)) -eq 0 ]; then
        dmesg 2>/dev/null | tail -c 1048576 > "${'$'}DMESG"
        if [ -d /data/tombstones ]; then
            : > "${'$'}TOMBS"
            for tf in /data/tombstones/tombstone_[0-9][0-9]; do
                [ -f "${'$'}tf" ] || continue
                echo "=== ${'$'}tf ===" >> "${'$'}TOMBS"
                head -n 80 "${'$'}tf" >> "${'$'}TOMBS" 2>/dev/null
            done
            if [ -f "${'$'}TOMBS" ]; then
                tail -c 524288 "${'$'}TOMBS" > "${'$'}TOMBS.tmp" 2>/dev/null && mv "${'$'}TOMBS.tmp" "${'$'}TOMBS"
            fi
        fi
        sync
    fi

    if [ ${'$'}SEEN_BOOT -eq 0 ] && [ "${'$'}(getprop sys.boot_completed 2>/dev/null)" = "1" ]; then
        SEEN_BOOT=1
        log_stage "boot_completed"
        sync
        sleep 10
        break
    fi
done

kill "${'$'}LOGCAT_PID" 2>/dev/null || true
dmesg 2>/dev/null | tail -c 1048576 > "${'$'}DMESG"
sync
exit 0
SH_EOF

            chmod 0644 "${'$'}RC_DIR/dsu_extended_bootlog.rc"
            chown 0:0 "${'$'}RC_DIR/dsu_extended_bootlog.rc"
            chcon "${'$'}RC_CTX" "${'$'}RC_DIR/dsu_extended_bootlog.rc" 2>/dev/null || true

            chmod 0755 "${'$'}BIN_DIR/dsu_extended_bootlog.sh"
            chown 0:2000 "${'$'}BIN_DIR/dsu_extended_bootlog.sh"
            chcon "${'$'}BIN_CTX" "${'$'}BIN_DIR/dsu_extended_bootlog.sh" 2>/dev/null || true

            sync
            umount "${'$'}MNT" 2>/dev/null || true
            rmdir "${'$'}MNT" 2>/dev/null || true
            echo "INJECT_RESULT=injected_${'$'}TARGET_PART"
        """.trimIndent()
    }

    private fun readDsuMetadata(): String {
        return runCmd(
            "for f in /metadata/gsi/dsu/active /metadata/gsi/dsu/install_status /metadata/gsi/dsu/one_shot_boot /metadata/gsi/dsu/lp_names /metadata/gsi/dsu/booted /metadata/gsi/dsu/dsu/*.status; do " +
                "[ -f \"${'$'}f\" ] && printf '%s=%s\\n' \"${'$'}f\" \"${'$'}(cat \"${'$'}f\" 2>/dev/null)\"; " +
                "done; ls -la /data/gsi/dsu/dsu 2>/dev/null || true",
        )
    }

    private fun readFileLimited(path: String, maxBytes: Int): String {
        return runCmd("[ -f '$path' ] && tail -c $maxBytes '$path' 2>/dev/null || true")
    }

    private fun readPstoreFiles(glob: String): String {
        return runCmd(
            "if [ -d /sys/fs/pstore ]; then " +
                "for f in /sys/fs/pstore/$glob; do " +
                "[ -f \"${'$'}f\" ] && echo \"--- ${'$'}f ---\" && tail -c 524288 \"${'$'}f\" 2>/dev/null && echo; " +
                "done; fi",
        )
    }

    private fun readPstorePrintable(glob: String): String {
        return runCmd(
            "if [ -d /sys/fs/pstore ]; then " +
                "for f in /sys/fs/pstore/$glob; do " +
                "[ -f \"${'$'}f\" ] && echo \"--- ${'$'}f ---\" && strings \"${'$'}f\" 2>/dev/null | tail -n 200 && echo; " +
                "done; fi",
        )
    }

    private fun runCmd(command: String): String {
        return runCatching {
            val result = Shell.cmd(command).exec()
            result.out.joinToString("\n").trim()
        }.getOrDefault("")
    }

    private fun postCapturedNotification(context: Context, title: String, summary: String) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.boot_log_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.boot_log_channel_description)
                }
                nm.createNotificationChannel(channel)
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_nav_logs)
                .setContentTitle(title)
                .setContentText(summary.ifBlank { context.getString(R.string.boot_log_notification_fallback) })
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(summary.ifBlank { context.getString(R.string.boot_log_notification_fallback) }),
                )
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }.onFailure {
            AppLogger.w(TAG, "Failed to post boot log notification", "error" to (it.message ?: "unknown"))
        }
    }
}
