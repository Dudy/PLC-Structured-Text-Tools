package de.podolak.tools.twincat.st.compiler.xae

import de.podolak.tools.twincat.st.compiler.XaeBridgeResponse
import de.podolak.tools.twincat.st.compiler.XaeBridgeStatus
import de.podolak.tools.twincat.st.compiler.XaeErrorItem

/**
 * Outbound JSON-Lines command envelope sent to the persistent TwinCAT XAE PowerShell bridge worker.
 */
data class XaeBridgeRequest(
    val command: String,
    val params: Map<String, Any?> = emptyMap(),
)

/**
 * Inbound JSON-Lines message received from the persistent TwinCAT XAE PowerShell bridge worker.
 */
sealed interface XaeBridgeWireMessage {
    /**
     * Streaming progress or diagnostic log line emitted while a command is executing.
     */
    data class LogEvent(val message: String) : XaeBridgeWireMessage

    /**
     * Final command result terminating the current request/response exchange.
     */
    data class ResponseEvent(val response: XaeBridgeResponse) : XaeBridgeWireMessage
}

/**
 * Thrown when a JSON-Lines payload on the TwinCAT XAE bridge wire violates the protocol grammar or schema.
 */
class XaeBridgeProtocolException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Zero-dependency JSON-Lines encoder/decoder and status converter for the TwinCAT 3.1.4026 XAE
 * Automation Bridge protocol.
 */
object XaeBridgeProtocol {
    const val TYPE_LOG: String = "log"
    const val TYPE_RESPONSE: String = "response"

    private const val MAX_NESTING_DEPTH: Int = 128

    /**
     * Encodes an [XaeBridgeRequest] as a single-line RFC 8259 JSON object without embedded newlines.
     */
    fun encodeRequest(request: XaeBridgeRequest): String {
        val envelope = LinkedHashMap<String, Any?>(2)
        envelope["command"] = request.command
        envelope["params"] = request.params
        return encodeJsonValue(envelope)
    }

    /**
     * Encodes a streaming [XaeBridgeWireMessage.LogEvent] as a single-line JSON object.
     */
    fun encodeLogEvent(message: String): String {
        val envelope = LinkedHashMap<String, Any?>(2)
        envelope["type"] = TYPE_LOG
        envelope["message"] = message
        return encodeJsonValue(envelope)
    }

    /**
     * Encodes an [XaeBridgeResponse] as a single-line `{"type":"response",...}` JSON object.
     */
    fun encodeResponse(response: XaeBridgeResponse): String {
        val envelope = LinkedHashMap<String, Any?>(7)
        envelope["type"] = TYPE_RESPONSE
        envelope["ok"] = response.ok
        envelope["command"] = response.command
        envelope["message"] = response.message
        envelope["exitCode"] = response.exitCode
        envelope["errors"] = response.errors.map { item ->
            val errMap = LinkedHashMap<String, Any?>(7)
            errMap["level"] = item.level
            errMap["code"] = item.code
            errMap["description"] = item.description
            errMap["fileName"] = item.fileName
            errMap["line"] = item.line
            errMap["column"] = item.column
            errMap["project"] = item.project
            errMap
        }
        envelope["data"] = response.data
        return encodeJsonValue(envelope)
    }

    /**
     * Decodes a single JSON line from the XAE bridge worker into either a [XaeBridgeWireMessage.LogEvent]
     * or a [XaeBridgeWireMessage.ResponseEvent].
     */
    fun decodeWireMessage(jsonLine: String): XaeBridgeWireMessage {
        val root = parseJsonNode(jsonLine)
        if (root !is JsonNode.ObjectNode) {
            throw XaeBridgeProtocolException("Expected top-level JSON object for wire message.")
        }

        val typeValue = root.fields["type"]?.asNullableString()?.lowercase()
        return when (typeValue) {
            TYPE_LOG -> {
                val msg = root.fields["message"]?.asNullableString().orEmpty()
                XaeBridgeWireMessage.LogEvent(message = msg)
            }

            TYPE_RESPONSE -> {
                XaeBridgeWireMessage.ResponseEvent(response = decodeResponseObject(root))
            }

            null -> {
                if ("ok" in root.fields) {
                    XaeBridgeWireMessage.ResponseEvent(response = decodeResponseObject(root))
                } else {
                    throw XaeBridgeProtocolException("Missing 'type' field in wire message.")
                }
            }

            else -> {
                throw XaeBridgeProtocolException("Unsupported wire message type: '$typeValue'.")
            }
        }
    }

    /**
     * Converts a bridge `status` (or connection-bearing) [XaeBridgeResponse] into an [XaeBridgeStatus].
     */
    fun toBridgeStatus(response: XaeBridgeResponse): XaeBridgeStatus {
        val data = response.data
        val connected = data["connected"]?.trim()?.equals("true", ignoreCase = true) ?: false
        val rawMode = data["mode"]?.trim()?.takeIf { it.isNotEmpty() }
        val mode = when {
            rawMode != null -> rawMode
            !response.ok -> "ERROR"
            connected -> "CONNECTED"
            else -> "DISCONNECTED"
        }
        val dteProgId = data["dteProgId"]?.trim()?.takeIf { it.isNotEmpty() }
        val solutionOpen = data["solutionOpen"]?.trim()?.takeIf { it.isNotEmpty() }
        val elevationWarning = data["elevationWarning"]?.trim()?.takeIf { it.isNotEmpty() }
        val lastError = data["lastError"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (!response.ok) response.message.trim().takeIf { it.isNotEmpty() } else null

        return XaeBridgeStatus(
            connected = connected,
            mode = mode,
            dteProgId = dteProgId,
            solutionOpen = solutionOpen,
            elevationWarning = elevationWarning,
            lastError = lastError,
        )
    }

    /**
     * Serializes an arbitrary Kotlin value (`null`, `Boolean`, `Number`, `String`, `Enum`, `Map`,
     * `Iterable`, `Array`) into compact RFC 8259 JSON.
     */
    fun encodeJsonValue(value: Any?): String {
        val sb = StringBuilder(128)
        appendJsonValue(sb, value, depth = 0)
        return sb.toString()
    }

    /**
     * Parses a JSON document into standard Kotlin primitives (`null`, `Boolean`, `Long`, `Double`,
     * `String`, `List<Any?>`, `Map<String, Any?>`).
     */
    fun decodeJsonValue(json: String): Any? = parseJsonNode(json).toKotlinValue()

    private fun decodeResponseObject(obj: JsonNode.ObjectNode): XaeBridgeResponse {
        val fields = obj.fields
        val ok = fields["ok"]?.asBooleanOrNull() ?: false
        val command = fields["command"]?.asNullableString().orEmpty()
        val message = fields["message"]?.asNullableString().orEmpty()
        val exitCode = fields["exitCode"]?.asIntOrNull() ?: if (ok) 0 else 1

        val errors = when (val errNode = fields["errors"]) {
            null, JsonNode.NullNode -> emptyList()
            is JsonNode.ArrayNode -> errNode.items.map { decodeErrorItem(it) }
            is JsonNode.ObjectNode -> listOf(decodeErrorItem(errNode))
            else -> throw XaeBridgeProtocolException("Field 'errors' must be a JSON array.")
        }

        val data = when (val dataNode = fields["data"]) {
            null, JsonNode.NullNode -> emptyMap()
            is JsonNode.ObjectNode -> {
                val map = LinkedHashMap<String, String>(dataNode.fields.size)
                for ((k, v) in dataNode.fields) {
                    val strVal = v.asDataMapStringOrNull()
                    if (strVal != null) {
                        map[k] = strVal
                    }
                }
                map
            }
            else -> throw XaeBridgeProtocolException("Field 'data' must be a JSON object.")
        }

        return XaeBridgeResponse(
            ok = ok,
            command = command,
            message = message,
            exitCode = exitCode,
            errors = errors,
            data = data,
        )
    }

    private fun decodeErrorItem(node: JsonNode): XaeErrorItem {
        if (node !is JsonNode.ObjectNode) {
            throw XaeBridgeProtocolException("Each entry in 'errors' must be a JSON object.")
        }
        val fields = node.fields
        val level = fields["level"]?.asNullableString()?.trim()?.takeIf { it.isNotEmpty() }?.uppercase() ?: "ERROR"
        val code = fields["code"]?.asNullableString()?.trim()?.takeIf { it.isNotEmpty() }
        val description = fields["description"]?.asNullableString().orEmpty()
        val fileName = fields["fileName"]?.asNullableString()?.trim()?.takeIf { it.isNotEmpty() }
        val line = fields["line"]?.asIntOrNull()
        val column = fields["column"]?.asIntOrNull()
        val project = fields["project"]?.asNullableString()?.trim()?.takeIf { it.isNotEmpty() }

        return XaeErrorItem(
            level = level,
            code = code,
            description = description,
            fileName = fileName,
            line = line,
            column = column,
            project = project,
        )
    }

    private fun appendJsonValue(sb: StringBuilder, value: Any?, depth: Int) {
        if (depth > MAX_NESTING_DEPTH) {
            throw XaeBridgeProtocolException("JSON encoding exceeded maximum nesting depth ($MAX_NESTING_DEPTH).")
        }
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Byte, is Short, is Int, is Long -> sb.append(value.toString())
            is Double -> {
                if (!value.isFinite()) {
                    throw XaeBridgeProtocolException("Cannot encode non-finite Double value: $value")
                }
                sb.append(value.toString())
            }
            is Float -> {
                if (!value.isFinite()) {
                    throw XaeBridgeProtocolException("Cannot encode non-finite Float value: $value")
                }
                sb.append(value.toString())
            }
            is Number -> sb.append(value.toString())
            is Enum<*> -> appendJsonString(sb, value.name)
            is CharSequence -> appendJsonString(sb, value.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJsonString(sb, k?.toString() ?: "null")
                    sb.append(':')
                    appendJsonValue(sb, v, depth + 1)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (elem in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJsonValue(sb, elem, depth + 1)
                }
                sb.append(']')
            }
            is Array<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    appendJsonValue(sb, value[i], depth + 1)
                }
                sb.append(']')
            }
            else -> appendJsonString(sb, value.toString())
        }
    }

    private fun appendJsonString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (i in text.indices) {
            val ch = text[i]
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
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private fun parseJsonNode(input: String): JsonNode {
        val cleaned = if (input.isNotEmpty() && input[0] == '\uFEFF') input.substring(1) else input
        val parser = JsonParser(cleaned)
        return parser.parseRoot()
    }

    private sealed interface JsonNode {
        fun toKotlinValue(): Any?

        fun asNullableString(): String? = when (this) {
            NullNode -> null
            is StringNode -> value
            is BoolNode -> value.toString()
            is NumberNode -> raw
            is ObjectNode, is ArrayNode -> null
        }

        fun asDataMapStringOrNull(): String? = when (this) {
            NullNode -> null
            is StringNode -> value
            is BoolNode -> value.toString()
            is NumberNode -> raw
            is ObjectNode, is ArrayNode -> encodeJsonValue(toKotlinValue())
        }

        fun asBooleanOrNull(): Boolean? = when (this) {
            is BoolNode -> value
            is StringNode -> when {
                value.equals("true", ignoreCase = true) -> true
                value.equals("false", ignoreCase = true) -> false
                else -> null
            }
            else -> null
        }

        fun asIntOrNull(): Int? = when (this) {
            is NumberNode -> longValue?.toInt() ?: doubleValue.toInt()
            is StringNode -> value.trim().toIntOrNull()
            else -> null
        }

        data class ObjectNode(val fields: Map<String, JsonNode>) : JsonNode {
            override fun toKotlinValue(): Map<String, Any?> {
                val map = LinkedHashMap<String, Any?>(fields.size)
                for ((k, v) in fields) {
                    map[k] = v.toKotlinValue()
                }
                return map
            }
        }

        data class ArrayNode(val items: List<JsonNode>) : JsonNode {
            override fun toKotlinValue(): List<Any?> = items.map { it.toKotlinValue() }
        }

        data class StringNode(val value: String) : JsonNode {
            override fun toKotlinValue(): String = value
        }

        data class NumberNode(
            val raw: String,
            val longValue: Long?,
            val doubleValue: Double,
        ) : JsonNode {
            override fun toKotlinValue(): Number = longValue ?: doubleValue
        }

        data class BoolNode(val value: Boolean) : JsonNode {
            override fun toKotlinValue(): Boolean = value
        }

        data object NullNode : JsonNode {
            override fun toKotlinValue(): Any? = null
        }
    }

    private class JsonParser(private val text: String) {
        private var pos: Int = 0
        private var depth: Int = 0

        fun parseRoot(): JsonNode {
            skipWhitespace()
            if (pos >= text.length) {
                throw XaeBridgeProtocolException("Empty JSON input.")
            }
            val value = parseValue()
            skipWhitespace()
            if (pos < text.length) {
                throw XaeBridgeProtocolException(
                    "Unexpected trailing character '${text[pos]}' at position $pos.",
                )
            }
            return value
        }

        private fun parseValue(): JsonNode {
            skipWhitespace()
            if (pos >= text.length) {
                throw XaeBridgeProtocolException("Unexpected end of JSON input at position $pos.")
            }
            return when (val ch = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonNode.StringNode(parseString())
                't' -> parseLiteral("true", JsonNode.BoolNode(true))
                'f' -> parseLiteral("false", JsonNode.BoolNode(false))
                'n' -> parseLiteral("null", JsonNode.NullNode)
                '-', in '0'..'9' -> parseNumber()
                else -> throw XaeBridgeProtocolException("Unexpected character '$ch' at position $pos.")
            }
        }

        private fun parseObject(): JsonNode.ObjectNode {
            enterDepth()
            try {
                expectChar('{')
                val fields = LinkedHashMap<String, JsonNode>()
                skipWhitespace()
                if (peek() == '}') {
                    pos++
                    return JsonNode.ObjectNode(fields)
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"') {
                        throw XaeBridgeProtocolException("Expected string key in JSON object at position $pos.")
                    }
                    val key = parseString()
                    skipWhitespace()
                    expectChar(':')
                    val value = parseValue()
                    fields[key] = value
                    skipWhitespace()
                    when (val next = peek()) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return JsonNode.ObjectNode(fields)
                        }
                        null -> throw XaeBridgeProtocolException("Unterminated JSON object.")
                        else -> throw XaeBridgeProtocolException(
                            "Expected ',' or '}' in JSON object at position $pos, found '$next'.",
                        )
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseArray(): JsonNode.ArrayNode {
            enterDepth()
            try {
                expectChar('[')
                val items = ArrayList<JsonNode>()
                skipWhitespace()
                if (peek() == ']') {
                    pos++
                    return JsonNode.ArrayNode(items)
                }
                while (true) {
                    items.add(parseValue())
                    skipWhitespace()
                    when (val next = peek()) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return JsonNode.ArrayNode(items)
                        }
                        null -> throw XaeBridgeProtocolException("Unterminated JSON array.")
                        else -> throw XaeBridgeProtocolException(
                            "Expected ',' or ']' in JSON array at position $pos, found '$next'.",
                        )
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseString(): String {
            expectChar('"')
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= text.length) {
                            throw XaeBridgeProtocolException("Unterminated escape sequence at end of JSON string.")
                        }
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(parseUnicodeEscape())
                            else -> throw XaeBridgeProtocolException(
                                "Invalid escape sequence '\\$esc' at position ${pos - 1}.",
                            )
                        }
                    }
                    ch.code < 0x20 -> {
                        throw XaeBridgeProtocolException(
                            "Unescaped control character (0x${ch.code.toString(16)}) in JSON string at position ${pos - 1}.",
                        )
                    }
                    else -> sb.append(ch)
                }
            }
            throw XaeBridgeProtocolException("Unterminated JSON string.")
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + 4 > text.length) {
                throw XaeBridgeProtocolException("Incomplete \\uXXXX escape at position $pos.")
            }
            var codeUnit = 0
            repeat(4) {
                val hex = text[pos++]
                val digit = when (hex) {
                    in '0'..'9' -> hex - '0'
                    in 'a'..'f' -> 10 + (hex - 'a')
                    in 'A'..'F' -> 10 + (hex - 'A')
                    else -> throw XaeBridgeProtocolException(
                        "Invalid hex digit '$hex' in \\uXXXX escape at position ${pos - 1}.",
                    )
                }
                codeUnit = (codeUnit shl 4) or digit
            }
            return codeUnit.toChar()
        }

        private fun parseNumber(): JsonNode.NumberNode {
            val start = pos
            if (peek() == '-') {
                pos++
            }
            val firstDigit = peek()
                ?: throw XaeBridgeProtocolException("Incomplete JSON number at position $start.")
            when (firstDigit) {
                '0' -> {
                    pos++
                    val afterZero = peek()
                    if (afterZero != null && afterZero in '0'..'9') {
                        throw XaeBridgeProtocolException("Leading zeros are not allowed in JSON numbers at position $start.")
                    }
                }
                in '1'..'9' -> {
                    pos++
                    while (peek()?.let { it in '0'..'9' } == true) {
                        pos++
                    }
                }
                else -> throw XaeBridgeProtocolException("Invalid JSON number at position $start.")
            }

            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                if (peek()?.let { it in '0'..'9' } != true) {
                    throw XaeBridgeProtocolException("Expected digit after decimal point at position $pos.")
                }
                while (peek()?.let { it in '0'..'9' } == true) {
                    pos++
                }
            }

            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') {
                    pos++
                }
                if (peek()?.let { it in '0'..'9' } != true) {
                    throw XaeBridgeProtocolException("Expected digit in exponent at position $pos.")
                }
                while (peek()?.let { it in '0'..'9' } == true) {
                    pos++
                }
            }

            val raw = text.substring(start, pos)
            val longVal = if (!isFloat) raw.toLongOrNull() else null
            val doubleVal = raw.toDoubleOrNull()
                ?: throw XaeBridgeProtocolException("Invalid numeric literal '$raw' at position $start.")
            if (!doubleVal.isFinite()) {
                throw XaeBridgeProtocolException("Numeric overflow for '$raw' at position $start.")
            }
            return JsonNode.NumberNode(raw = raw, longValue = longVal, doubleValue = doubleVal)
        }

        private fun parseLiteral(expected: String, node: JsonNode): JsonNode {
            if (!text.regionMatches(pos, expected, 0, expected.length)) {
                throw XaeBridgeProtocolException("Expected '$expected' at position $pos.")
            }
            pos += expected.length
            return node
        }

        private fun enterDepth() {
            depth++
            if (depth > MAX_NESTING_DEPTH) {
                throw XaeBridgeProtocolException("JSON nesting depth exceeded limit ($MAX_NESTING_DEPTH).")
            }
        }

        private fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = if (pos < text.length) text[pos] else null

        private fun expectChar(expected: Char) {
            if (pos >= text.length || text[pos] != expected) {
                val found = if (pos < text.length) "'${text[pos]}'" else "EOF"
                throw XaeBridgeProtocolException("Expected '$expected' at position $pos, found $found.")
            }
            pos++
        }
    }
}
