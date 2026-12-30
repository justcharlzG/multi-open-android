package com.onebitmonochrome.blacksbbox.proxy.core

/**
 * 最小手写 JSON 读写，避免依赖 org.json（纯 JVM 单元测试可跑，Android 上行为也一致）。
 *
 * 解析结果类型：Map<String, Any?>（保持插入序）/ List<Any?> / String / Long / Double / Boolean / null。
 * 只做本模块需要的子集：严格校验语法，非法输入抛 IllegalArgumentException（中文原因）。
 */
internal object MiniJson {

    private const val MAX_DEPTH = 100

    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw IllegalArgumentException("JSON 解析失败：第 ${parser.position} 个字符后有多余内容")
        }
        return value
    }

    /** 把字符串编码为带引号的 JSON 字符串字面量。 */
    fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch < ' ') {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private class Parser(private val text: String) {
        var position: Int = 0
            private set

        fun isAtEnd(): Boolean = position >= text.length

        fun skipWhitespace() {
            while (position < text.length &&
                (text[position] == ' ' || text[position] == '\t' ||
                    text[position] == '\n' || text[position] == '\r')
            ) {
                position++
            }
        }

        private fun fail(reason: String): Nothing =
            throw IllegalArgumentException("JSON 解析失败（第 $position 个字符）：$reason")

        private fun peek(): Char =
            if (position < text.length) text[position] else fail("意外结束")

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail("嵌套层级过深")
            return when (val ch = peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("无法识别的字符 '$ch'")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            position++ // '{'
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                position++
                return result
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("对象键必须是字符串")
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') fail("对象键后缺少 ':'")
                position++
                skipWhitespace()
                result[key] = parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    '}' -> {
                        position++
                        return result
                    }
                    else -> fail("对象成员后应为 ',' 或 '}'")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            position++ // '['
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                position++
                return result
            }
            while (true) {
                skipWhitespace()
                result.add(parseValue(depth + 1))
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    ']' -> {
                        position++
                        return result
                    }
                    else -> fail("数组元素后应为 ',' 或 ']'")
                }
            }
        }

        private fun parseString(): String {
            position++ // 起始引号
            val sb = StringBuilder()
            while (true) {
                if (position >= text.length) fail("字符串未闭合")
                val ch = text[position++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (position >= text.length) fail("转义序列未闭合")
                        when (val esc = text[position++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (position + 4 > text.length) fail("\\u 转义不完整")
                                val hex = text.substring(position, position + 4)
                                val code = hex.toIntOrNull(16) ?: fail("\\u 转义不是十六进制：$hex")
                                // 代理对（surrogate pair）按两个 \u 依次追加即可还原。
                                sb.append(code.toChar())
                                position += 4
                            }
                            else -> fail("非法转义 '\\$esc'")
                        }
                    }
                    else -> {
                        if (ch < ' ') fail("字符串中含未转义的控制字符")
                        sb.append(ch)
                    }
                }
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, position)) fail("无法识别的字面量")
            position += word.length
            return value
        }

        private fun parseNumber(): Any {
            val start = position
            if (peek() == '-') position++
            if (position >= text.length) fail("数字不完整")
            if (text[position] == '0') {
                position++
            } else if (text[position] in '1'..'9') {
                while (position < text.length && text[position] in '0'..'9') position++
            } else {
                fail("数字格式错误")
            }
            var isDouble = false
            if (position < text.length && text[position] == '.') {
                isDouble = true
                position++
                if (position >= text.length || text[position] !in '0'..'9') fail("小数部分缺失")
                while (position < text.length && text[position] in '0'..'9') position++
            }
            if (position < text.length && (text[position] == 'e' || text[position] == 'E')) {
                isDouble = true
                position++
                if (position < text.length && (text[position] == '+' || text[position] == '-')) position++
                if (position >= text.length || text[position] !in '0'..'9') fail("指数部分缺失")
                while (position < text.length && text[position] in '0'..'9') position++
            }
            val raw = text.substring(start, position)
            return if (isDouble) {
                raw.toDoubleOrNull() ?: fail("数字无法解析：$raw")
            } else {
                raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: fail("数字无法解析：$raw")
            }
        }
    }
}
