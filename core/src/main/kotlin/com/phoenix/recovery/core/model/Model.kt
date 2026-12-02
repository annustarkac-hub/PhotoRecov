package com.phoenix.recovery.core.model

/** Container/codec family as reported by the native validators. */
enum class MediaFormat(val label: String, val extension: String, val mime: String, val isVideo: Boolean) {
    JPEG("JPEG", "jpg", "image/jpeg", false),
    PNG("PNG", "png", "image/png", false),
    GIF("GIF", "gif", "image/gif", false),
    WEBP("WebP", "webp", "image/webp", false),
    HEIC("HEIC", "heic", "image/heic", false),
    AVIF("AVIF", "avif", "image/avif", false),
    MP4("MP4", "mp4", "video/mp4", true),
    MOV("MOV", "mov", "video/quicktime", true),
    THREE_GP("3GP", "3gp", "video/3gpp", true),
    AVI("AVI", "avi", "video/x-msvideo", true),
    MKV("MKV", "mkv", "video/x-matroska", true),
    WEBM("WebM", "webm", "video/webm", true),
    M4A("M4A", "m4a", "audio/mp4", false),
    UNKNOWN("Unknown", "bin", "application/octet-stream", false);

    val isImage: Boolean get() = !isVideo && this != M4A && this != UNKNOWN

    /** Container family: formats sharing a container are interchangeable under a file name. */
    val family: String get() = when (this) {
        MP4, MOV, THREE_GP, HEIC, AVIF, M4A -> "isobmff"
        MKV, WEBM -> "ebml"
        else -> name
    }

    companion object {
        fun fromNative(name: String): MediaFormat = entries.firstOrNull { it.label.equals(name, ignoreCase = true) } ?: UNKNOWN

        fun fromExtension(name: String): MediaFormat? {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "jpg", "jpeg", "jpe" -> JPEG
                "png" -> PNG
                "gif" -> GIF
                "webp" -> WEBP
                "heic", "heif" -> HEIC
                "avif" -> AVIF
                "mp4", "m4v" -> MP4
                "mov", "qt" -> MOV
                "3gp", "3g2" -> THREE_GP
                "avi" -> AVI
                "mkv" -> MKV
                "webm" -> WEBM
                else -> null
            }
        }
    }
}

/** Structural verdict of the native validators (observed facts, never a percentage). */
enum class Integrity { INVALID, CORRUPT, TRUNCATED, COMPLETE;
    companion object {
        fun fromNative(s: String) = entries.firstOrNull { it.name == s } ?: INVALID
    }
}

/**
 * Where a result came from. [existence] decides whether it may ever be counted as "deleted".
 * Existing hidden or cached files are never presented as recovered deleted files.
 */
enum class RecoverySource(val title: String, val existence: Existence) {
    MEDIASTORE_TRASH("System trash (MediaStore)", Existence.DELETED),
    RECYCLE_BIN("App / gallery recycle bin", Existence.DELETED),
    ORPHAN_THUMBNAIL("Thumbnail of a deleted item", Existence.DELETED),
    THUMBNAIL_CACHE("Thumbnail cache", Existence.EXISTING),
    HIDDEN_FILE("Hidden file", Existence.EXISTING),
    APP_CACHE("App cache", Existence.EXISTING),
    UNLABELLED_MEDIA("File with missing/wrong extension", Existence.EXISTING),
    BACKUP_FOLDER("Backup folder", Existence.BACKUP),
    BACKUP_ARCHIVE("Backup archive", Existence.BACKUP),
    FS_DELETED_ENTRY("Deleted file-system entry", Existence.DELETED),
    CARVED_FREE_SPACE("Carved from free space", Existence.DELETED),
    CARVED_RAW("Carved from raw image (allocation unknown)", Existence.UNKNOWN),
    CARVED_BLOB("Carved from a cache blob", Existence.DELETED),
}

enum class Existence(val title: String) {
    DELETED("Deleted"),
    EXISTING("Existing (hidden or cached)"),
    BACKUP("Existing backup copy"),
    UNKNOWN("Allocation unknown"),
}

/** The five user-facing confidence categories. */
enum class ConfidenceCategory(val title: String) {
    VERIFIED_ORIGINAL("Verified original"),
    VALID_INCOMPLETE("Valid but incomplete"),
    THUMBNAIL_CACHE("Thumbnail/cache"),
    UNVERIFIED_CANDIDATE("Unverified candidate"),
    INVALID_CORRUPTED("Invalid/corrupted"),
}

/** Facts produced by the native validators for one candidate. */
data class MediaFacts(
    val format: MediaFormat,
    val integrity: Integrity,
    val length: Long,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = -1,
    val deepChecked: Boolean = false,
    val unitsVerified: Long = 0,
    val unitsExpected: Long = 0,
    val hasVideo: Boolean = false,
    val hasAudio: Boolean = false,
    val embeddedThumbnail: Boolean = false,
    val indexPresent: Boolean = true,
    val codec: String = "",
    val detail: String = "",
) {
    val resolution: String? get() = if (width > 0 && height > 0) "${width}×$height" else null

    companion object {
        val INVALID = MediaFacts(MediaFormat.UNKNOWN, Integrity.INVALID, 0)
    }
}

/** What is known about where the bytes were found. */
data class Provenance(
    val source: RecoverySource,
    /** Location of the bytes is exact (live file, trash file, exFAT NoFatChain extent, live FAT chain). */
    val locationExact: Boolean,
    /** A deleted file's clusters are (partly) allocated to another file now. */
    val overlapsAllocated: Boolean = false,
    /** The size recorded by the file system, when there is one. */
    val recordedSize: Long? = null,
    /** File-system cluster size, to judge slack after the media end. */
    val clusterSize: Long = 0,
    /** Path or name says this is a thumbnail/preview location. */
    val pathSaysThumbnail: Boolean = false,
    /**
     * What the recorded file name says the content is: a media format, [MediaFormat.UNKNOWN] when
     * the name has a non-media extension, or null when there is no usable name (carved data).
     */
    val nameFormat: MediaFormat? = null,
)
