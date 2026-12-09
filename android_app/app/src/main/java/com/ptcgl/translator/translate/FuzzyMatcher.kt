package com.ptcgl.translator.translate

import kotlin.math.max
import kotlin.math.min

/**
 * 卡名标准化与 Levenshtein 编辑距离模糊匹配工具
 * 解决 OCR 将 'l'/'I'/'1'、'0'/'O'、'é'/'e' 误识的问题
 */
object FuzzyMatcher {

    fun normalizeName(input: String): String {
        return input.lowercase()
            .replace("é", "e")
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun similarity(a: String, b: String): Double {
        val na = normalizeName(a)
        val nb = normalizeName(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val dist = levenshtein(na, nb)
        val maxLen = max(na.length, nb.length)
        return 1.0 - (dist.toDouble() / maxLen.toDouble())
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}
