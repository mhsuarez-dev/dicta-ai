package dev.dictaai.core.stt

import java.util.Locale

object WhisperRepetitionCleaner {
    const val MIN_CONSECUTIVE_REPEATS = 3
    const val MAX_NGRAM_WORDS = 12

    private val WHITESPACE_REGEX = Regex("\\s+")
    private const val PERIPHERAL_PUNCTUATION = ".,;:!?¿¡\"'()[]-…"
    private const val MAX_PASSES = 4

    fun clean(text: String): String {
        if (text.isBlank()) {
            return ""
        }

        var current = text.trim()
        repeat(MAX_PASSES) {
            val cleaned = cleanSinglePass(current)
            if (cleaned == current) {
                return cleaned
            }
            current = cleaned
        }
        return current
    }

    private fun cleanSinglePass(text: String): String {
        val tokens = text.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.size < MIN_CONSECUTIVE_REPEATS) {
            return tokens.joinToString(" ")
        }

        val keys = Array(tokens.size) { idx -> normalizeToken(tokens[idx]) }
        val output = ArrayList<String>(tokens.size)
        var i = 0

        while (i < tokens.size) {
            var matchedN = 0
            var matchedCount = 0

            val maxN = minOf(MAX_NGRAM_WORDS, (tokens.size - i) / MIN_CONSECUTIVE_REPEATS)
            for (n in 1..maxN) {
                if (!hasValidKeys(keys, i, n)) {
                    continue
                }
                var count = 1
                while (i + (count + 1) * n <= tokens.size &&
                    patternMatches(keys, i, i + count * n, n)
                ) {
                    count++
                }
                if (count >= MIN_CONSECUTIVE_REPEATS) {
                    matchedN = n
                    matchedCount = count
                    break
                }
            }

            if (matchedN > 0) {
                for (k in 0 until matchedN) {
                    output.add(tokens[i + k])
                }
                val afterLoop = i + matchedCount * matchedN
                var nextCursor = afterLoop

                if (matchedN > 1 && afterLoop < tokens.size) {
                    val remaining = tokens.size - afterLoop
                    if (remaining < matchedN) {
                        var prefixMatches = true
                        for (k in 0 until remaining) {
                            if (keys[afterLoop + k] != keys[i + k]) {
                                prefixMatches = false
                                break
                            }
                        }
                        if (prefixMatches) {
                            nextCursor = tokens.size
                        }
                    }
                }
                i = nextCursor
            } else {
                output.add(tokens[i])
                i++
            }
        }

        return output.joinToString(" ").trim()
    }

    private fun normalizeToken(token: String): String {
        return token
            .trim { it in PERIPHERAL_PUNCTUATION }
            .lowercase(Locale.ROOT)
    }

    private fun hasValidKeys(keys: Array<String>, start: Int, len: Int): Boolean {
        for (k in 0 until len) {
            if (keys[start + k].isEmpty()) {
                return false
            }
        }
        return true
    }

    private fun patternMatches(
        keys: Array<String>,
        patternStart: Int,
        candidateStart: Int,
        len: Int,
    ): Boolean {
        for (k in 0 until len) {
            if (keys[patternStart + k] != keys[candidateStart + k]) {
                return false
            }
        }
        return true
    }
}
