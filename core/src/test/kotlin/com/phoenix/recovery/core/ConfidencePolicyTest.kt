package com.phoenix.recovery.core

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
import com.phoenix.recovery.core.policy.ConfidencePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfidencePolicyTest {
    private val carved = Provenance(RecoverySource.CARVED_FREE_SPACE, locationExact = false)
    private val trash = Provenance(RecoverySource.MEDIASTORE_TRASH, locationExact = true)

    private fun jpeg(w: Int = 4000, h: Int = 3000, integrity: Integrity = Integrity.COMPLETE, deep: Boolean = true,
                     verified: Long = 100, expected: Long = 100, length: Long = 2_000_000) =
        MediaFacts(MediaFormat.JPEG, integrity, length, w, h, deepChecked = deep, unitsVerified = verified, unitsExpected = expected)

    @Test fun deepVerifiedCarvedJpegIsVerifiedOriginal() {
        val a = ConfidencePolicy.assess(jpeg(), carved)
        assertEquals(VERIFIED_ORIGINAL, a.category)
        assertTrue(a.summary.contains("100 compressed blocks"))
    }

    @Test fun thumbnailsAreNeverOriginal() {
        // Even a perfectly valid file is a thumbnail when found in a thumbnail store...
        val store = Provenance(RecoverySource.THUMBNAIL_CACHE, locationExact = true, pathSaysThumbnail = true)
        assertEquals(THUMBNAIL_CACHE, ConfidencePolicy.assess(jpeg(), store).category)
        // ...or when carved at thumbnail size.
        assertEquals(THUMBNAIL_CACHE, ConfidencePolicy.assess(jpeg(256, 192), carved).category)
        assertEquals(THUMBNAIL_CACHE, ConfidencePolicy.assess(jpeg(512, 384), carved).category)
        assertEquals(VERIFIED_ORIGINAL, ConfidencePolicy.assess(jpeg(513, 384), carved).category)
        val orphan = Provenance(RecoverySource.ORPHAN_THUMBNAIL, locationExact = true)
        assertEquals(THUMBNAIL_CACHE, ConfidencePolicy.assess(jpeg(), orphan).category)
    }

    @Test fun smallNamedFileKeepsItsCategoryWithAWarning() {
        val del = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = true, recordedSize = 30_000, clusterSize = 32768)
        val a = ConfidencePolicy.assess(jpeg(320, 240, length = 30_000), del)
        assertEquals(VERIFIED_ORIGINAL, a.category)
        assertTrue(a.summary.contains("Low resolution"))
    }

    @Test fun gifIsNotJudgedThumbnailBySize() {
        val gif = MediaFacts(MediaFormat.GIF, Integrity.COMPLETE, 90_000, 240, 180)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(gif, carved).category)
    }

    @Test fun partialJpegIsValidButIncompleteWithMeasuredCounts() {
        val a = ConfidencePolicy.assess(jpeg(integrity = Integrity.CORRUPT, verified = 37, expected = 100), carved)
        assertEquals(VALID_INCOMPLETE, a.category)
        assertTrue(a.summary.contains("37 of 100"))
        assertFalse("no fabricated percentage", a.summary.contains("%"))
    }

    @Test fun corruptWithNothingDecodableIsInvalid() {
        assertEquals(INVALID_CORRUPTED, ConfidencePolicy.assess(jpeg(integrity = Integrity.CORRUPT, verified = 0), carved).category)
        assertEquals(INVALID_CORRUPTED, ConfidencePolicy.assess(MediaFacts.INVALID, carved).category)
    }

    @Test fun overwrittenDeletedEntryIsInvalid() {
        val del = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = false, recordedSize = 2_000_000)
        val a = ConfidencePolicy.assess(MediaFacts.INVALID, del)
        assertEquals(INVALID_CORRUPTED, a.category)
        assertTrue(a.summary.contains("overwritten"))
    }

    @Test fun structureOnlyFormatsNeedExactLocation() {
        val heic = MediaFacts(MediaFormat.HEIC, Integrity.COMPLETE, 1_500_000, 4032, 3024, deepChecked = false)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(heic, carved).category)
        assertEquals(VERIFIED_ORIGINAL, ConfidencePolicy.assess(heic, trash).category)
        val exact = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = true, recordedSize = 1_500_000, clusterSize = 32768)
        assertEquals(VERIFIED_ORIGINAL, ConfidencePolicy.assess(heic, exact).category)
    }

    @Test fun reusedSpaceOrSizeMismatchIsNotVerified() {
        val heic = MediaFacts(MediaFormat.HEIC, Integrity.COMPLETE, 1_500_000, 4032, 3024)
        val overlapping = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = true, overlapsAllocated = true, recordedSize = 1_500_000)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(heic, overlapping).category)
        // A different, smaller file written over the same start cluster.
        val mismatch = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = true, recordedSize = 9_000_000, clusterSize = 32768)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(heic, mismatch).category)
        assertTrue(ConfidencePolicy.sizeMatches(1_000_000, 1_000_100, 32768))
        assertFalse(ConfidencePolicy.sizeMatches(1_000_100, 1_000_000, 32768))
    }

    @Test fun contentThatDoesNotMatchTheNameIsNotVerified() {
        // Found by the benchmark: a deleted "fill.bin" entry whose clusters now hold a later JPEG.
        val reused = Provenance(RecoverySource.FS_DELETED_ENTRY, locationExact = false, recordedSize = 2_000_000,
            clusterSize = 16384, nameFormat = MediaFormat.UNKNOWN)
        val a = ConfidencePolicy.assess(jpeg(), reused)
        assertEquals(UNVERIFIED_CANDIDATE, a.category)
        assertTrue(a.summary.contains("reused"))
        val wrongType = reused.copy(nameFormat = MediaFormat.PNG)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(jpeg(), wrongType).category)
        // Same container family is fine (a .mov holding an MP4-branded file).
        val mov = MediaFacts(MediaFormat.MP4, Integrity.COMPLETE, 2_000_000, 1920, 1080, deepChecked = true, unitsVerified = 9, unitsExpected = 9)
        assertEquals(VERIFIED_ORIGINAL, ConfidencePolicy.assess(mov, reused.copy(nameFormat = MediaFormat.MOV)).category)
    }

    @Test fun videoWithoutIndexIsUnverified() {
        val mp4 = MediaFacts(MediaFormat.MP4, Integrity.CORRUPT, 5_000_000, indexPresent = false)
        assertEquals(UNVERIFIED_CANDIDATE, ConfidencePolicy.assess(mp4, carved).category)
    }

    @Test fun videoPartialSamples() {
        val mp4 = MediaFacts(MediaFormat.MP4, Integrity.TRUNCATED, 5_000_000, 1920, 1080, deepChecked = true, unitsVerified = 400, unitsExpected = 900)
        val a = ConfidencePolicy.assess(mp4, carved)
        assertEquals(VALID_INCOMPLETE, a.category)
        assertTrue(a.summary.contains("400 of 900"))
    }

    @Test fun everyCategoryHasAReason() {
        val cases = listOf(jpeg(), jpeg(256, 192), jpeg(integrity = Integrity.CORRUPT, verified = 3), MediaFacts.INVALID)
        for (c in cases) assertTrue(ConfidencePolicy.assess(c, carved).reasons.isNotEmpty())
    }
}
