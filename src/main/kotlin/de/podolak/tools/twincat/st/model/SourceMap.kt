package de.podolak.tools.twincat.st.model

/**
 * Logical XML CDATA section inside a TwinCAT `.TcPOU`, `.TcDUT`, or `.TcGVL` file.
 */
enum class XmlSectionKind {
    POU_DECLARATION,
    POU_IMPLEMENTATION,
    DUT_DECLARATION,
    GVL_DECLARATION,
    METHOD_DECLARATION,
    METHOD_IMPLEMENTATION,
    PROPERTY_DECLARATION,
    PROPERTY_GET_DECLARATION,
    PROPERTY_GET_IMPLEMENTATION,
    PROPERTY_SET_DECLARATION,
    PROPERTY_SET_IMPLEMENTATION,
    ACTION_IMPLEMENTATION,
}

/**
 * Bidirectional 1-based line mapping between a contiguous line range in the projected ST document
 * and its corresponding local line range inside an XML section.
 */
data class SourceMapSegment(
    val section: XmlSectionKind,
    val memberName: String? = null,
    val stStartLine: Int,
    val stEndLine: Int,
    val localStartLine: Int = 1,
) {
    init {
        require(stStartLine >= 1) { "stStartLine must be >= 1, got $stStartLine" }
        require(stEndLine >= stStartLine) {
            "stEndLine ($stEndLine) must be >= stStartLine ($stStartLine)"
        }
        require(localStartLine >= 1) { "localStartLine must be >= 1, got $localStartLine" }
    }

    /** Number of lines covered by this segment. */
    val lineCount: Int
        get() = stEndLine - stStartLine + 1

    /** Inclusive 1-based last local line inside the target XML section. */
    val localEndLine: Int
        get() = localStartLine + lineCount - 1

    /** Returns true if [stLine] lies within this segment's projected ST line range. */
    fun containsStLine(stLine: Int): Boolean = stLine in stStartLine..stEndLine

    /** Returns true if [localLine] lies within this segment's XML-local line range. */
    fun containsLocalLine(localLine: Int): Boolean = localLine in localStartLine..localEndLine

    /** Case-insensitive member name match (`null` and blank are treated as absent). */
    fun matchesMember(name: String?): Boolean {
        val left = memberName?.trim()?.takeIf { it.isNotEmpty() }
        val right = name?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            left == null && right == null -> true
            left != null && right != null -> left.equals(right, ignoreCase = true)
            else -> false
        }
    }
}

/**
 * 1-based location inside the projected plain-text Structured Text document.
 */
data class StLocation(
    val line: Int,
    val column: Int = 1,
)

/**
 * 1-based location inside a specific TwinCAT XML section (and optional nested member).
 */
data class XmlLocation(
    val section: XmlSectionKind,
    val memberName: String? = null,
    val localLine: Int,
    val column: Int = 1,
)

/**
 * Source map connecting the projected flat Structured Text view and the underlying TwinCAT XML sections.
 */
data class StXmlSourceMap(
    val segments: List<SourceMapSegment> = emptyList(),
) {
    /**
     * Maps a 1-based projected ST line/column to its XML section and 1-based local line/column.
     * Returns `null` if [stLine] does not belong to any mapped XML section.
     */
    fun toXmlLocation(stLine: Int, column: Int = 1): XmlLocation? {
        if (stLine < 1) return null
        val segment = segments.firstOrNull { it.containsStLine(stLine) } ?: return null
        val localLine = segment.localStartLine + (stLine - segment.stStartLine)
        return XmlLocation(
            section = segment.section,
            memberName = segment.memberName,
            localLine = localLine,
            column = column.coerceAtLeast(1),
        )
    }

    /**
     * Maps an XML section and 1-based local line/column back to the projected ST document.
     * Matches [memberName] case-insensitively and gracefully clamps out-of-bounds local line numbers
     * (e.g. compiler diagnostics reporting line 0 or EOF+1) to the nearest mapped line in that section.
     */
    fun toStLocation(
        section: XmlSectionKind,
        localLine: Int,
        memberName: String? = null,
        column: Int = 1,
    ): StLocation? {
        val matching = segments.filter { it.section == section && it.matchesMember(memberName) }
        if (matching.isEmpty()) return null

        val safeColumn = column.coerceAtLeast(1)

        val exact = matching.firstOrNull { it.containsLocalLine(localLine) }
        if (exact != null) {
            return StLocation(
                line = exact.stStartLine + (localLine - exact.localStartLine),
                column = safeColumn,
            )
        }

        val sorted = matching.sortedBy { it.localStartLine }
        val first = sorted.first()
        if (localLine < first.localStartLine) {
            return StLocation(line = first.stStartLine, column = safeColumn)
        }

        val last = sorted.last()
        if (localLine > last.localEndLine) {
            return StLocation(line = last.stEndLine, column = safeColumn)
        }

        val preceding = sorted.lastOrNull { it.localEndLine < localLine } ?: first
        return StLocation(line = preceding.stEndLine, column = safeColumn)
    }

    /**
     * Finds the first segment matching [section] and [memberName] (case-insensitive).
     */
    fun findSegment(section: XmlSectionKind, memberName: String? = null): SourceMapSegment? =
        segments.firstOrNull { it.section == section && it.matchesMember(memberName) }
}

/**
 * Output of projecting a [TcObjectModel] into a flat Structured Text document.
 */
data class StProjectionResult(
    val stText: String,
    val sourceMap: StXmlSourceMap,
    val model: TcObjectModel,
)

/**
 * Result of splitting edited flat Structured Text back into a [TcObjectModel].
 */
sealed interface StSplitResult {
    data class Success(
        val model: TcObjectModel,
        val sourceMap: StXmlSourceMap,
    ) : StSplitResult

    data class StructuralError(
        val message: String,
        val stLine: Int? = null,
    ) : StSplitResult
}
