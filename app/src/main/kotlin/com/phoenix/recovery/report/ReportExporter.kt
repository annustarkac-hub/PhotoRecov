package com.phoenix.recovery.report

import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.data.ScanSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Recovery reports (JSON, CSV, HTML). Written only to a location the user picks; contain facts and
 * file names, never image data. Every result carries its source, classification, integrity, size,
 * format, resolution, confidence category, and the validation sentences that justify it.
 */
object ReportExporter {
    private fun iso(ms: Long?) = ms?.let {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(it))
    } ?: ""

    private fun j(s: String?) = if (s == null) "null" else "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        .replace("\r", "\\r").replace("\t", "\\t") + "\""

    data class Summary(val byCategory: Map<ConfidenceCategory, Int>, val byExistence: Map<Existence, Int>, val bySource: Map<String, Int>)

    fun summary(items: List<RecoveredItem>) = Summary(
        items.groupingBy { it.category }.eachCount(),
        items.groupingBy { it.existence }.eachCount(),
        items.groupingBy { it.source.title }.eachCount(),
    )

    fun json(session: ScanSession, items: List<RecoveredItem>, engineVersion: String): String {
        val s = summary(items)
        val sb = StringBuilder()
        sb.append("{\n \"report\":\"Phoenix Recovery scan report\",\n")
        sb.append(" \"engine\":${j(engineVersion)},\n")
        sb.append(" \"session\":{\"id\":${session.id},\"type\":${j(session.type.name)},\"status\":${j(session.status.name)},")
        sb.append("\"source\":${j(session.sourceLabel.ifBlank { session.sourceUri })},\"started\":${j(iso(session.startedAt))},")
        sb.append("\"finished\":${j(iso(session.finishedAt))},\"filesExamined\":${session.filesExamined},\"bytesScanned\":${session.bytesDone},")
        sb.append("\"acquisitionSha256\":${j(session.acquisitionSha256)}},\n")
        sb.append(" \"counts\":{\"byCategory\":{")
        sb.append(s.byCategory.entries.joinToString(",") { "${j(it.key.name)}:${it.value}" })
        sb.append("},\"byExistence\":{")
        sb.append(s.byExistence.entries.joinToString(",") { "${j(it.key.name)}:${it.value}" })
        sb.append("}},\n \"note\":\"Existing hidden/cached files and backups are listed separately and never counted as deleted. No recovery percentage is estimated.\",\n")
        sb.append(" \"items\":[\n")
        items.forEachIndexed { i, it ->
            sb.append("  {\"name\":${j(it.displayName)},\"source\":${j(it.source.name)},\"existence\":${j(it.existence.name)},")
            sb.append("\"classification\":${j(it.classification)},\"category\":${j(it.category.name)},\"integrity\":${j(it.integrity.name)},")
            sb.append("\"format\":${j(it.format.label)},\"sizeBytes\":${it.length},\"width\":${it.width},\"height\":${it.height},")
            sb.append("\"durationMs\":${it.durationMs},\"deepChecked\":${it.deepChecked},\"unitsVerified\":${it.unitsVerified},")
            sb.append("\"unitsExpected\":${it.unitsExpected},\"validation\":${j(it.reasons)},\"validatorDetail\":${j(it.validationDetail)},")
            sb.append("\"originalPath\":${j(it.originalPath)},\"location\":${j(it.locationKey)},\"modified\":${j(iso(it.modifiedAt))},")
            sb.append("\"duplicateGroup\":${it.duplicateGroup ?: "null"},\"restoredTo\":${j(it.restoredUri)},\"restoreVerified\":${it.restoreVerified}}")
            sb.append(if (i < items.size - 1) ",\n" else "\n")
        }
        sb.append(" ]\n}\n")
        return sb.toString()
    }

    fun csv(items: List<RecoveredItem>): String {
        fun c(s: Any?) = "\"" + (s?.toString() ?: "").replace("\"", "\"\"") + "\""
        val sb = StringBuilder("name,source,existence,classification,category,integrity,format,size_bytes,width,height,duration_ms,units_verified,units_expected,validation,original_path,restored_to,restore_verified\n")
        for (it in items) {
            sb.append(listOf(it.displayName, it.source.title, it.existence.title, it.classification, it.category.title, it.integrity.name,
                it.format.label, it.length, it.width, it.height, it.durationMs, it.unitsVerified, it.unitsExpected, it.reasons,
                it.originalPath, it.restoredUri, it.restoreVerified).joinToString(",") { v -> c(v) }).append('\n')
        }
        return sb.toString()
    }

    fun html(session: ScanSession, items: List<RecoveredItem>, engineVersion: String): String {
        fun h(s: String?) = (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val s = summary(items)
        val rows = items.joinToString("") {
            "<tr><td>${h(it.displayName)}</td><td>${h(it.source.title)}</td><td>${h(it.existence.title)}</td><td>${h(it.category.title)}</td>" +
                "<td>${h(it.integrity.name)}</td><td>${h(it.format.label)}</td><td>${it.length}</td><td>${h(it.resolution)}</td><td>${h(it.reasons)}</td></tr>"
        }
        val cats = ConfidenceCategory.entries.joinToString("") { "<li>${h(it.title)}: ${s.byCategory[it] ?: 0}</li>" }
        val ex = Existence.entries.joinToString("") { "<li>${h(it.title)}: ${s.byExistence[it] ?: 0}</li>" }
        return """<!doctype html><html><head><meta charset="utf-8"><title>Phoenix Recovery report #${session.id}</title>
<style>body{font-family:sans-serif;margin:24px;color:#1b1f24}table{border-collapse:collapse;width:100%;font-size:13px}
td,th{border:1px solid #ccd;padding:4px 6px;text-align:left;vertical-align:top}th{background:#f1f3f6}</style></head><body>
<h1>Phoenix Recovery — scan report #${session.id}</h1>
<p>${h(session.type.title)} · ${h(session.sourceLabel.ifBlank { session.sourceUri ?: "this device" })} · started ${h(iso(session.startedAt))} · status ${h(session.status.name)}<br>
Engine ${h(engineVersion)} · ${session.filesExamined} files/candidates examined · ${session.bytesDone} bytes scanned
${session.acquisitionSha256?.let { "<br>Acquired image SHA-256: <code>${h(it)}</code>" } ?: ""}</p>
<h2>By confidence</h2><ul>$cats</ul><h2>By existence</h2><ul>$ex</ul>
<p>Existing hidden/cached files and backups are listed separately and never counted as deleted. No recovery percentage is estimated: categories follow from the validation facts shown per file.</p>
<table><tr><th>Name</th><th>Source</th><th>Existence</th><th>Confidence</th><th>Integrity</th><th>Format</th><th>Bytes</th><th>Resolution</th><th>Validation</th></tr>$rows</table>
</body></html>"""
    }
}
