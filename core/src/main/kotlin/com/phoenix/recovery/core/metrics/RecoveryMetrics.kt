package com.phoenix.recovery.core.metrics

/** Standard retrieval metrics over sets of file identities (e.g. SHA-256 strings). */
data class RecoveryMetrics(
    val truePositives: Int,
    val falsePositives: Int,
    val falseNegatives: Int,
) {
    val precision: Double get() = ratio(truePositives, truePositives + falsePositives)
    val recall: Double get() = ratio(truePositives, truePositives + falseNegatives)
    val f1: Double get() = if (precision + recall == 0.0) 0.0 else 2 * precision * recall / (precision + recall)

    companion object {
        private fun ratio(a: Int, b: Int) = if (b == 0) 0.0 else a.toDouble() / b

        /**
         * @param expected identities that should be recovered (e.g. intact deleted files)
         * @param returned identities of everything returned (duplicates collapse)
         * @param ignorable returned identities that are neither right nor wrong (e.g. live files when
         *        scoring is restricted to deleted ones are counted separately, not as junk)
         */
        fun of(expected: Set<String>, returned: Collection<String>, ignorable: Set<String> = emptySet()): RecoveryMetrics {
            val ret = returned.toSet() - ignorable
            val tp = ret.count { it in expected }
            return RecoveryMetrics(tp, ret.size - tp, expected.size - tp)
        }
    }
}
