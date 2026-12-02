package com.phoenix.recovery.benchmark

import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.core.policy.ConfidencePolicy
import java.io.File

/**
 * Applies the app's ConfidencePolicy (the exact code the Android app runs) to a phoenix-cli
 * report.tsv, writing report.classified.tsv next to it with category + reasons per result.
 *
 *   ./gradlew :benchmark:run --args="<run dir> [clusterSize]"
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "usage: classify <run dir> [clusterSize]" }
    val dir = File(args[0])
    val clusterSize = args.getOrNull(1)?.toLongOrNull() ?: 32768L
    val lines = File(dir, "report.tsv").readLines()
    val header = lines.first().split('\t')
    fun idx(n: String) = header.indexOf(n).also { require(it >= 0) { "missing column $n" } }
    val out = StringBuilder(lines.first() + "\tcategory\treasons\n")
    val counts = sortedMapOf<String, Int>()
    for (line in lines.drop(1)) {
        if (line.isBlank()) continue
        val c = line.split('\t')
        val source = c[idx("source")]
        val name = c[idx("originalName")]
        val facts = MediaFacts(
            format = MediaFormat.fromNative(c[idx("format")]),
            integrity = Integrity.fromNative(c[idx("integrity")]),
            length = c[idx("mediaLength")].toLong(),
            width = c[idx("width")].toInt(),
            height = c[idx("height")].toInt(),
            durationMs = c[idx("durationMs")].toLong(),
            deepChecked = c[idx("deep")] == "1",
            unitsVerified = c[idx("unitsVerified")].toLong(),
            unitsExpected = c[idx("unitsExpected")].toLong(),
            embeddedThumbnail = c[idx("embeddedThumb")] == "1",
            indexPresent = c[idx("indexPresent")] == "1",
            detail = c[idx("detail")],
        )
        val isFs = source == "fs"
        val prov = Provenance(
            source = if (isFs) RecoverySource.FS_DELETED_ENTRY else RecoverySource.CARVED_FREE_SPACE,
            locationExact = isFs && c[idx("locationExact")] == "1",
            overlapsAllocated = isFs && c[idx("overlapsAllocated")] == "1",
            recordedSize = if (isFs) c[idx("length")].toLong() else null,
            clusterSize = clusterSize,
            pathSaysThumbnail = isFs && name.split('/').any { it.equals(".thumbnails", true) },
            nameFormat = if (isFs) (MediaFormat.fromExtension(name) ?: MediaFormat.UNKNOWN) else null,
        )
        val a = ConfidencePolicy.assess(facts, prov)
        counts.merge(a.category.name, 1, Int::plus)
        out.append(line).append('\t').append(a.category.name).append('\t').append(a.summary.replace('\t', ' ')).append('\n')
    }
    File(dir, "report.classified.tsv").writeText(out.toString())
    println("classified ${lines.size - 1} results: $counts")
}
