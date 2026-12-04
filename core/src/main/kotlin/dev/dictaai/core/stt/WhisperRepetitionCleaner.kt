package dev.dictaai.core.stt

import java.text.Normalizer
import java.util.Locale

object WhisperRepetitionCleaner {
    const val MIN_CONSECUTIVE_REPEATS = 3
    const val MAX_NGRAM_WORDS = 12

    private const val MIN_LONG_ECHO_WORDS = 4
    private const val MAX_LONG_ECHO_WORDS = 12
    private const val MAX_INTRA_TOKEN_NGRAM = 4
    private const val MIN_SINGLE_LETTER_REPEAT = 4
    private const val MIN_TWO_LETTER_REPEAT = 4
    private const val MIN_MULTI_LETTER_REPEAT = 3
    private const val MAX_MULTI_LETTER_LEN = 6

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val DATE_REGEX = Regex("^\\d{1,4}[-/]\\d{1,2}[-/]\\d{1,4}$")
    private val THOUSANDS_REGEX = Regex("^\\d{1,3}([.,]\\d{3})+$")
    private const val PERIPHERAL_PUNCTUATION = ".,;:!?¿¡\"'()[]-…"
    private val TOKEN_DELIMITERS = charArrayOf('.', '-', ',', '/', '_')
    private const val MAX_PASSES = 4

    private val FUNCTIONAL_WORDS = setOf(
        "el", "la", "los", "las", "un", "una", "unos", "unas",
        "de", "del", "a", "al", "en", "y", "o", "e", "u",
        "que", "se", "le", "les", "lo", "su", "sus",
        "por", "para", "con", "sin", "me", "te", "nos",
        "the", "a", "an", "of", "to", "in", "on", "and", "or",
    )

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
        val rawTokens = text.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (rawTokens.isEmpty()) {
            return ""
        }

        val tokenCleaned = ArrayList<String>(rawTokens.size)
        for (token in rawTokens) {
            val delimitedCleaned = cleanDelimitedToken(token)
            val gluedCleaned = cleanGluedToken(delimitedCleaned)
            if (gluedCleaned.isNotEmpty()) {
                tokenCleaned.add(gluedCleaned)
            }
        }

        val afterWordNgrams = collapseWordNgrams(tokenCleaned)
        val afterLongEchoes = collapseLongPhraseEchoes(afterWordNgrams)
        return afterLongEchoes.joinToString(" ").trim()
    }

    private fun cleanDelimitedToken(token: String): String {
        if (token.length < 5) {
            return token
        }
        val (leading, core, trailing) = splitPeripheral(token)
        if (core.isEmpty() || !core.any { it in TOKEN_DELIMITERS }) {
            return token
        }
        if (core.contains("..") || DATE_REGEX.matches(core) || THOUSANDS_REGEX.matches(core)) {
            return token
        }

        val parts = ArrayList<String>()
        val delims = ArrayList<Char>()
        var partStart = 0
        for (idx in core.indices) {
            val ch = core[idx]
            if (ch in TOKEN_DELIMITERS) {
                if (idx == partStart) {
                    // Consecutive or leading/trailing delimiter inside core -> preserve untouched
                    return token
                }
                parts.add(core.substring(partStart, idx))
                delims.add(ch)
                partStart = idx + 1
            }
        }
        if (partStart >= core.length) {
            return token
        }
        parts.add(core.substring(partStart))

        if (parts.size < MIN_CONSECUTIVE_REPEATS) {
            return token
        }

        var currentParts: List<String> = parts
        var currentDelims: List<Char> = delims

        repeat(MAX_PASSES) {
            var changed = false
            for (n in 1..MAX_INTRA_TOKEN_NGRAM) {
                if (currentParts.size < n * MIN_CONSECUTIVE_REPEATS) {
                    continue
                }
                val nextParts = ArrayList<String>(currentParts.size)
                val nextDelims = ArrayList<Char>(currentDelims.size)
                var i = 0
                while (i < currentParts.size) {
                    var count = 1
                    while (i + (count + 1) * n <= currentParts.size &&
                        delimitedPatternMatches(currentParts, currentDelims, i, i + count * n, n)
                    ) {
                        count++
                    }

                    val isProtectedNumericGroup = isProtectedNumericPattern(currentParts, i, n)
                    if (count >= MIN_CONSECUTIVE_REPEATS && !isProtectedNumericGroup) {
                        changed = true
                        for (k in 0 until n) {
                            nextParts.add(currentParts[i + k])
                            if (k < n - 1) {
                                nextDelims.add(currentDelims[i + k])
                            }
                        }
                        val afterLoop = i + count * n
                        var nextCursor = afterLoop
                        if (n > 1 && afterLoop < currentParts.size) {
                            val remaining = currentParts.size - afterLoop
                            if (remaining < n) {
                                var prefixMatches = true
                                for (k in 0 until remaining) {
                                    if (!currentParts[afterLoop + k].equals(currentParts[i + k], ignoreCase = true)) {
                                        prefixMatches = false
                                        break
                                    }
                                    if (k < remaining - 1 && currentDelims[afterLoop + k] != currentDelims[i + k]) {
                                        prefixMatches = false
                                        break
                                    }
                                }
                                if (prefixMatches) {
                                    nextCursor = currentParts.size
                                }
                            }
                        }
                        if (nextCursor < currentParts.size) {
                            nextDelims.add(currentDelims[nextCursor - 1])
                        }
                        i = nextCursor
                    } else {
                        nextParts.add(currentParts[i])
                        if (i < currentDelims.size) {
                            nextDelims.add(currentDelims[i])
                        }
                        i++
                    }
                }
                currentParts = nextParts
                currentDelims = nextDelims
            }
            if (!changed) {
                return@repeat
            }
        }

        val rebuilt = StringBuilder(token.length)
        rebuilt.append(leading)
        for (idx in currentParts.indices) {
            rebuilt.append(currentParts[idx])
            if (idx < currentDelims.size) {
                rebuilt.append(currentDelims[idx])
            }
        }
        rebuilt.append(trailing)
        return rebuilt.toString()
    }

    private fun delimitedPatternMatches(
        parts: List<String>,
        delims: List<Char>,
        patternStart: Int,
        candidateStart: Int,
        len: Int,
    ): Boolean {
        for (k in 0 until len) {
            if (!parts[patternStart + k].equals(parts[candidateStart + k], ignoreCase = true)) {
                return false
            }
            if (k < len - 1 && delims[patternStart + k] != delims[candidateStart + k]) {
                return false
            }
        }
        return true
    }

    private fun isProtectedNumericPattern(
        parts: List<String>,
        start: Int,
        len: Int,
    ): Boolean {
        var allDigits = true
        var totalDigits = 0
        var hasThreePlusGroup = false
        for (k in 0 until len) {
            val part = parts[start + k]
            if (part.isEmpty() || !part.all { it.isDigit() }) {
                allDigits = false
                break
            }
            totalDigits += part.length
            if (part.length >= 3) {
                hasThreePlusGroup = true
            }
        }
        return allDigits && (hasThreePlusGroup || totalDigits >= 3)
    }

    private fun cleanGluedToken(token: String): String {
        if (token.length < MIN_SINGLE_LETTER_REPEAT || token.any { it.isDigit() }) {
            return token
        }
        val result = StringBuilder(token.length)
        var i = 0
        while (i < token.length) {
            if (!token[i].isLetter()) {
                result.append(token[i])
                i++
                continue
            }
            var end = i + 1
            while (end < token.length && token[end].isLetter()) {
                end++
            }
            val letterRun = token.substring(i, end)
            result.append(cleanAlphabeticRun(letterRun))
            i = end
        }
        return result.toString()
    }

    private fun cleanAlphabeticRun(word: String): String {
        if (word.length < MIN_SINGLE_LETTER_REPEAT) {
            return word
        }
        var current = word
        repeat(MAX_PASSES) {
            val step1 = collapseSingleLetterRuns(current)
            val step2 = collapseRepeatedSubstrings(step1, patternLen = 2, minRepeats = MIN_TWO_LETTER_REPEAT)
            var step3 = step2
            for (len in 3..MAX_MULTI_LETTER_LEN) {
                step3 = collapseRepeatedSubstrings(step3, patternLen = len, minRepeats = MIN_MULTI_LETTER_REPEAT)
            }
            if (step3 == current) {
                return step3
            }
            current = step3
        }
        return current
    }

    private fun collapseSingleLetterRuns(word: String): String {
        if (word.length < MIN_SINGLE_LETTER_REPEAT) return word
        val out = StringBuilder(word.length)
        var i = 0
        while (i < word.length) {
            val baseChar = word[i]
            val baseLower = baseChar.lowercaseChar()
            var j = i + 1
            while (j < word.length && word[j].lowercaseChar() == baseLower) {
                j++
            }
            val runLen = j - i
            if (runLen >= MIN_SINGLE_LETTER_REPEAT) {
                out.append(baseChar)
            } else {
                out.append(word, i, j)
            }
            i = j
        }
        return out.toString()
    }

    private fun collapseRepeatedSubstrings(
        word: String,
        patternLen: Int,
        minRepeats: Int,
    ): String {
        if (word.length < patternLen * minRepeats) return word
        val out = StringBuilder(word.length)
        var i = 0
        while (i < word.length) {
            if (i + patternLen * minRepeats <= word.length) {
                var count = 1
                while (i + (count + 1) * patternLen <= word.length &&
                    word.regionMatches(i, word, i + count * patternLen, patternLen, ignoreCase = true)
                ) {
                    count++
                }
                if (count >= minRepeats) {
                    out.append(word, i, i + patternLen)
                    i += count * patternLen
                    continue
                }
            }
            out.append(word[i])
            i++
        }
        return out.toString()
    }

    private fun collapseWordNgrams(tokens: List<String>): List<String> {
        if (tokens.size < MIN_CONSECUTIVE_REPEATS) {
            return tokens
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

        return output
    }

    private fun collapseLongPhraseEchoes(tokens: List<String>): List<String> {
        if (tokens.size < MIN_LONG_ECHO_WORDS * 2) {
            return tokens
        }

        val keys = Array(tokens.size) { idx -> normalizeForEchoComparison(tokens[idx]) }
        val output = ArrayList<String>(tokens.size)
        var i = 0

        while (i < tokens.size) {
            var matchedLenA = 0
            var matchedLenB = 0

            val maxLenA = minOf(MAX_LONG_ECHO_WORDS, tokens.size - i - MIN_LONG_ECHO_WORDS)
            loop@ for (lenA in maxLenA downTo MIN_LONG_ECHO_WORDS) {
                if (!hasValidKeys(keys, i, lenA)) {
                    continue
                }
                val candidateLens = intArrayOf(lenA, lenA + 1, lenA - 1)
                for (lenB in candidateLens) {
                    if (lenB !in MIN_LONG_ECHO_WORDS..MAX_LONG_ECHO_WORDS) continue
                    if (i + lenA + lenB > tokens.size) continue
                    if (!hasValidKeys(keys, i + lenA, lenB)) continue

                    if (isEchoPairMatch(keys, i, lenA, i + lenA, lenB)) {
                        matchedLenA = lenA
                        matchedLenB = lenB
                        break@loop
                    }
                }
            }

            if (matchedLenA > 0) {
                val spanAStart = i
                val spanBStart = i + matchedLenA
                val keepB = matchedLenB > matchedLenA
                val keptStart = if (keepB) spanBStart else spanAStart
                val keptLen = if (keepB) matchedLenB else matchedLenA
                val otherLast = tokens[if (keepB) spanAStart + matchedLenA - 1 else spanBStart + matchedLenB - 1]
                val keptLast = tokens[keptStart + keptLen - 1]

                val keptSlice = ArrayList<String>(keptLen)
                for (k in 0 until keptLen) {
                    keptSlice.add(tokens[keptStart + k])
                }

                if (keepB) {
                    keptSlice[0] = transferInitialCapitalization(tokens[spanAStart], keptSlice[0])
                }

                if (punctuationRank(otherLast) > punctuationRank(keptLast)) {
                    keptSlice[keptLen - 1] = replaceTrailingPunctuation(keptLast, otherLast)
                }

                output.addAll(keptSlice)
                i += matchedLenA + matchedLenB
            } else {
                output.add(tokens[i])
                i++
            }
        }

        return output
    }

    private fun isEchoPairMatch(
        keys: Array<String>,
        startA: Int,
        lenA: Int,
        startB: Int,
        lenB: Int,
    ): Boolean {
        if (lenA == lenB) {
            return patternMatches(keys, startA, startB, lenA)
        }
        val shorterStart: Int
        val shorterLen: Int
        val longerStart: Int
        val longerLen: Int
        if (lenA < lenB) {
            shorterStart = startA
            shorterLen = lenA
            longerStart = startB
            longerLen = lenB
        } else {
            shorterStart = startB
            shorterLen = lenB
            longerStart = startA
            longerLen = lenA
        }

        if (longerLen - shorterLen != 1) return false
        if (keys[shorterStart] != keys[longerStart]) return false
        if (keys[shorterStart + shorterLen - 1] != keys[longerStart + longerLen - 1]) return false

        var mismatchIdx = -1
        for (k in 0 until shorterLen) {
            if (keys[shorterStart + k] != keys[longerStart + k]) {
                mismatchIdx = k
                break
            }
        }
        if (mismatchIdx <= 0) {
            return false
        }

        val skippedWord = keys[longerStart + mismatchIdx]
        if (skippedWord !in FUNCTIONAL_WORDS) {
            return false
        }

        for (k in mismatchIdx until shorterLen) {
            if (keys[shorterStart + k] != keys[longerStart + k + 1]) {
                return false
            }
        }
        return true
    }

    private fun splitPeripheral(token: String): Triple<String, String, String> {
        var start = 0
        while (start < token.length && token[start] in PERIPHERAL_PUNCTUATION) {
            start++
        }
        var end = token.length
        while (end > start && token[end - 1] in PERIPHERAL_PUNCTUATION) {
            end--
        }
        return Triple(
            token.substring(0, start),
            token.substring(start, end),
            token.substring(end),
        )
    }

    private fun punctuationRank(token: String): Int {
        val (_, _, trailing) = splitPeripheral(token)
        if (trailing.isEmpty()) return 0
        val last = trailing.last()
        return when (last) {
            '.', '!', '?', '…' -> 2
            ',', ';', ':' -> 1
            else -> 0
        }
    }

    private fun replaceTrailingPunctuation(targetToken: String, sourceToken: String): String {
        val (tLead, tCore, _) = splitPeripheral(targetToken)
        val (_, _, sTrail) = splitPeripheral(sourceToken)
        return "$tLead$tCore$sTrail"
    }

    private fun transferInitialCapitalization(sourceToken: String, targetToken: String): String {
        val (sLead, sCore, _) = splitPeripheral(sourceToken)
        val (tLead, tCore, tTrail) = splitPeripheral(targetToken)
        if (sLead.isNotEmpty() || tLead.isNotEmpty() || sCore.isEmpty() || tCore.isEmpty()) {
            return targetToken
        }
        if (sCore[0].isUpperCase() && tCore[0].isLowerCase()) {
            return tCore[0].uppercaseChar() + tCore.substring(1) + tTrail
        }
        return targetToken
    }

    private fun normalizeToken(token: String): String {
        return token
            .trim { it in PERIPHERAL_PUNCTUATION }
            .lowercase(Locale.ROOT)
    }

    private fun normalizeForEchoComparison(token: String): String {
        val trimmed = normalizeToken(token)
        if (trimmed.isEmpty()) return ""
        val decomposed = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        return COMBINING_MARKS_REGEX.replace(decomposed, "")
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

