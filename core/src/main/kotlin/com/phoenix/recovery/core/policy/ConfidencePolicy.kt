package com.phoenix.recovery.core.policy

import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.ConfidenceCategory.INVALID_CORRUPTED
import com.phoenix.recovery.core.model.ConfidenceCategory.THUMBNAIL_CACHE
import com.phoenix.recovery.core.model.ConfidenceCategory.UNVERIFIED_CANDIDATE
import com.phoenix.recovery.core.model.ConfidenceCategory.VALID_INCOMPLETE
import com.phoenix.recovery.core.model.ConfidenceCategory.VERIFIED_ORIGINAL
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource

/** The category plus the sentences that justify it, shown verbatim in the UI and reports. */
data class Assessment(val category: ConfidenceCategory, val reasons: List<String>) {
    val summary: String get() = reasons.joinToString(" ")
}

/**
 * Deterministic, explainable confidence assignment. No model, no score, no percentage: every
 * category follows from validator facts and provenance by the rules below, in order.
 *
 * 1. INVALID_CORRUPTED  the bytes are not a valid file of the format, or are corrupt with nothing
 *                       decodable.
 * 2. THUMBNAIL_CACHE    the location is a thumbnail/preview store, or the image is small enough to be
 *                       one (longest side <= [THUMBNAIL_MAX_SIDE]). Checked before any "original"
 *                       category, so a thumbnail can never be labelled an original photo.
 * 3. VERIFIED_ORIGINAL  COMPLETE and either
 *                       a) a content-level check passed on every unit (all JPEG MCUs Huffman-decoded,
 *                          every PNG CRC, every video sample's NAL chain), or
 *                       b) the location is exact (existing file / trash file / exact FS extents not
 *                          reused by another file) and the structure is complete and consistent with
 *                          the recorded size.
 * 4. VALID_INCOMPLETE   TRUNCATED or CORRUPT but a measured part is decodable (units verified > 0),
 *                       or the structure is valid up to where the data ends.
 * 5. UNVERIFIED_CANDIDATE everything else that is structurally plausible: e.g. a carved progressive
 *                       JPEG/HEIC/WebP with a complete structure whose content cannot be checked, or
 *                       video data without its index.
 */
object ConfidencePolicy {
    const val THUMBNAIL_MAX_SIDE = 512

    private val SIZE_JUDGED_SOURCES = setOf(
        RecoverySource.CARVED_FREE_SPACE, RecoverySource.CARVED_RAW, RecoverySource.CARVED_BLOB,
        RecoverySource.APP_CACHE, RecoverySource.UNLABELLED_MEDIA, RecoverySource.HIDDEN_FILE,
    )

    fun assess(f: MediaFacts, p: Provenance): Assessment {
        val r = mutableListOf<String>()
        val fmt = f.format.label

        // 1. Not media at all.
        if (f.integrity == Integrity.INVALID || f.format == MediaFormat.UNKNOWN) {
            r += if (p.source.existence == com.phoenix.recovery.core.model.Existence.DELETED && p.recordedSize != null)
                "The data at the deleted entry's recorded location is no longer a valid media file (overwritten)."
            else "Not a valid media file."
            if (f.detail.isNotBlank()) r += "Validator: ${f.detail}."
            return Assessment(INVALID_CORRUPTED, r)
        }

        // 2. Thumbnails first.
        val longSide = maxOf(f.width, f.height)
        // Thumbnail stores use JPEG/PNG/WebP/HEIC stills; an (animated) GIF is never one.
        val smallImage = f.format.isImage && f.format != MediaFormat.GIF && longSide in 1..THUMBNAIL_MAX_SIDE
        // Size alone decides only when nothing else is known about the bytes (carved data, caches).
        val sizeDecides = p.source in SIZE_JUDGED_SOURCES
        if (p.pathSaysThumbnail || p.source == RecoverySource.ORPHAN_THUMBNAIL || p.source == RecoverySource.THUMBNAIL_CACHE ||
            (smallImage && sizeDecides)
        ) {
            r += when {
                p.pathSaysThumbnail || p.source == RecoverySource.ORPHAN_THUMBNAIL || p.source == RecoverySource.THUMBNAIL_CACHE ->
                    "Found in a thumbnail/preview store: this is a reduced copy, not the original photo."
                else -> "Only ${f.width}×${f.height} pixels: treated as a thumbnail or preview, not as an original photo."
            }
            r += integritySentence(f)
            return Assessment(THUMBNAIL_CACHE, r)
        }
        if (smallImage) {
            // A named file the user had (trash, deleted entry, backup): keep it, but say it plainly.
            r += "Low resolution (${f.width}×${f.height}); may itself be a reduced copy."
        }

        // 3/4/5 by integrity.
        when (f.integrity) {
            Integrity.COMPLETE -> {
                val named = p.nameFormat
                if (named != null && named.family != f.format.family) {
                    r += if (named == MediaFormat.UNKNOWN)
                        "The recorded name is not a media file, but a complete $fmt is stored there now: a different file reused this space."
                    else "The recorded name says ${named.label}, but a complete $fmt is stored there: a different file reused this space."
                    return Assessment(UNVERIFIED_CANDIDATE, r)
                }
                val sizeConsistent = p.recordedSize == null || sizeMatches(f.length, p.recordedSize, p.clusterSize)
                val deepAll = f.deepChecked && f.unitsExpected > 0 && f.unitsVerified == f.unitsExpected
                if (p.overlapsAllocated && !deepAll) {
                    r += "Complete $fmt structure, but part of its space is now used by another file; content not verified."
                    return Assessment(UNVERIFIED_CANDIDATE, r)
                }
                if (!sizeConsistent) {
                    r += "Complete $fmt found, but its length (${f.length} B) does not match the recorded size " +
                        "(${p.recordedSize} B): probably a different file written over the same space."
                    return Assessment(UNVERIFIED_CANDIDATE, r)
                }
                if (deepAll) {
                    r += deepSentence(f)
                    if (!p.locationExact) r += "Location reconstructed (contiguous); the content check confirms it."
                    return Assessment(VERIFIED_ORIGINAL, r)
                }
                if (p.locationExact) {
                    r += "Complete, consistent $fmt structure at an exact file location."
                    if (!f.deepChecked) r += "Content-level check not available for this format."
                    return Assessment(VERIFIED_ORIGINAL, r)
                }
                r += "Complete $fmt structure, but this format's content cannot be verified without a full decode " +
                    "and the location was reconstructed."
                return Assessment(UNVERIFIED_CANDIDATE, r)
            }
            Integrity.TRUNCATED, Integrity.CORRUPT -> {
                if (f.format.isVideo && !f.indexPresent) {
                    r += "Video data without its index (moov): not playable as-is; may be repairable with a reference file."
                    return Assessment(UNVERIFIED_CANDIDATE, r)
                }
                if (f.unitsVerified > 0) {
                    r += partialSentence(f)
                    return Assessment(VALID_INCOMPLETE, r)
                }
                if (f.integrity == Integrity.TRUNCATED && !f.deepChecked) {
                    r += "Valid $fmt structure up to where the data ends; the rest is missing."
                    return Assessment(VALID_INCOMPLETE, r)
                }
                r += "Damaged $fmt: no part could be verified as decodable."
                if (f.detail.isNotBlank()) r += "Validator: ${f.detail}."
                return Assessment(INVALID_CORRUPTED, r)
            }
            Integrity.INVALID -> error("handled above")
        }
    }

    /** The media may end before the recorded size (slack in the last cluster, trailers), never after. */
    fun sizeMatches(length: Long, recorded: Long, clusterSize: Long): Boolean {
        if (length > recorded) return false
        val slack = maxOf(clusterSize, 64L * 1024)
        return recorded - length <= slack
    }

    private fun deepSentence(f: MediaFacts): String = when {
        f.format == MediaFormat.JPEG -> "All ${f.unitsExpected} compressed blocks (MCUs) decode correctly and the file ends where its structure ends."
        f.format == MediaFormat.PNG -> "All ${f.unitsExpected} chunks pass their CRC checks."
        f.format.isVideo -> "All ${f.unitsExpected} media samples lie inside the file and every video sample has a valid NAL structure."
        else -> "All ${f.unitsExpected} content units verified."
    }

    private fun partialSentence(f: MediaFacts): String = when {
        f.format == MediaFormat.JPEG ->
            "${f.unitsVerified} of ${f.unitsExpected} compressed blocks decode; the image will show partially (missing area grey)."
        f.format.isVideo ->
            "${f.unitsVerified} of ${f.unitsExpected} media samples are present and valid; playback may stop early."
        f.format == MediaFormat.PNG -> "${f.unitsVerified} of ${f.unitsExpected} chunks are intact; the image may show partially."
        else -> "${f.unitsVerified} of ${f.unitsExpected} content units are intact."
    }

    private fun integritySentence(f: MediaFacts): String = when (f.integrity) {
        Integrity.COMPLETE -> if (f.deepChecked) "File is complete and its content checks pass." else "File structure is complete."
        Integrity.TRUNCATED -> "File is cut short."
        Integrity.CORRUPT -> "File is damaged."
        Integrity.INVALID -> "File is not valid."
    }
}
