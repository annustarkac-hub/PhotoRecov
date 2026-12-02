package com.phoenix.recovery.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.RecoverySource

enum class ScanType(val title: String, val subtitle: String) {
    QUICK("Quick Scan", "System trash, recycle bins and orphan thumbnails"),
    DEEP("Deep Scan", "Everything file-level: trash, bins, hidden, caches, unlabelled media, thumbnail blobs, duplicates"),
    HIDDEN("Hidden Media Scan", "Hidden folders, .nomedia folders, caches and files without extensions"),
    IMAGE("SD Card / Disk Image", "Deleted FAT32/exFAT entries + carving of free space, read-only"),
    BACKUP("Backup Recovery", "Media and archives in a folder or cloud provider you choose"),
}

enum class SessionStatus { QUEUED, RUNNING, PAUSE_REQUESTED, PAUSED, COMPLETED, CANCELLED, FAILED;
    val active: Boolean get() = this == QUEUED || this == RUNNING || this == PAUSE_REQUESTED
}

/** How to get the bytes of a result again (for preview, restore and reports). */
enum class LocationType {
    FILE,          // absolute path on shared storage
    CONTENT_URI,   // MediaStore item or SAF document
    IMAGE_RANGE,   // byte extents inside a container (SD-card image, block-device acquisition, blob)
    ZIP_ENTRY,     // entry inside a ZIP archive
}

@Entity(tableName = "sessions")
data class ScanSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: ScanType,
    val status: SessionStatus,
    val title: String,
    /** Container being analyzed (IMAGE: content:// or file path; BACKUP: tree uri). */
    val sourceUri: String? = null,
    val sourceLabel: String = "",
    val startedAt: Long,
    val finishedAt: Long? = null,
    val bytesTotal: Long = 0,
    val bytesDone: Long = 0,
    val filesExamined: Long = 0,
    /** Absolute carve offset below which everything is done (resume point). */
    val checkpoint: Long = 0,
    /** Index of the next pipeline phase to run (resume point). */
    val phaseIndex: Int = 0,
    val phase: String = "",
    val message: String = "",
    val error: String? = null,
    /** SHA-256 of an acquired image (chain of custody), when the scan acquired one. */
    val acquisitionSha256: String? = null,
)

@Entity(
    tableName = "items",
    indices = [Index(value = ["sessionId", "locationKey"], unique = true), Index("sessionId"), Index("category")],
    foreignKeys = [ForeignKey(entity = ScanSession::class, parentColumns = ["id"], childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE)],
)
data class RecoveredItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val source: RecoverySource,
    val existence: Existence,
    val category: ConfidenceCategory,
    /** Sentences from ConfidencePolicy justifying the category. */
    val reasons: String,
    val locationType: LocationType,
    /** Unique per session: "file:<path>", "uri:<uri>", "range:<offset>", "zip:<uri>!<entry>". */
    val locationKey: String,
    val path: String? = null,
    val uri: String? = null,
    val containerUri: String? = null,
    val offset: Long = 0,
    /** Bytes to export (the file size as recorded, or the validated media length when carved). */
    val length: Long,
    /** IMAGE_RANGE: "[[offset,len],...]" when the file spans several extents. */
    val extentsJson: String? = null,
    val entryName: String? = null,
    val displayName: String,
    val originalPath: String? = null,
    val format: MediaFormat,
    val mime: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = -1,
    val integrity: Integrity,
    val deepChecked: Boolean = false,
    val unitsVerified: Long = 0,
    val unitsExpected: Long = 0,
    val validationDetail: String = "",
    val modifiedAt: Long? = null,
    val trashExpiresAt: Long? = null,
    val mediaStoreId: Long? = null,
    val duplicateGroup: Long? = null,
    val restoredUri: String? = null,
    val restoredAt: Long? = null,
    val restoreVerified: Boolean = false,
    val foundAt: Long,
) {
    val isThumbnail: Boolean get() = category == ConfidenceCategory.THUMBNAIL_CACHE
    val isVideo: Boolean get() = format.isVideo
    val resolution: String? get() = if (width > 0 && height > 0) "${width}×$height" else null
    /** "Original or thumbnail" classification as shown to the user. */
    val classification: String get() = when (category) {
        ConfidenceCategory.THUMBNAIL_CACHE -> "Thumbnail / cached copy (not the original)"
        ConfidenceCategory.VERIFIED_ORIGINAL -> "Original file"
        ConfidenceCategory.VALID_INCOMPLETE -> "Original file, partially recovered"
        ConfidenceCategory.UNVERIFIED_CANDIDATE -> "Possibly original (not verified)"
        ConfidenceCategory.INVALID_CORRUPTED -> "Not usable"
    }
}

data class CategoryCount(val category: ConfidenceCategory, val n: Int)
data class SourceCount(val source: RecoverySource, val n: Int)
data class ExistenceCount(val existence: Existence, val n: Int)
