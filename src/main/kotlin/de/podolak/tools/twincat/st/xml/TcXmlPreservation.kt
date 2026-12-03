package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.TcDutKind
import de.podolak.tools.twincat.st.model.TcPouKind
import org.w3c.dom.Attr
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction

/**
 * Low-level XML preservation and TwinCAT Structured Text classification utilities
 * supporting lossless TwinCAT 3.1 (4024 & 4026) round-tripping.
 */
object TcXmlPreservation {
    const val UTF8_BOM_CHAR: Char = '\uFEFF'
    const val DEFAULT_XML_DECLARATION: String = """<?xml version="1.0" encoding="utf-8"?>"""
    const val CRLF: String = "\r\n"
    const val LF: String = "\n"

    private const val CDATA_START = "<![CDATA["
    private const val CDATA_END = "]]>"
    private const val CDATA_SPLIT_REPLACEMENT = "]]]]><![CDATA[>"

    private val UTF8_BOM_BYTES: ByteArray = byteArrayOf(
        0xEF.toByte(),
        0xBB.toByte(),
        0xBF.toByte(),
    )

    private val XML_DECLARATION_REGEX = Regex("""^\uFEFF?\s*(<\?xml\s[\s\S]*?\?>)""")
    private val IDENTIFIER_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*""")
    private val TYPE_HEADER_REGEX = Regex(
        """^TYPE\s+[A-Za-z_][A-Za-z0-9_]*(?:\s+EXTENDS\s+[A-Za-z_][A-Za-z0-9_.]*)?\s*:\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val QUALIFIED_ONLY_PRAGMA_REGEX = Regex(
        """^\{\s*attribute\s+['"]qualified_only['"]\s*\}$""",
        RegexOption.IGNORE_CASE,
    )

    private val CANONICAL_NODE_ATTR_ORDER = listOf(
        "Version",
        "ProductVersion",
        "Name",
        "Id",
        "Count",
        "SpecialFunc",
    )

    /** Returns a defensive copy of the 3-byte UTF-8 BOM (`0xEF 0xBB 0xBF`). */
    fun utf8BomBytes(): ByteArray = UTF8_BOM_BYTES.copyOf()

    /** Returns `true` if [bytes] begins with a UTF-8 BOM (`0xEF 0xBB 0xBF`). */
    fun hasUtf8Bom(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == UTF8_BOM_BYTES[0] &&
            bytes[1] == UTF8_BOM_BYTES[1] &&
            bytes[2] == UTF8_BOM_BYTES[2]

    /**
     * Decodes UTF-8 [bytes] to a [String], stripping a leading UTF-8 BOM if present,
     * and returns `(decodedText, hasBom)`.
     */
    fun decodeUtf8WithBom(bytes: ByteArray): Pair<String, Boolean> {
        val hasBom = hasUtf8Bom(bytes)
        val text = if (hasBom) {
            String(bytes, UTF8_BOM_BYTES.size, bytes.size - UTF8_BOM_BYTES.size, Charsets.UTF_8)
        } else {
            String(bytes, Charsets.UTF_8)
        }
        return text to hasBom
    }

    /**
     * Strips a leading UTF-8 BOM character (`\uFEFF`) from [text] if present,
     * and returns `(cleanedText, strippedBom)`.
     */
    fun stripLeadingBomChar(text: String): Pair<String, Boolean> =
        if (text.startsWith(UTF8_BOM_CHAR)) {
            text.substring(1) to true
        } else {
            text to false
        }

    /** Encodes [text] as UTF-8, optionally prepending the 3-byte UTF-8 BOM. */
    fun encodeUtf8WithBom(text: String, includeBom: Boolean): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        if (!includeBom) return payload
        val result = ByteArray(UTF8_BOM_BYTES.size + payload.size)
        UTF8_BOM_BYTES.copyInto(result, destinationOffset = 0)
        payload.copyInto(result, destinationOffset = UTF8_BOM_BYTES.size)
        return result
    }

    /**
     * Detects the dominant line ending (`\r\n` vs `\n`) from the first newline in [text],
     * falling back to [defaultLineEnding] when no newline is present.
     */
    fun detectLineEnding(text: String, defaultLineEnding: String = CRLF): String {
        val lfIndex = text.indexOf('\n')
        if (lfIndex == -1) return defaultLineEnding
        return if (lfIndex > 0 && text[lfIndex - 1] == '\r') CRLF else LF
    }

    /** Normalizes all line endings in [text] (`\r\n`, `\r`, `\n`) to [lineEnding]. */
    fun normalizeLineEndings(text: String, lineEnding: String = LF): String {
        if (text.isEmpty()) return text
        val normalizedLf = text.replace(CRLF, LF).replace('\r', '\n')
        return if (lineEnding == LF) normalizedLf else normalizedLf.replace(LF, lineEnding)
    }

    /**
     * Extracts the original `<?xml ...?>` declaration from the start of [xmlText],
     * or returns [defaultDeclaration] if none is present.
     */
    fun extractXmlDeclaration(
        xmlText: String,
        defaultDeclaration: String = DEFAULT_XML_DECLARATION,
    ): String {
        val match = XML_DECLARATION_REGEX.find(xmlText)
        return match?.groupValues?.get(1) ?: defaultDeclaration
    }

    /**
     * Wraps [content] in an XML CDATA section, safely splitting any embedded `]]>` sequences
     * into adjacent CDATA sections (`]]]]><![CDATA[>`).
     */
    fun wrapCdata(content: String): String =
        "$CDATA_START${content.replace(CDATA_END, CDATA_SPLIT_REPLACEMENT)}$CDATA_END"

    /**
     * Unwraps one or more `<![CDATA[...]]>` sections from [raw], seamlessly joining
     * split `]]]]><![CDATA[>` sequences back into literal `]]>`.
     */
    fun unwrapCdata(raw: String): String {
        if (!raw.contains(CDATA_START)) return raw
        val out = StringBuilder(raw.length)
        var pos = 0
        while (pos < raw.length) {
            val start = raw.indexOf(CDATA_START, pos)
            if (start == -1) {
                out.append(raw, pos, raw.length)
                break
            }
            if (start > pos) {
                out.append(raw, pos, start)
            }
            val contentStart = start + CDATA_START.length
            val end = raw.indexOf(CDATA_END, contentStart)
            if (end == -1) {
                out.append(raw, contentStart, raw.length)
                break
            }
            out.append(raw, contentStart, end)
            pos = end + CDATA_END.length
        }
        return out.toString()
    }

    /**
     * Extracts the text payload of a DOM [element] in a CDATA-aware manner.
     *
     * When [element] contains one or more `CDATASection` children and all sibling `Text` nodes
     * are blank formatting whitespace, only the `CDATASection` payloads are concatenated (which
     * naturally reassembles split `]]]]><![CDATA[>` sections and ignores pretty-printed padding).
     * Otherwise, all `Text` and `CDATASection` child nodes are concatenated in document order.
     */
    fun extractElementText(element: Element): String {
        val children = element.childNodes
        var hasCdata = false
        var hasNonBlankText = false

        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                Node.CDATA_SECTION_NODE -> hasCdata = true
                Node.TEXT_NODE -> {
                    if (!child.nodeValue.isNullOrBlank()) {
                        hasNonBlankText = true
                    }
                }
            }
        }

        val sb = StringBuilder()
        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                Node.CDATA_SECTION_NODE -> sb.append(child.nodeValue ?: "")
                Node.TEXT_NODE -> {
                    if (!hasCdata || hasNonBlankText) {
                        sb.append(child.nodeValue ?: "")
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Extracts attributes from a DOM [element] into an order-preserving map,
     * placing any keys listed in [preferredOrder] first and excluding keys in [exclude].
     */
    fun extractAttributes(
        element: Element,
        preferredOrder: List<String> = emptyList(),
        exclude: Set<String> = emptySet(),
    ): Map<String, String> {
        val attrs = element.attributes
        if (attrs == null || attrs.length == 0) return emptyMap()

        val raw = LinkedHashMap<String, String>(attrs.length)
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i) as? Attr ?: continue
            if (attr.name !in exclude) {
                raw[attr.name] = attr.value
            }
        }
        if (preferredOrder.isEmpty() || raw.size <= 1) return raw

        val ordered = LinkedHashMap<String, String>(raw.size)
        for (key in preferredOrder) {
            val value = raw.remove(key)
            if (value != null) {
                ordered[key] = value
            }
        }
        ordered.putAll(raw)
        return ordered
    }

    /**
     * Serializes a DOM [node] (such as `<LineIds>`, `<Folder>`, `<ObjectProperties>`, or custom
     * TwinCAT extension elements) back into a raw XML string without re-indenting and while
     * preserving CDATA sections, comments, and child whitespace.
     */
    fun serializeNode(node: Node): String {
        val sb = StringBuilder()
        appendNode(node, sb)
        return sb.toString()
    }

    /** Escapes XML special characters for use inside a double-quoted XML attribute value. */
    fun escapeXmlAttribute(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\r' -> sb.append("&#13;")
                '\n' -> sb.append("&#10;")
                '\t' -> sb.append("&#9;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Escapes XML special characters for use in XML element text content. */
    fun escapeXmlText(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Classifies a POU `<Declaration>` into [TcPouKind.PROGRAM], [TcPouKind.FUNCTION_BLOCK],
     * [TcPouKind.FUNCTION], or [TcPouKind.UNKNOWN], ignoring leading comments and TwinCAT pragmas.
     */
    fun detectPouKind(declaration: String): TcPouKind {
        val stripped = stripStTrivia(declaration, stripPragmas = true).trimStart()
        val firstToken = IDENTIFIER_REGEX.find(stripped)?.value ?: return TcPouKind.UNKNOWN
        return when (firstToken.uppercase()) {
            "PROGRAM" -> TcPouKind.PROGRAM
            "FUNCTION_BLOCK" -> TcPouKind.FUNCTION_BLOCK
            "FUNCTION" -> TcPouKind.FUNCTION
            else -> TcPouKind.UNKNOWN
        }
    }

    /**
     * Classifies a DUT `<Declaration>` into [TcDutKind.STRUCT], [TcDutKind.ENUM] (both explicit
     * `ENUM` keyword and IEC/TwinCAT parenthesized `(...)` syntax), [TcDutKind.UNION],
     * [TcDutKind.ALIAS], or [TcDutKind.UNKNOWN], ignoring comments and TwinCAT pragmas.
     */
    fun detectDutKind(declaration: String): TcDutKind {
        val stripped = stripStTrivia(declaration, stripPragmas = true).trimStart()
        if (stripped.isEmpty()) return TcDutKind.UNKNOWN

        val headerMatch = TYPE_HEADER_REGEX.find(stripped)
        val body = if (headerMatch != null) {
            stripped.substring(headerMatch.range.last + 1).trimStart()
        } else {
            stripped
        }
        if (body.isEmpty()) return TcDutKind.UNKNOWN

        if (body.startsWith('(')) return TcDutKind.ENUM

        val firstToken = IDENTIFIER_REGEX.find(body)?.value?.uppercase() ?: return TcDutKind.UNKNOWN
        return when (firstToken) {
            "STRUCT" -> TcDutKind.STRUCT
            "UNION" -> TcDutKind.UNION
            "ENUM" -> TcDutKind.ENUM
            "END_TYPE" -> TcDutKind.UNKNOWN
            else -> if (headerMatch != null) TcDutKind.ALIAS else TcDutKind.UNKNOWN
        }
    }

    /**
     * Returns `true` if [declaration] contains an active (non-commented) TwinCAT
     * `{attribute 'qualified_only'}` pragma (matched case-insensitively).
     */
    fun isQualifiedOnly(declaration: String): Boolean {
        val withoutComments = stripStTrivia(declaration, stripPragmas = false)
        return extractPragmas(withoutComments).any { QUALIFIED_ONLY_PRAGMA_REGEX.matches(it) }
    }

    private fun appendNode(node: Node, sb: StringBuilder) {
        when (node.nodeType) {
            Node.ELEMENT_NODE -> {
                val element = node as Element
                sb.append('<').append(element.tagName)
                val attrs = extractAttributes(element, preferredOrder = CANONICAL_NODE_ATTR_ORDER)
                for ((name, value) in attrs) {
                    sb.append(' ').append(name).append("=\"").append(escapeXmlAttribute(value)).append('"')
                }
                val children = element.childNodes
                if (children.length == 0) {
                    sb.append(" />")
                } else {
                    sb.append('>')
                    for (i in 0 until children.length) {
                        appendNode(children.item(i), sb)
                    }
                    sb.append("</").append(element.tagName).append('>')
                }
            }

            Node.TEXT_NODE -> {
                sb.append(escapeXmlText(node.nodeValue ?: ""))
            }

            Node.CDATA_SECTION_NODE -> {
                sb.append(wrapCdata(node.nodeValue ?: ""))
            }

            Node.COMMENT_NODE -> {
                sb.append("<!--").append(node.nodeValue ?: "").append("-->")
            }

            Node.PROCESSING_INSTRUCTION_NODE -> {
                val pi = node as ProcessingInstruction
                sb.append("<?").append(pi.target)
                if (!pi.data.isNullOrEmpty()) {
                    sb.append(' ').append(pi.data)
                }
                sb.append("?>")
            }

            Node.ENTITY_REFERENCE_NODE -> {
                sb.append('&').append(node.nodeName).append(';')
            }

            Node.DOCUMENT_FRAGMENT_NODE -> {
                val children = node.childNodes
                for (i in 0 until children.length) {
                    appendNode(children.item(i), sb)
                }
            }

            Node.DOCUMENT_NODE -> {
                val docElement = (node as Document).documentElement
                if (docElement != null) {
                    appendNode(docElement, sb)
                }
            }
        }
    }

    private fun stripStTrivia(code: String, stripPragmas: Boolean): String {
        val sb = StringBuilder(code.length)
        var i = 0
        val n = code.length

        while (i < n) {
            val c = code[i]
            val next = if (i + 1 < n) code[i + 1] else '\u0000'

            if (c == '\'' || c == '"') {
                val quote = c
                sb.append(c)
                i++
                while (i < n) {
                    val sc = code[i]
                    sb.append(sc)
                    i++
                    if (sc == '$' && i < n) {
                        sb.append(code[i])
                        i++
                    } else if (sc == quote) {
                        break
                    }
                }
                continue
            }

            if (c == '/' && next == '/') {
                sb.append("  ")
                i += 2
                while (i < n && code[i] != '\n' && code[i] != '\r') {
                    sb.append(' ')
                    i++
                }
                continue
            }

            if (c == '(' && next == '*') {
                var depth = 1
                sb.append("  ")
                i += 2
                while (i < n && depth > 0) {
                    val cc = code[i]
                    val cn = if (i + 1 < n) code[i + 1] else '\u0000'
                    if (cc == '(' && cn == '*') {
                        depth++
                        sb.append("  ")
                        i += 2
                    } else if (cc == '*' && cn == ')') {
                        depth--
                        sb.append("  ")
                        i += 2
                    } else {
                        sb.append(if (cc == '\n' || cc == '\r') cc else ' ')
                        i++
                    }
                }
                continue
            }

            if (c == '/' && next == '*') {
                sb.append("  ")
                i += 2
                while (i < n) {
                    val cc = code[i]
                    val cn = if (i + 1 < n) code[i + 1] else '\u0000'
                    if (cc == '*' && cn == '/') {
                        sb.append("  ")
                        i += 2
                        break
                    }
                    sb.append(if (cc == '\n' || cc == '\r') cc else ' ')
                    i++
                }
                continue
            }

            if (stripPragmas && c == '{') {
                sb.append(' ')
                i++
                while (i < n) {
                    val pc = code[i]
                    if (pc == '\'' || pc == '"') {
                        val quote = pc
                        sb.append(' ')
                        i++
                        while (i < n) {
                            val sc = code[i]
                            sb.append(if (sc == '\n' || sc == '\r') sc else ' ')
                            i++
                            if (sc == '$' && i < n) {
                                val esc = code[i]
                                sb.append(if (esc == '\n' || esc == '\r') esc else ' ')
                                i++
                            } else if (sc == quote) {
                                break
                            }
                        }
                    } else if (pc == '}') {
                        sb.append(' ')
                        i++
                        break
                    } else {
                        sb.append(if (pc == '\n' || pc == '\r') pc else ' ')
                        i++
                    }
                }
                continue
            }

            sb.append(c)
            i++
        }

        return sb.toString()
    }

    private fun extractPragmas(codeWithoutComments: String): List<String> {
        val pragmas = mutableListOf<String>()
        var i = 0
        val n = codeWithoutComments.length

        while (i < n) {
            val c = codeWithoutComments[i]
            if (c == '\'' || c == '"') {
                val quote = c
                i++
                while (i < n) {
                    val sc = codeWithoutComments[i]
                    i++
                    if (sc == '$' && i < n) {
                        i++
                    } else if (sc == quote) {
                        break
                    }
                }
                continue
            }

            if (c == '{') {
                val start = i
                i++
                while (i < n) {
                    val pc = codeWithoutComments[i]
                    if (pc == '\'' || pc == '"') {
                        val quote = pc
                        i++
                        while (i < n) {
                            val sc = codeWithoutComments[i]
                            i++
                            if (sc == '$' && i < n) {
                                i++
                            } else if (sc == quote) {
                                break
                            }
                        }
                    } else if (pc == '}') {
                        i++
                        pragmas.add(codeWithoutComments.substring(start, i))
                        break
                    } else {
                        i++
                    }
                }
                continue
            }

            i++
        }

        return pragmas
    }
}
