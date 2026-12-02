package dev.dictaai.history

import dev.dictaai.core.model.DictationEntry
import dev.dictaai.core.repository.DictationHistoryRepository
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class FileDictationHistoryRepository(private val filesDir: File) : DictationHistoryRepository {

    private val lock = Any()
    private val historyDir = File(filesDir, "history")
    private val historyFile = File(historyDir, "dictations.json")
    private val tmpFile = File(historyDir, ".dictations.tmp")
    private val entries = LinkedHashMap<String, DictationEntry>()

    init {
        synchronized(lock) {
            loadFromDiskLocked()
        }
    }

    override fun save(entry: DictationEntry): DictationEntry = synchronized(lock) {
        val updated = LinkedHashMap(entries)
        updated[entry.id] = entry
        writeAtomicLocked(updated.values.toList())
        entries.clear()
        entries.putAll(updated)
        entry
    }

    override fun listAll(): List<DictationEntry> = synchronized(lock) {
        entries.values.sortedByDescending { it.createdAtEpochMs }
    }

    override fun deleteById(id: String): Boolean = synchronized(lock) {
        if (!entries.containsKey(id)) return false
        val updated = LinkedHashMap(entries)
        updated.remove(id)
        writeAtomicLocked(updated.values.toList())
        entries.clear()
        entries.putAll(updated)
        true
    }

    override fun clearAll() = synchronized(lock) {
        writeAtomicLocked(emptyList())
        entries.clear()
    }

    private fun loadFromDiskLocked() {
        entries.clear()
        if (!historyFile.exists() || !historyFile.isFile) return
        val raw = runCatching { historyFile.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val parsed = runCatching { DictationJsonCodec.decode(raw) }.getOrElse { emptyList() }
        for (entry in parsed) {
            entries[entry.id] = entry
        }
    }

    private fun writeAtomicLocked(items: List<DictationEntry>) {
        if (!historyDir.exists() && !historyDir.mkdirs() && !historyDir.isDirectory) {
            throw IOException("No se pudo crear el directorio de historial")
        }
        val ordered = items.sortedByDescending { it.createdAtEpochMs }
        val payload = DictationJsonCodec.encode(ordered)
        try {
            tmpFile.writeText(payload, Charsets.UTF_8)
            if (!moveAtomicWithFallback(tmpFile, historyFile)) {
                throw IOException("No se pudo mover el historial temporal a destino")
            }
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    private fun moveAtomicWithFallback(source: File, target: File): Boolean {
        return try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            moveWithReplaceFallback(source, target)
        } catch (_: UnsupportedOperationException) {
            moveWithReplaceFallback(source, target)
        }
    }

    private fun moveWithReplaceFallback(source: File, target: File): Boolean {
        return try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: UnsupportedOperationException) {
            source.renameTo(target)
        }
    }
}

private object DictationJsonCodec {
    fun encode(entries: List<DictationEntry>): String {
        val sb = StringBuilder()
        sb.append('[')
        entries.forEachIndexed { index, entry ->
            if (index > 0) sb.append(',')
            sb.append('{')
            appendField(sb, "id", entry.id)
            sb.append(',')
            appendField(sb, "finalText", entry.finalText)
            sb.append(',')
            appendField(sb, "engineName", entry.engineName)
            sb.append(',')
            appendField(sb, "languageCode", entry.languageCode)
            sb.append(',')
            appendLongField(sb, "createdAtEpochMs", entry.createdAtEpochMs)
            sb.append(',')
            appendLongField(sb, "updatedAtEpochMs", entry.updatedAtEpochMs)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun appendField(sb: StringBuilder, key: String, value: String) {
        appendJsonString(sb, key)
        sb.append(':')
        appendJsonString(sb, value)
    }

    private fun appendLongField(sb: StringBuilder, key: String, value: Long) {
        appendJsonString(sb, key)
        sb.append(':')
        sb.append(value)
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format(java.util.Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    fun decode(json: String): List<DictationEntry> {
        val parser = JsonParser(json)
        return parser.parseEntries()
    }

    private class JsonParser(private val input: String) {
        private var pos = 0

        fun parseEntries(): List<DictationEntry> {
            skipWhitespace()
            if (pos >= input.length) return emptyList()
            expect('[')
            skipWhitespace()
            val result = mutableListOf<DictationEntry>()
            if (peek() == ']') {
                pos++
                skipWhitespace()
                ensureEnd()
                return result
            }
            while (true) {
                skipWhitespace()
                val obj = parseObject()
                val entry = toEntry(obj)
                if (entry != null) {
                    result.add(entry)
                }
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        break
                    }
                    else -> throw IllegalArgumentException("Se esperaba ',' o ']' en posición $pos")
                }
            }
            skipWhitespace()
            ensureEnd()
            return result
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Se esperaba ',' o '}' en posición $pos")
                }
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            return when (val ch = peek()) {
                '"' -> parseString()
                '{' -> parseObject()
                '[' -> parseArray()
                't' -> {
                    expectLiteral("true")
                    true
                }
                'f' -> {
                    expectLiteral("false")
                    false
                }
                'n' -> {
                    expectLiteral("null")
                    null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Valor JSON inesperado '$ch' en posición $pos")
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Se esperaba ',' o ']' en arreglo en posición $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) throw IllegalArgumentException("Escape truncado")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) throw IllegalArgumentException("Escape unicode truncado")
                                val hex = input.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Escape JSON inválido '\\$esc'")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) {
                            throw IllegalArgumentException("Carácter de control sin escapar en string JSON")
                        }
                        sb.append(ch)
                    }
                }
            }
            throw IllegalArgumentException("String JSON sin cerrar")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            var digits = 0
            while (pos < input.length && input[pos] in '0'..'9') {
                pos++
                digits++
            }
            if (digits == 0) throw IllegalArgumentException("Número inválido en posición $start")
            var isDecimal = false
            if (pos < input.length && input[pos] == '.') {
                isDecimal = true
                pos++
                var fracDigits = 0
                while (pos < input.length && input[pos] in '0'..'9') {
                    pos++
                    fracDigits++
                }
                if (fracDigits == 0) throw IllegalArgumentException("Fracción decimal inválida en $start")
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isDecimal = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                var expDigits = 0
                while (pos < input.length && input[pos] in '0'..'9') {
                    pos++
                    expDigits++
                }
                if (expDigits == 0) throw IllegalArgumentException("Exponente inválido en $start")
            }
            val raw = input.substring(start, pos)
            return if (isDecimal) raw.toDouble() else raw.toLong()
        }

        private fun toEntry(obj: Map<String, Any?>): DictationEntry? {
            val id = obj["id"] as? String ?: return null
            val finalText = obj["finalText"] as? String ?: return null
            val engineName = obj["engineName"] as? String ?: return null
            val languageCode = obj["languageCode"] as? String ?: return null
            val createdAt = (obj["createdAtEpochMs"] as? Number)?.toLong() ?: return null
            val updatedAt = (obj["updatedAtEpochMs"] as? Number)?.toLong() ?: createdAt
            return runCatching {
                DictationEntry(
                    id = id,
                    finalText = finalText,
                    engineName = engineName,
                    languageCode = languageCode,
                    createdAtEpochMs = createdAt,
                    updatedAtEpochMs = updatedAt,
                )
            }.getOrNull()
        }

        private fun expect(expected: Char) {
            if (pos >= input.length || input[pos] != expected) {
                throw IllegalArgumentException("Se esperaba '$expected' en posición $pos")
            }
            pos++
        }

        private fun expectLiteral(literal: String) {
            if (!input.startsWith(literal, pos)) {
                throw IllegalArgumentException("Se esperaba '$literal' en posición $pos")
            }
            pos += literal.length
        }

        private fun skipWhitespace() {
            while (pos < input.length && isWhitespaceChar(input[pos])) {
                pos++
            }
        }

        private fun isWhitespaceChar(ch: Char): Boolean = when (ch) {
            ' ', '\n', '\r', '\t' -> true
            else -> false
        }

        private fun peek(): Char {
            if (pos >= input.length) throw IllegalArgumentException("Fin de JSON inesperado")
            return input[pos]
        }

        private fun ensureEnd() {
            if (pos != input.length) {
                throw IllegalArgumentException("Contenido extra tras JSON en posición $pos")
            }
        }
    }
}
