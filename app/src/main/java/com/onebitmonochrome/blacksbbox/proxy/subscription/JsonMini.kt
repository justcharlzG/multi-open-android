package com.onebitmonochrome.blacksbbox.proxy.subscription

/**
 * 最小 JSON 读写（递归下降），供订阅解析内部使用。
 *
 * 不依赖 org.json（JVM 单元测试中为 stub）与任何第三方库，保证纯 JVM 可跑。
 * 解析结果类型：Map<String, Any?>（LinkedHashMap 保序）、List<Any?>、
 * String、Long、Double、Boolean、null。
 */
internal object JsonMini {

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.parseValue()
        p.skipWs()
        if (!p.atEnd()) throw IllegalArgumentException("JSON 尾部有多余内容（位置 ${p.pos}）")
        return v
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null")
                else if (value == value.toLong().toDouble()) sb.append(value.toLong().toString())
                else sb.append(value.toString())
            }
            is Float -> write(sb, value.toDouble())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, v)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(private val text: String) {
        var pos = 0
            private set

        fun atEnd(): Boolean = pos >= text.length

        fun skipWs() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private fun err(msg: String): IllegalArgumentException =
            IllegalArgumentException("JSON 解析失败：$msg（位置 $pos）")

        fun parseValue(): Any? {
            if (atEnd()) throw err("内容意外结束")
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                else -> if (c == '-' || c.isDigit()) parseNumber() else throw err("意外的字符 '$c'")
            }
        }

        private fun expectLiteral(word: String, value: Any?): Any? {
            if (!text.regionMatches(pos, word, 0, word.length)) throw err("期望 $word")
            pos += word.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (atEnd() || text[pos] != '"') throw err("对象键必须是字符串")
                val key = parseString()
                skipWs()
                if (atEnd() || text[pos] != ':') throw err("对象键后缺少 ':'")
                pos++
                skipWs()
                map[key] = parseValue()
                skipWs()
                if (atEnd()) throw err("对象未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw err("对象中期望 ',' 或 '}'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            skipWs()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseValue())
                skipWs()
                if (atEnd()) throw err("数组未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw err("数组中期望 ',' 或 ']'")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw err("字符串未闭合")
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) throw err("转义序列未完成")
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw err("\\u 转义不完整")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw err("\\u 转义非法：$hex")
                                pos += 4
                                // 处理代理对
                                if (code in 0xD800..0xDBFF && pos + 6 <= text.length &&
                                    text[pos] == '\\' && text[pos + 1] == 'u'
                                ) {
                                    val hex2 = text.substring(pos + 2, pos + 6)
                                    val low = hex2.toIntOrNull(16)
                                    if (low != null && low in 0xDC00..0xDFFF) {
                                        pos += 6
                                        val cp = 0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00)
                                        sb.appendCodePointCompat(cp)
                                    } else {
                                        sb.append(code.toChar())
                                    }
                                } else {
                                    sb.append(code.toChar())
                                }
                            }
                            else -> throw err("非法转义 '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun StringBuilder.appendCodePointCompat(cp: Int) {
            if (cp <= 0xFFFF) {
                append(cp.toChar())
            } else {
                val v = cp - 0x10000
                append((0xD800 + (v shr 10)).toChar())
                append((0xDC00 + (v and 0x3FF)).toChar())
            }
        }

        private fun parseNumber(): Any {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            while (!atEnd() && text[pos].isDigit()) pos++
            var isDouble = false
            if (!atEnd() && text[pos] == '.') {
                isDouble = true
                pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            if (raw.isEmpty() || raw == "-") throw err("数字非法")
            return if (isDouble) {
                raw.toDoubleOrNull() ?: throw err("数字非法：$raw")
            } else {
                raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: throw err("数字非法：$raw")
            }
        }
    }
}
