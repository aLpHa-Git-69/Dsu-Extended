package com.dsu.extended.model

import java.util.Locale

/**
 * Naming, inference, and validation rules for DSU dynamic partitions.
 *
 * AOSP's `TransformFstabForDsu` remaps any `first_stage_mount` partition whose
 * DSU backing image ends with `_gsi` (e.g. `vendor_gsi` -> `/vendor`), while
 * raw/bootloader partitions such as `boot` or `dtbo` cannot be loaded by DSU.
 */
object DsuPartitionSpec {

    const val GSI_POSTFIX = "_gsi"

    val KNOWN_PARTITIONS: List<String> = listOf(
        "system",
        "vendor",
        "product",
        "system_ext",
        "odm",
        "vendor_dlkm",
        "system_dlkm",
        "odm_dlkm",
    )

    val UNSUPPORTED_PARTITIONS: Set<String> = setOf(
        "vbmeta",
        "vbmeta_system",
        "vbmeta_vendor",
        "boot",
        "vendor_boot",
        "init_boot",
        "dtbo",
        "userdata",
        "super",
        "super_empty",
        "system_other",
        "scratch",
        "metadata",
        "misc",
        "recovery",
    )

    private val PARTITION_NAME_REGEX = Regex("^[a-z][a-z0-9_]{0,31}$")

    // Check longer names first so `vendor_dlkm` / `system_ext` match before `vendor` / `system`.
    private val KNOWN_BY_LENGTH_DESC: List<String> =
        KNOWN_PARTITIONS.sortedByDescending { it.length }

    /**
     * Normalizes a user-supplied partition name or filename into a bare DSU
     * partition identifier (e.g. `vendor_gsi.img` -> `vendor`, `/Vendor` -> `vendor`).
     */
    fun normalizePartitionName(raw: String): String {
        var name = raw.trim()
            .substringAfterLast('/')
            .trimStart('/')
            .lowercase(Locale.ROOT)
        while (true) {
            name = when {
                name.endsWith(".xz") -> name.removeSuffix(".xz")
                name.endsWith(".gz") -> name.removeSuffix(".gz")
                name.endsWith(".gzip") -> name.removeSuffix(".gzip")
                name.endsWith(".img") -> name.removeSuffix(".img")
                else -> break
            }
        }
        if (name.endsWith(GSI_POSTFIX) && name.length > GSI_POSTFIX.length) {
            name = name.removeSuffix(GSI_POSTFIX)
        }
        if ((name.endsWith("_a") || name.endsWith("_b")) && name.length > 2) {
            name = name.dropLast(2)
        }
        return name
    }

    /**
     * Returns true if [raw] normalizes to a valid dynamic/early-mount partition
     * name that DSU (`gsid` + `TransformFstabForDsu`) can install.
     */
    fun isSupportedPartitionName(raw: String): Boolean {
        val normalized = normalizePartitionName(raw)
        if (normalized.isEmpty() || normalized in UNSUPPORTED_PARTITIONS) {
            return false
        }
        return PARTITION_NAME_REGEX.matches(normalized)
    }

    /**
     * Best-effort inference of target partition from a picked filename.
     * Falls back to `"system"` for generic GSI filenames (e.g. `lineage-22-arm64.img.xz`).
     */
    fun inferPartitionName(fileName: String): String {
        val base = normalizePartitionName(fileName)
        if (base.isEmpty()) return "system"
        if (base in KNOWN_PARTITIONS) return base

        for (candidate in KNOWN_BY_LENGTH_DESC) {
            if (base.startsWith("${candidate}_") ||
                base.startsWith("${candidate}-") ||
                base.startsWith("${candidate}.") ||
                base.endsWith("_$candidate") ||
                base.endsWith("-$candidate")
            ) {
                return candidate
            }
        }
        return "system"
    }

    /**
     * Converts a partition or filename into the `_gsi`-suffixed backing image
     * name required by `TransformFstabForDsu` (e.g. `vendor.img` -> `vendor_gsi`).
     */
    fun toGsiBackingImageName(raw: String): String {
        val trimmed = raw.trim().substringAfterLast('/').removeSuffix(".img")
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(GSI_POSTFIX)) return trimmed
        val normalized = normalizePartitionName(trimmed)
        return if (normalized.isNotEmpty()) "$normalized$GSI_POSTFIX" else trimmed
    }

    fun isGsiBackingImageName(name: String): Boolean = name.trim().endsWith(GSI_POSTFIX)
}
