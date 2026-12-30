package com.onebitmonochrome.blacksbbox.proxy.subscription

/**
 * Clash YAML 子集解析：只抽取顶层 proxies 段，支持块式映射/列表、
 * 单行 flow 映射 {..} / flow 列表 [..]、引号字符串、注释。
 * 不引入第三方 YAML 依赖；锚点、多行字符串等高级特性不支持。
 */
internal object YamlMini {

    private data class Line(val indent: Int, val content: String)

    /** 返回 proxies 列表（元素通常为 Map），找不到 proxies 段返回 null。 */
    fun extractProxies(text: String): List<Any?>? {
        val rawLines = text.lines()
        var start = -1
        var inlineValue: String? = null
        for (i in rawLines.indices) {
            val line = rawLines[i]
            val m = Regex("""^(proxies|Proxy)\s*:\s*(.*)$""").find(line) ?: continue
            start = i
            inlineValue = stripComment(m.groupValues[2]).trim()
            break
        }
        if (start < 0) return null
        if (!inlineValue.isNullOrEmpty()) {
            // proxies: [{...}, {...}] 单行 flow 写法（可能跨行，拼到括号平衡为止）
            var joined = inlineValue
            var i = start + 1
            while (!flowBalanced(joined) && i < rawLines.size) {
                joined += " " + rawLines[i].trim()
                i++
            }
            val v = FlowParser(joined).parseValue()
            return v as? List<Any?> ?: emptyList()
        }

        val lines = ArrayList<Line>()
        for (i in start + 1 until rawLines.size) {
            val raw = rawLines[i].replace("\t", "  ")
            val content = stripComment(raw).trimEnd()
            if (content.isBlank()) continue
            val indent = content.length - content.trimStart().length
            val trimmed = content.trim()
            if (indent == 0 && !trimmed.startsWith("-")) break // 下一个顶层键，段结束
            lines.add(Line(indent, trimmed))
        }
        if (lines.isEmpty()) return emptyList()
        val merged = mergeFlowLines(lines)
        val cursor = Cursor(merged)
        val value = cursor.parseBlock(merged[0].indent)
        return value as? List<Any?> ?: emptyList()
    }

    /** flow 映射跨行时把后续行拼上来，直到括号平衡。 */
    private fun mergeFlowLines(lines: List<Line>): MutableList<Line> {
        val out = ArrayList<Line>()
        var i = 0
        while (i < lines.size) {
            var line = lines[i]
            while (!flowBalanced(line.content) && i + 1 < lines.size) {
                i++
                line = Line(line.indent, line.content + " " + lines[i].content)
            }
            out.add(line)
            i++
        }
        return out
    }

    private fun flowBalanced(s: String): Boolean {
        var depth = 0
        var quote: Char? = null
        for (c in s) {
            if (quote != null) {
                if (c == quote) quote = null
            } else when (c) {
                '\'', '"' -> quote = c
                '{', '[' -> depth++
                '}', ']' -> depth--
            }
        }
        return depth <= 0
    }

    /** 去掉引号外的 # 注释。 */
    private fun stripComment(s: String): String {
        var quote: Char? = null
        for (i in s.indices) {
            val c = s[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else when (c) {
                '\'', '"' -> quote = c
                '#' -> if (i == 0 || s[i - 1] == ' ' || s[i - 1] == '\t') return s.substring(0, i)
            }
        }
        return s
    }

    private class Cursor(private val lines: MutableList<Line>) {
        private var idx = 0

        fun parseBlock(indent: Int): Any? {
            if (idx >= lines.size) return null
            val first = lines[idx]
            return if (isDash(first.content)) parseList(indent) else parseMap(indent)
        }

        private fun isDash(content: String): Boolean =
            content == "-" || content.startsWith("- ")

        private fun parseList(indent: Int): List<Any?> {
            val list = ArrayList<Any?>()
            while (idx < lines.size) {
                val line = lines[idx]
                if (line.indent != indent || !isDash(line.content)) break
                val rest = line.content.removePrefix("-").trim()
                when {
                    rest.isEmpty() -> {
                        idx++
                        list.add(
                            if (idx < lines.size && lines[idx].indent > indent)
                                parseBlock(lines[idx].indent)
                            else null
                        )
                    }
                    rest.startsWith("{") || rest.startsWith("[") ||
                        rest.startsWith("\"") || rest.startsWith("'") ||
                        !looksLikeMapEntry(rest) -> {
                        idx++
                        list.add(FlowParser(rest).parseValue())
                    }
                    else -> {
                        // "- name: x" 把本行改写成虚拟映射行，后续更深缩进的行同属该映射
                        lines[idx] = Line(indent + 2, rest)
                        list.add(parseMap(indent + 2))
                    }
                }
            }
            return list
        }

        private fun parseMap(indent: Int): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            while (idx < lines.size) {
                val line = lines[idx]
                if (line.indent != indent || isDash(line.content)) break
                val (key, valueText) = splitKeyValue(line.content) ?: break
                idx++
                map[key] = when {
                    valueText.isNotEmpty() -> FlowParser(valueText).parseValue()
                    idx < lines.size && lines[idx].indent > indent ->
                        parseBlock(lines[idx].indent)
                    // YAML 允许序列与键同缩进：alpn:\n- h2
                    idx < lines.size && lines[idx].indent == indent &&
                        isDash(lines[idx].content) -> parseList(indent)
                    else -> null
                }
            }
            return map
        }

        private fun looksLikeMapEntry(s: String): Boolean = splitKeyValue(s) != null

        /** 拆 "key: value" / "key:"；冒号后必须跟空格或行尾，避免误拆 URL/IPv6。 */
        private fun splitKeyValue(s: String): Pair<String, String>? {
            var quote: Char? = null
            for (i in s.indices) {
                val c = s[i]
                if (quote != null) {
                    if (c == quote) quote = null
                    continue
                }
                when (c) {
                    '\'', '"' -> quote = c
                    ':' -> {
                        if (i == s.length - 1) {
                            return unquote(s.substring(0, i).trim()) to ""
                        }
                        if (s[i + 1] == ' ') {
                            return unquote(s.substring(0, i).trim()) to
                                s.substring(i + 2).trim()
                        }
                    }
                }
            }
            return null
        }
    }

    internal fun unquote(s: String): String {
        if (s.length >= 2 && s.first() == '\'' && s.last() == '\'') {
            return s.substring(1, s.length - 1).replace("''", "'")
        }
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') {
            return unescapeDoubleQuoted(s.substring(1, s.length - 1))
        }
        return s
    }

    private fun unescapeDoubleQuoted(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val e = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(e); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** flow 值与标量解析：{k: v}、[a, b]、引号串、bool/int/null/纯文本。 */
    private class FlowParser(private val text: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= text.length) return null
            return when (text[pos]) {
                '{' -> parseFlowMap()
                '[' -> parseFlowList()
                '\'', '"' -> parseQuoted()
                else -> scalar(readPlain())
            }
        }

        private fun skipWs() {
            while (pos < text.length && text[pos] == ' ') pos++
        }

        private fun parseFlowMap(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWs()
                val key = if (pos < text.length && (text[pos] == '\'' || text[pos] == '"')) {
                    parseQuoted()
                } else {
                    readUntil(':').trim()
                }
                skipWs()
                if (pos < text.length && text[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == '}') pos++
                break
            }
            return map
        }

        private fun parseFlowList(): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(parseValue())
                skipWs()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == ']') pos++
                break
            }
            return list
        }

        private fun parseQuoted(): String {
            val quote = text[pos]
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos]
                if (c == quote) {
                    // 单引号内 '' 表示一个单引号
                    if (quote == '\'' && pos + 1 < text.length && text[pos + 1] == '\'') {
                        sb.append('\'')
                        pos += 2
                        continue
                    }
                    pos++
                    break
                }
                if (quote == '"' && c == '\\' && pos + 1 < text.length) {
                    sb.append(c).append(text[pos + 1])
                    pos += 2
                    continue
                }
                sb.append(c)
                pos++
            }
            val raw = sb.toString()
            return if (quote == '"') unescapeDoubleQuoted(raw) else raw
        }

        private fun readUntil(delim: Char): String {
            val start = pos
            while (pos < text.length && text[pos] != delim) pos++
            return text.substring(start, pos)
        }

        private fun readPlain(): String {
            val start = pos
            while (pos < text.length && text[pos] !in ",}]") pos++
            return text.substring(start, pos).trim()
        }

        private fun scalar(s: String): Any? = when {
            s.isEmpty() || s == "~" || s.equals("null", true) -> null
            s.equals("true", true) || s.equals("yes", true) -> true
            s.equals("false", true) || s.equals("no", true) -> false
            else -> s.toLongOrNull() ?: s.toDoubleOrNull()?.takeIf {
                // 避免把 1.2.3 之类版本号误判为数字（toDoubleOrNull 本身会拒绝），
                // 同时纯数字字符串端口等按数字处理即可
                s.any { ch -> ch.isDigit() }
            } ?: s
        }
    }
}
