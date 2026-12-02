package com.phoenix.recovery.core.classify

import com.phoenix.recovery.core.model.RecoverySource

/**
 * Classifies a file found by a file-level walk of shared storage, from its path alone.
 * Returns null for ordinary visible files: those are not recovery results.
 *
 * Locations are taken from publicly documented behaviour of Android and vendor galleries
 * (MediaStore trash naming, Samsung/Xiaomi/Huawei/OPPO recycle-bin folders, .thumbnails stores).
 * Matching is by folder name, so undocumented vendors with similarly named folders are covered too.
 */
object PathClassifier {
    data class Match(val source: RecoverySource, val displayName: String, val trashExpiresAtMs: Long? = null)

    private val BIN_WORDS = listOf("trash", "recycle", "dustbin", "garbage", "deleted")

    /** Known vendor recycle-bin folders (relative to a storage root), for the UI's explanation list. */
    val KNOWN_BINS = listOf(
        "Android/.Trash" to "Samsung Gallery (One UI)",
        "DCIM/.Trash" to "Various galleries",
        "Pictures/.Gallery2/recycle" to "Huawei / Honor Gallery",
        "MIUI/Gallery/cloud/.trashBin" to "Xiaomi MIUI Gallery",
        ".globalTrash" to "Xiaomi HyperOS / MIUI",
        "Android/data/com.coloros.gallery3d/files/Recycle" to "OPPO / OnePlus ColorOS (Android/data: needs adb or older Android)",
        "Pictures/.recycle" to "Generic recycle folder",
        "LOST.DIR" to "Android: fragments recovered by fsck after an unclean SD-card removal",
    )

    fun isBinDir(segment: String): Boolean {
        val n = segment.lowercase().trimStart('.')
        return BIN_WORDS.any { n.contains(it) } || segment == "LOST.DIR"
    }

    fun isThumbnailDir(segment: String): Boolean {
        val n = segment.lowercase()
        return n == ".thumbnails" || n == ".thumbs" || n == "thumbnails" || n == ".thumbcache" || n.startsWith(".thumbdata")
    }

    fun isCacheDir(segment: String): Boolean {
        val n = segment.lowercase().trimStart('.')
        return n == "cache" || n.endsWith("cache") || n.startsWith("cache") || n == "tmp" || n == "temp"
    }

    /**
     * @param relativePath path relative to the storage root, '/'-separated, including the name.
     * @param extensionKnown whether the name's extension identifies a media type.
     */
    fun classify(relativePath: String, extensionKnown: Boolean): Match? {
        val parts = relativePath.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val name = parts.last()
        val dirs = parts.dropLast(1)
        if (name == ".nomedia") return null

        TrashedName.parse(name)?.let { t ->
            // The on-disk file behind a MediaStore trash entry (Android 11+, kept ~30 days).
            if (t.trashed) return Match(RecoverySource.MEDIASTORE_TRASH, t.originalName, t.expiresAtSec * 1000)
        }
        val display = TrashedName.parse(name)?.originalName ?: name
        if (dirs.any { isBinDir(it) }) return Match(RecoverySource.RECYCLE_BIN, display)
        if (dirs.any { isThumbnailDir(it) } || name.startsWith(".thumbdata")) return Match(RecoverySource.THUMBNAIL_CACHE, display)
        val hidden = dirs.any { it.startsWith(".") } || name.startsWith(".")
        if (hidden) return Match(RecoverySource.HIDDEN_FILE, display)
        val inAndroidTree = dirs.firstOrNull() == "Android"
        if (dirs.any { isCacheDir(it) } || (inAndroidTree && !extensionKnown)) return Match(RecoverySource.APP_CACHE, display)
        if (!extensionKnown) return Match(RecoverySource.UNLABELLED_MEDIA, display)
        return null
    }
}

/** MediaProvider's naming for trashed and pending files: `.trashed-<expiryEpochSec>-<original>`. */
data class TrashedName(val trashed: Boolean, val expiresAtSec: Long, val originalName: String) {
    companion object {
        private val PATTERN = Regex("""^\.(pending|trashed)-(\d{1,12})-(.+)$""", RegexOption.IGNORE_CASE)

        fun parse(name: String): TrashedName? {
            if (name.length < 11 || name[0] != '.') return null
            val m = PATTERN.matchEntire(name) ?: return null
            val original = m.groupValues[3]
            if ('/' in original) return null
            return TrashedName(m.groupValues[1].equals("trashed", true), m.groupValues[2].toLongOrNull() ?: return null, original)
        }
    }
}
