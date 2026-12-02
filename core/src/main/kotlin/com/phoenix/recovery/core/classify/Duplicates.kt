package com.phoenix.recovery.core.classify

/**
 * Duplicate detection in three stages so that most files cost no full read:
 * size → hash of the first 64 KiB → full SHA-256. Only files sharing a size are hashed at all.
 */
object Duplicates {
    data class Candidate<K>(val key: K, val size: Long)

    /**
     * @param head returns a hash of the first 64 KiB (or null if unreadable)
     * @param full returns the full-content hash (or null if unreadable)
     * @return groups (size >= 2) of keys with identical content
     */
    fun <K> group(items: List<Candidate<K>>, head: (K) -> String?, full: (K) -> String?): List<List<K>> {
        val out = mutableListOf<List<K>>()
        for ((_, sameSize) in items.filter { it.size > 0 }.groupBy { it.size }) {
            if (sameSize.size < 2) continue
            val byHead = sameSize.mapNotNull { c -> head(c.key)?.let { it to c.key } }.groupBy({ it.first }, { it.second })
            for ((_, sameHead) in byHead) {
                if (sameHead.size < 2) continue
                val byFull = sameHead.mapNotNull { k -> full(k)?.let { it to k } }.groupBy({ it.first }, { it.second })
                byFull.values.filter { it.size >= 2 }.forEach { out += it }
            }
        }
        return out
    }
}
