// A small JSON reader and writer for the two places the kit needs JSON (the GitHub release list in Releases.kt and the
// sync manifest in Card.kt).  Swift gets these from Foundation (JSONSerialization, JSONEncoder / JSONDecoder); the
// kit has no JSON library dependency, so this is the Kotlin side of that, with no counterpart Swift file.
//
// Values read: Map<String, Any?> (objects, in document order), List<Any?>, String, Long (an integer), Double, Boolean,
// null.  The writer takes the same types and prints what JSONEncoder prints with .prettyPrinted and .sortedKeys.

package io.github.zombu4.meter121.kit

class JsonException(message: String) : Exception(message)

object Json {
    /** Parse a complete JSON document (RFC 8259); JsonException when it is not one. */
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWhite()
        val v = p.value()
        p.skipWhite()
        if (p.pos != text.length) throw JsonException("JSON: unexpected text after the value at ${p.pos}")
        return v
    }

    private class Parser(val s: String) {
        var pos = 0

        fun skipWhite() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        fun fail(what: String): Nothing = throw JsonException("JSON: $what at $pos")

        fun value(): Any? {
            if (pos >= s.length) fail("unexpected end")
            return when (s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> num()
            }
        }

        fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) fail("bad literal")
            pos += word.length
            return v
        }

        fun obj(): Map<String, Any?> {
            pos++
            val m = LinkedHashMap<String, Any?>()
            skipWhite()
            if (pos < s.length && s[pos] == '}') { pos++; return m }
            while (true) {
                skipWhite()
                if (pos >= s.length || s[pos] != '"') fail("object key expected")
                val k = str()
                skipWhite()
                if (pos >= s.length || s[pos] != ':') fail("':' expected")
                pos++
                skipWhite()
                m[k] = value()
                skipWhite()
                if (pos >= s.length) fail("unexpected end")
                if (s[pos] == ',') { pos++; continue }
                if (s[pos] == '}') { pos++; return m }
                fail("',' or '}' expected")
            }
        }

        fun arr(): List<Any?> {
            pos++
            val l = ArrayList<Any?>()
            skipWhite()
            if (pos < s.length && s[pos] == ']') { pos++; return l }
            while (true) {
                skipWhite()
                l.add(value())
                skipWhite()
                if (pos >= s.length) fail("unexpected end")
                if (s[pos] == ',') { pos++; continue }
                if (s[pos] == ']') { pos++; return l }
                fail("',' or ']' expected")
            }
        }

        fun str(): String {
            pos++
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) fail("unterminated string")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("bad \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: fail("bad \\u escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("bad escape \\$e")
                        }
                    }
                    c < ' ' -> fail("control character in a string")
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Any {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            val digitsStart = pos
            while (pos < s.length && s[pos] in '0'..'9') pos++
            if (pos == digitsStart) fail("value expected")
            if (s[digitsStart] == '0' && pos - digitsStart > 1) fail("leading zero")
            var isInt = true
            if (pos < s.length && s[pos] == '.') {
                isInt = false
                pos++
                val f = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == f) fail("digits expected after '.'")
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isInt = false
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                val f = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == f) fail("digits expected in the exponent")
            }
            val t = s.substring(start, pos)
            return if (isInt) (t.toLongOrNull() ?: t.toDouble()) else t.toDouble()
        }
    }

    /** JSON text as JSONEncoder prints it with .prettyPrinted and .sortedKeys: two-space indent, " : " after a key. */
    fun encodePretty(v: Any?): String {
        val sb = StringBuilder()
        write(sb, v, 0)
        return sb.toString()
    }

    private fun indent(sb: StringBuilder, level: Int) {
        for (i in 0 until level) sb.append("  ")
    }

    private fun write(sb: StringBuilder, v: Any?, level: Int) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long -> sb.append(v.toString())
            is Double -> sb.append(v.toString())
            is String -> quote(sb, v)
            is Map<*, *> -> {
                if (v.isEmpty()) {
                    sb.append("{\n\n")
                    indent(sb, level)
                    sb.append("}")
                    return
                }
                sb.append("{\n")
                val keys = v.keys.map { it as String }.sorted()
                for ((i, k) in keys.withIndex()) {
                    indent(sb, level + 1)
                    quote(sb, k)
                    sb.append(" : ")
                    write(sb, v[k], level + 1)
                    sb.append(if (i < keys.size - 1) ",\n" else "\n")
                }
                indent(sb, level)
                sb.append("}")
            }
            is List<*> -> {
                if (v.isEmpty()) {
                    sb.append("[\n\n")
                    indent(sb, level)
                    sb.append("]")
                    return
                }
                sb.append("[\n")
                for ((i, e) in v.withIndex()) {
                    indent(sb, level + 1)
                    write(sb, e, level + 1)
                    sb.append(if (i < v.size - 1) ",\n" else "\n")
                }
                indent(sb, level)
                sb.append("]")
            }
            else -> throw JsonException("JSON: cannot write a ${v::class.simpleName}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '/' -> sb.append("\\/")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c < ' ' -> sb.append(fmt("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }
}
