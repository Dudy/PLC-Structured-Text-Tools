package de.podolak.tools.twincat.st.xml

import de.podolak.tools.twincat.st.model.SourceMapSegment
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcActionModel
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcMemberKind
import de.podolak.tools.twincat.st.model.TcMemberRef
import de.podolak.tools.twincat.st.model.TcMethodModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.TcPropertyAccessorModel
import de.podolak.tools.twincat.st.model.TcPropertyModel
import de.podolak.tools.twincat.st.model.XmlSectionKind
import java.util.UUID

/**
 * Splits an edited flat Structured Text document back into an updated [TcObjectModel]
 * (`.TcPOU`, `.TcDUT`, `.TcGVL`) with a fresh [StXmlSourceMap], preserving all TwinCAT
 * XML metadata, GUIDs, `LineIds`, attributes, and unknown XML nodes from the original model.
 *
 * All structural scanning is comment- and string-aware: keywords inside `//`, `/* ... */`,
 * nested `(* (* ... *) *)`, `'...'`, and `"..."` literals are ignored.
 */
object TcStSplitter {

    private val VAR_BLOCK_OPENERS = setOf(
        "VAR",
        "VAR_INPUT",
        "VAR_OUTPUT",
        "VAR_IN_OUT",
        "VAR_TEMP",
        "VAR_STAT",
        "VAR_INST",
        "VAR_CONSTANT",
        "VAR_EXTERNAL",
        "VAR_GLOBAL",
        "VAR_CONFIG",
    )

    private val POU_HEADER_KEYWORDS = setOf(
        "PROGRAM",
        "FUNCTION_BLOCK",
        "FUNCTION",
    )

    private val DECLARATION_MODIFIERS = setOf(
        "PUBLIC",
        "PRIVATE",
        "PROTECTED",
        "INTERNAL",
        "ABSTRACT",
        "FINAL",
    )

    private val STRUCTURAL_STOP_KEYWORDS = VAR_BLOCK_OPENERS + setOf(
        "END_VAR",
        "METHOD",
        "END_METHOD",
        "PROPERTY",
        "END_PROPERTY",
        "GET",
        "END_GET",
        "SET",
        "END_SET",
        "ACTION",
        "END_ACTION",
        "TYPE",
        "END_TYPE",
        "STRUCT",
        "END_STRUCT",
        "UNION",
        "END_UNION",
    )

    private val RETURN_TYPE_CONTINUATION_KEYWORDS = setOf(
        "TO",
        "OF",
        "POINTER",
        "REFERENCE",
        "ARRAY",
    )

    /**
     * Splits [stText] back into an updated [TcObjectModel] matching the kind and metadata
     * of [originalModel], or returns [StSplitResult.StructuralError] if an unclosed or
     * structurally invalid block is encountered.
     */
    fun split(stText: String, originalModel: TcObjectModel): StSplitResult {
        val normalized = TcXmlPreservation.normalizeLineEndings(stText, TcXmlPreservation.LF)
        val lines = normalized.split('\n')
        val scan = scanStructuredText(normalized, lines.size)

        return when (originalModel) {
            is TcDutModel -> splitDut(normalized, lines, scan, originalModel)
            is TcGvlModel -> splitGvl(normalized, lines, scan, originalModel)
            is TcPouModel -> splitPou(lines, scan, originalModel)
        }
    }

    private fun splitDut(
        normalized: String,
        lines: List<String>,
        scan: ScanResult,
        original: TcDutModel,
    ): StSplitResult {
        if (normalized.isBlank()) {
            return StSplitResult.StructuralError("DUT-Deklaration darf nicht leer sein", 1)
        }

        val tokens = scan.codeTokens
        val openTypes = ArrayDeque<Int>()
        val openStructs = ArrayDeque<Int>()
        val openUnions = ArrayDeque<Int>()
        var extractedName: String? = null

        for (i in tokens.indices) {
            val tok = tokens[i]
            val prev = if (i > 0) tokens[i - 1] else null
            if (tok.kind != TokenKind.WORD || prev?.kind == TokenKind.DOT) continue

            when (tok.upper) {
                "TYPE" -> {
                    openTypes.addLast(tok.line)
                    if (extractedName == null && i + 1 < tokens.size) {
                        val candidate = tokens[i + 1]
                        if (candidate.kind == TokenKind.WORD && candidate.upper !in STRUCTURAL_STOP_KEYWORDS) {
                            extractedName = candidate.text
                        }
                    }
                }

                "END_TYPE" -> {
                    if (openTypes.isEmpty()) {
                        return StSplitResult.StructuralError(
                            "Unerwartetes END_TYPE ohne zugehöriges TYPE",
                            tok.line,
                        )
                    }
                    openTypes.removeLast()
                }

                "STRUCT" -> openStructs.addLast(tok.line)

                "END_STRUCT" -> {
                    if (openStructs.isEmpty()) {
                        return StSplitResult.StructuralError(
                            "Unerwartetes END_STRUCT ohne zugehöriges STRUCT",
                            tok.line,
                        )
                    }
                    openStructs.removeLast()
                }

                "UNION" -> openUnions.addLast(tok.line)

                "END_UNION" -> {
                    if (openUnions.isEmpty()) {
                        return StSplitResult.StructuralError(
                            "Unerwartetes END_UNION ohne zugehöriges UNION",
                            tok.line,
                        )
                    }
                    openUnions.removeLast()
                }
            }
        }

        if (openTypes.isNotEmpty()) {
            return StSplitResult.StructuralError("Offener TYPE-Block ohne END_TYPE", openTypes.last())
        }
        if (openStructs.isNotEmpty()) {
            return StSplitResult.StructuralError("Offener STRUCT-Block ohne END_STRUCT", openStructs.last())
        }
        if (openUnions.isNotEmpty()) {
            return StSplitResult.StructuralError("Offener UNION-Block ohne END_UNION", openUnions.last())
        }

        val updatedName = extractedName ?: original.name
        val updatedModel = original.copy(
            name = updatedName,
            dutKind = TcXmlPreservation.detectDutKind(normalized),
            declaration = normalized,
            objectAttributes = updateNameAttribute(original.objectAttributes, updatedName),
        )
        val sourceMap = StXmlSourceMap(
            listOf(
                SourceMapSegment(
                    section = XmlSectionKind.DUT_DECLARATION,
                    memberName = null,
                    stStartLine = 1,
                    stEndLine = lines.size,
                    localStartLine = 1,
                ),
            ),
        )
        return StSplitResult.Success(updatedModel, sourceMap)
    }

    private fun splitGvl(
        normalized: String,
        lines: List<String>,
        scan: ScanResult,
        original: TcGvlModel,
    ): StSplitResult {
        if (normalized.isBlank()) {
            return StSplitResult.StructuralError("GVL-Deklaration darf nicht leer sein", 1)
        }

        val tokens = scan.codeTokens
        var openVarLine: Int? = null

        for (i in tokens.indices) {
            val tok = tokens[i]
            val prev = if (i > 0) tokens[i - 1] else null
            if (tok.kind != TokenKind.WORD || prev?.kind == TokenKind.DOT) continue

            when {
                tok.upper in VAR_BLOCK_OPENERS -> {
                    if (openVarLine != null) {
                        return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLine)
                    }
                    openVarLine = tok.line
                }

                tok.upper == "END_VAR" -> {
                    if (openVarLine == null) {
                        return StSplitResult.StructuralError(
                            "Unerwartetes END_VAR ohne zugehörigen VAR-Block",
                            tok.line,
                        )
                    }
                    openVarLine = null
                }
            }
        }

        if (openVarLine != null) {
            return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLine)
        }

        val updatedModel = original.copy(
            declaration = normalized,
            qualifiedOnly = TcXmlPreservation.isQualifiedOnly(normalized),
        )
        val sourceMap = StXmlSourceMap(
            listOf(
                SourceMapSegment(
                    section = XmlSectionKind.GVL_DECLARATION,
                    memberName = null,
                    stStartLine = 1,
                    stEndLine = lines.size,
                    localStartLine = 1,
                ),
            ),
        )
        return StSplitResult.Success(updatedModel, sourceMap)
    }

    private fun splitPou(
        lines: List<String>,
        scan: ScanResult,
        original: TcPouModel,
    ): StSplitResult {
        if (lines.all { it.isBlank() }) {
            return StSplitResult.StructuralError("POU-Inhalt darf nicht leer sein", 1)
        }

        val tokens = scan.codeTokens
        val rawMembers = mutableListOf<RawMemberBlock>()

        var openMemberKind: TcMemberKind? = null
        var openMemberStartLine = 0
        var openMemberKeywordLine = 0
        var openMemberTokenStartIdx = 0
        var openMemberName = ""
        var openActionHeaderLine = 0
        var openVarLineInMainPou: Int? = null
        var hasSeenMember = false
        var prevMemberEndLine = 0

        for (i in tokens.indices) {
            val tok = tokens[i]
            val prev = if (i > 0) tokens[i - 1] else null
            val next = if (i + 1 < tokens.size) tokens[i + 1] else null
            val notAfterDot = prev?.kind != TokenKind.DOT
            val atLineStart = isFirstCodeTokenOnLine(tokens, i) && notAfterDot
            val isBlockKeywordStart = tok.kind == TokenKind.WORD &&
                atLineStart &&
                next?.kind != TokenKind.ASSIGN &&
                next?.kind != TokenKind.LPAREN

            if (openMemberKind == null) {
                if (isBlockKeywordStart && tok.upper == "METHOD") {
                    if (openVarLineInMainPou != null) {
                        return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLineInMainPou)
                    }
                    val header = parseDeclarationHeader(tokens, i)
                        ?: return StSplitResult.StructuralError("METHOD ohne gültigen Namen", tok.line)
                    val minLine = (prevMemberEndLine + 1).coerceAtLeast(1)
                    openMemberKind = TcMemberKind.METHOD
                    openMemberStartLine = resolveMemberStartLine(tok.line, minLine, scan)
                    openMemberKeywordLine = tok.line
                    openMemberTokenStartIdx = i
                    openMemberName = header.name
                    hasSeenMember = true
                    continue
                }

                if (isBlockKeywordStart && tok.upper == "PROPERTY") {
                    if (openVarLineInMainPou != null) {
                        return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLineInMainPou)
                    }
                    val header = parseDeclarationHeader(tokens, i)
                        ?: return StSplitResult.StructuralError("PROPERTY ohne gültigen Namen", tok.line)
                    val minLine = (prevMemberEndLine + 1).coerceAtLeast(1)
                    openMemberKind = TcMemberKind.PROPERTY
                    openMemberStartLine = resolveMemberStartLine(tok.line, minLine, scan)
                    openMemberKeywordLine = tok.line
                    openMemberTokenStartIdx = i
                    openMemberName = header.name
                    hasSeenMember = true
                    continue
                }

                if (isBlockKeywordStart && tok.upper == "ACTION") {
                    if (openVarLineInMainPou != null) {
                        return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLineInMainPou)
                    }
                    val actionHeader = parseActionHeader(tokens, i)
                        ?: return StSplitResult.StructuralError(
                            "ACTION erfordert Syntax 'ACTION <Name>:'",
                            tok.line,
                        )
                    openMemberKind = TcMemberKind.ACTION
                    openMemberStartLine = tok.line
                    openMemberKeywordLine = tok.line
                    openMemberTokenStartIdx = i
                    openMemberName = actionHeader.name
                    openActionHeaderLine = actionHeader.endLine
                    hasSeenMember = true
                    continue
                }

                if (tok.kind == TokenKind.WORD && notAfterDot) {
                    when (tok.upper) {
                        "END_METHOD" -> return StSplitResult.StructuralError(
                            "Unerwartetes END_METHOD ohne zugehörige METHOD",
                            tok.line,
                        )

                        "END_PROPERTY" -> return StSplitResult.StructuralError(
                            "Unerwartetes END_PROPERTY ohne zugehörige PROPERTY",
                            tok.line,
                        )

                        "END_ACTION" -> return StSplitResult.StructuralError(
                            "Unerwartetes END_ACTION ohne zugehörige ACTION",
                            tok.line,
                        )

                        "END_GET" -> return StSplitResult.StructuralError(
                            "Unerwartetes END_GET ohne zugehöriges GET",
                            tok.line,
                        )

                        "END_SET" -> return StSplitResult.StructuralError(
                            "Unerwartetes END_SET ohne zugehöriges SET",
                            tok.line,
                        )
                    }
                }

                if (!hasSeenMember) {
                    if (tok.kind == TokenKind.WORD && notAfterDot) {
                        if (tok.upper in VAR_BLOCK_OPENERS && atLineStart) {
                            if (openVarLineInMainPou != null) {
                                return StSplitResult.StructuralError(
                                    "Offener VAR-Block ohne END_VAR",
                                    openVarLineInMainPou,
                                )
                            }
                            openVarLineInMainPou = tok.line
                        } else if (tok.upper == "END_VAR") {
                            if (openVarLineInMainPou == null) {
                                return StSplitResult.StructuralError(
                                    "Unerwartetes END_VAR ohne zugehörigen VAR-Block",
                                    tok.line,
                                )
                            }
                            openVarLineInMainPou = null
                        }
                    }
                } else {
                    return StSplitResult.StructuralError(
                        "Unerwarteter Code außerhalb eines Member-Blocks nach Zeile $prevMemberEndLine",
                        tok.line,
                    )
                }
            } else {
                // Currently inside a top-level member block.
                if (tok.kind == TokenKind.WORD && notAfterDot) {
                    when (tok.upper) {
                        "END_METHOD" -> {
                            if (openMemberKind != TcMemberKind.METHOD) {
                                return StSplitResult.StructuralError(
                                    "Unerwartetes END_METHOD innerhalb eines ${openMemberKind.name}-Blocks",
                                    tok.line,
                                )
                            }
                            rawMembers.add(
                                RawMemberBlock(
                                    kind = TcMemberKind.METHOD,
                                    name = openMemberName,
                                    startLine = openMemberStartLine,
                                    keywordLine = openMemberKeywordLine,
                                    headerEndLine = openMemberKeywordLine,
                                    endLine = tok.line,
                                    tokens = tokens.subList(openMemberTokenStartIdx, i),
                                ),
                            )
                            prevMemberEndLine = tok.line
                            openMemberKind = null
                            continue
                        }

                        "END_PROPERTY" -> {
                            if (openMemberKind != TcMemberKind.PROPERTY) {
                                return StSplitResult.StructuralError(
                                    "Unerwartetes END_PROPERTY innerhalb eines ${openMemberKind.name}-Blocks",
                                    tok.line,
                                )
                            }
                            rawMembers.add(
                                RawMemberBlock(
                                    kind = TcMemberKind.PROPERTY,
                                    name = openMemberName,
                                    startLine = openMemberStartLine,
                                    keywordLine = openMemberKeywordLine,
                                    headerEndLine = openMemberKeywordLine,
                                    endLine = tok.line,
                                    tokens = tokens.subList(openMemberTokenStartIdx, i),
                                ),
                            )
                            prevMemberEndLine = tok.line
                            openMemberKind = null
                            continue
                        }

                        "END_ACTION" -> {
                            if (openMemberKind != TcMemberKind.ACTION) {
                                return StSplitResult.StructuralError(
                                    "Unerwartetes END_ACTION innerhalb eines ${openMemberKind.name}-Blocks",
                                    tok.line,
                                )
                            }
                            rawMembers.add(
                                RawMemberBlock(
                                    kind = TcMemberKind.ACTION,
                                    name = openMemberName,
                                    startLine = openMemberStartLine,
                                    keywordLine = openMemberKeywordLine,
                                    headerEndLine = openActionHeaderLine,
                                    endLine = tok.line,
                                    tokens = tokens.subList(openMemberTokenStartIdx, i),
                                ),
                            )
                            prevMemberEndLine = tok.line
                            openMemberKind = null
                            continue
                        }
                    }

                    if (isBlockKeywordStart &&
                        (tok.upper == "METHOD" || tok.upper == "PROPERTY" || tok.upper == "ACTION")
                    ) {
                        return StSplitResult.StructuralError(
                            "Offener ${openMemberKind.name}-Block ohne END_${openMemberKind.name}",
                            openMemberKeywordLine,
                        )
                    }
                }
            }
        }

        if (openMemberKind != null) {
            return StSplitResult.StructuralError(
                "Offener ${openMemberKind.name}-Block ohne END_${openMemberKind.name}",
                openMemberKeywordLine,
            )
        }
        if (openVarLineInMainPou != null) {
            return StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLineInMainPou)
        }

        val segments = mutableListOf<SourceMapSegment>()

        // 1. Parse main POU header + VAR* blocks -> <Declaration>, rest -> <Implementation>
        val mainEndLine = if (rawMembers.isNotEmpty()) rawMembers.first().startLine - 1 else lines.size
        val mainTokens = tokens.filter { it.line <= mainEndLine }
        val mainSplit = splitMainPouRegion(
            lines = lines,
            mainEndLine = mainEndLine,
            mainTokens = mainTokens,
            hasMembersAfter = rawMembers.isNotEmpty(),
            originalName = original.name,
            segments = segments,
        )
        val mainData = when (mainSplit) {
            is MainPouSplitResult.Error -> return mainSplit.error
            is MainPouSplitResult.Ok -> mainSplit
        }

        // 2. Parse members in order while preserving original GUIDs, LineIds, attributes, and extra nodes
        val usedOriginalMethods = BooleanArray(original.methods.size)
        val usedOriginalProperties = BooleanArray(original.properties.size)
        val usedOriginalActions = BooleanArray(original.actions.size)

        val methods = mutableListOf<TcMethodModel>()
        val properties = mutableListOf<TcPropertyModel>()
        val actions = mutableListOf<TcActionModel>()
        val memberOrder = mutableListOf<TcMemberRef>()

        for (raw in rawMembers) {
            when (raw.kind) {
                TcMemberKind.METHOD -> {
                    val data = when (val parsed = parseMethodBlock(raw, lines, segments)) {
                        is MemberParseResult.Error -> return parsed.error
                        is MemberParseResult.Ok -> parsed.value
                    }
                    val orig = matchUnused(original.methods, usedOriginalMethods) {
                        it.name.equals(data.name, ignoreCase = true)
                    }
                    methods.add(
                        TcMethodModel(
                            name = data.name,
                            id = orig?.id ?: generateGuid(),
                            declaration = data.declaration,
                            implementation = data.implementation,
                            lineIdsXml = orig?.lineIdsXml,
                            extraAttributes = orig?.extraAttributes ?: emptyMap(),
                            preservedExtraNodes = orig?.preservedExtraNodes ?: emptyList(),
                        ),
                    )
                    memberOrder.add(TcMemberRef(TcMemberKind.METHOD, data.name))
                }

                TcMemberKind.PROPERTY -> {
                    val data = when (val parsed = parsePropertyBlock(raw, lines, segments)) {
                        is MemberParseResult.Error -> return parsed.error
                        is MemberParseResult.Ok -> parsed.value
                    }
                    val orig = matchUnused(original.properties, usedOriginalProperties) {
                        it.name.equals(data.name, ignoreCase = true)
                    }
                    val getterModel = data.getter?.let { parsedGet ->
                        val origGet = orig?.getter
                        TcPropertyAccessorModel(
                            declaration = parsedGet.declaration,
                            implementation = parsedGet.implementation,
                            id = if (origGet != null) origGet.id else generateGuid(),
                            lineIdsXml = origGet?.lineIdsXml,
                            extraAttributes = origGet?.extraAttributes ?: mapOf("Name" to "Get"),
                        )
                    }
                    val setterModel = data.setter?.let { parsedSet ->
                        val origSet = orig?.setter
                        TcPropertyAccessorModel(
                            declaration = parsedSet.declaration,
                            implementation = parsedSet.implementation,
                            id = if (origSet != null) origSet.id else generateGuid(),
                            lineIdsXml = origSet?.lineIdsXml,
                            extraAttributes = origSet?.extraAttributes ?: mapOf("Name" to "Set"),
                        )
                    }
                    properties.add(
                        TcPropertyModel(
                            name = data.name,
                            id = orig?.id ?: generateGuid(),
                            declaration = data.declaration,
                            getter = getterModel,
                            setter = setterModel,
                            extraAttributes = orig?.extraAttributes ?: emptyMap(),
                            preservedExtraNodes = orig?.preservedExtraNodes ?: emptyList(),
                        ),
                    )
                    memberOrder.add(TcMemberRef(TcMemberKind.PROPERTY, data.name))
                }

                TcMemberKind.ACTION -> {
                    val parsed = parseActionBlock(raw, lines, segments)
                    val orig = matchUnused(original.actions, usedOriginalActions) {
                        it.name.equals(parsed.name, ignoreCase = true)
                    }
                    actions.add(
                        TcActionModel(
                            name = parsed.name,
                            id = orig?.id ?: generateGuid(),
                            implementation = parsed.implementation,
                            lineIdsXml = orig?.lineIdsXml,
                            extraAttributes = orig?.extraAttributes ?: emptyMap(),
                        ),
                    )
                    memberOrder.add(TcMemberRef(TcMemberKind.ACTION, parsed.name))
                }
            }
        }

        val updatedModel = original.copy(
            name = mainData.name,
            pouKind = TcXmlPreservation.detectPouKind(mainData.declaration),
            declaration = mainData.declaration,
            implementation = mainData.implementation,
            methods = methods,
            properties = properties,
            actions = actions,
            memberOrder = memberOrder,
            objectAttributes = updateNameAttribute(original.objectAttributes, mainData.name),
        )

        return StSplitResult.Success(updatedModel, StXmlSourceMap(segments))
    }

    private fun splitMainPouRegion(
        lines: List<String>,
        mainEndLine: Int,
        mainTokens: List<StToken>,
        hasMembersAfter: Boolean,
        originalName: String,
        segments: MutableList<SourceMapSegment>,
    ): MainPouSplitResult {
        if (mainEndLine < 1) {
            return MainPouSplitResult.Ok(name = originalName, declaration = "", implementation = "")
        }

        var pouName = originalName
        var declEndLine = 0
        var scanStartIdx = 0

        if (mainTokens.isNotEmpty() &&
            mainTokens[0].kind == TokenKind.WORD &&
            mainTokens[0].upper in POU_HEADER_KEYWORDS
        ) {
            val header = parseDeclarationHeader(mainTokens, 0)
            if (header != null) {
                pouName = header.name
                declEndLine = header.endLine
                scanStartIdx = header.nextTokenIndex
            } else {
                declEndLine = mainTokens[0].endLine
                scanStartIdx = 1
            }
        }

        val lastLeadingEndVarLine = when (val varScan = scanLeadingVarBlocks(mainTokens, scanStartIdx)) {
            is VarScanResult.Error -> return MainPouSplitResult.Error(varScan.error)
            is VarScanResult.Ok -> varScan.lastLeadingEndVarLine
        }
        if (lastLeadingEndVarLine != null) {
            declEndLine = maxOf(declEndLine, lastLeadingEndVarLine)
        }

        if (declEndLine < 1) {
            // Fallback when neither POU header nor VAR block is present: keep main lines as declaration.
            var fallbackEnd = mainEndLine
            if (hasMembersAfter) {
                while (fallbackEnd > 1 && lines[fallbackEnd - 1].isBlank()) {
                    fallbackEnd--
                }
            }
            val decl = lines.subList(0, fallbackEnd).joinToString("\n")
            segments.add(
                SourceMapSegment(
                    section = XmlSectionKind.POU_DECLARATION,
                    memberName = null,
                    stStartLine = 1,
                    stEndLine = fallbackEnd,
                    localStartLine = 1,
                ),
            )
            return MainPouSplitResult.Ok(name = pouName, declaration = decl, implementation = "")
        }

        val declaration = lines.subList(0, declEndLine).joinToString("\n")
        segments.add(
            SourceMapSegment(
                section = XmlSectionKind.POU_DECLARATION,
                memberName = null,
                stStartLine = 1,
                stEndLine = declEndLine,
                localStartLine = 1,
            ),
        )

        var implStart = declEndLine + 1
        var implEnd = mainEndLine

        val implementation = if (implStart <= implEnd && hasNonBlankLine(lines, implStart, implEnd)) {
            if (hasMembersAfter && lines[implEnd - 1].isBlank() && implEnd > implStart) {
                implEnd--
            }
            if (lines[implStart - 1].isBlank() && implStart < implEnd) {
                implStart++
            }
            if (hasNonBlankLine(lines, implStart, implEnd)) {
                segments.add(
                    SourceMapSegment(
                        section = XmlSectionKind.POU_IMPLEMENTATION,
                        memberName = null,
                        stStartLine = implStart,
                        stEndLine = implEnd,
                        localStartLine = 1,
                    ),
                )
                lines.subList(implStart - 1, implEnd).joinToString("\n")
            } else {
                ""
            }
        } else {
            ""
        }

        return MainPouSplitResult.Ok(
            name = pouName,
            declaration = declaration,
            implementation = implementation,
        )
    }

    private fun parseMethodBlock(
        raw: RawMemberBlock,
        lines: List<String>,
        segments: MutableList<SourceMapSegment>,
    ): MemberParseResult<ParsedMethodData> {
        val header = parseDeclarationHeader(raw.tokens, 0)
            ?: return MemberParseResult.Error(
                StSplitResult.StructuralError("METHOD ohne gültigen Namen", raw.keywordLine),
            )

        val lastLeadingEndVarLine = when (val varScan = scanLeadingVarBlocks(raw.tokens, header.nextTokenIndex)) {
            is VarScanResult.Error -> return MemberParseResult.Error(varScan.error)
            is VarScanResult.Ok -> varScan.lastLeadingEndVarLine
        }
        val declEndLine = maxOf(header.endLine, lastLeadingEndVarLine ?: 0)

        val declaration = lines.subList(raw.startLine - 1, declEndLine).joinToString("\n")
        segments.add(
            SourceMapSegment(
                section = XmlSectionKind.METHOD_DECLARATION,
                memberName = header.name,
                stStartLine = raw.startLine,
                stEndLine = declEndLine,
                localStartLine = 1,
            ),
        )

        var implStart = declEndLine + 1
        val implEnd = raw.endLine - 1
        val implementation = if (implStart <= implEnd && hasNonBlankLine(lines, implStart, implEnd)) {
            if (lines[implStart - 1].isBlank() && implStart < implEnd) {
                implStart++
            }
            segments.add(
                SourceMapSegment(
                    section = XmlSectionKind.METHOD_IMPLEMENTATION,
                    memberName = header.name,
                    stStartLine = implStart,
                    stEndLine = implEnd,
                    localStartLine = 1,
                ),
            )
            lines.subList(implStart - 1, implEnd).joinToString("\n")
        } else {
            ""
        }

        return MemberParseResult.Ok(
            ParsedMethodData(
                name = header.name,
                declaration = declaration,
                implementation = implementation,
            ),
        )
    }

    private fun parsePropertyBlock(
        raw: RawMemberBlock,
        lines: List<String>,
        segments: MutableList<SourceMapSegment>,
    ): MemberParseResult<ParsedPropertyData> {
        val header = parseDeclarationHeader(raw.tokens, 0)
            ?: return MemberParseResult.Error(
                StSplitResult.StructuralError("PROPERTY ohne gültigen Namen", raw.keywordLine),
            )

        val accessors = mutableListOf<RawAccessorBlock>()
        var openKind: String? = null
        var openLine = 0
        var openTokenStartIdx = 0
        var seenGet = false
        var seenSet = false

        val tokens = raw.tokens
        for (i in header.nextTokenIndex until tokens.size) {
            val tok = tokens[i]
            val prev = if (i > 0) tokens[i - 1] else null
            val next = if (i + 1 < tokens.size) tokens[i + 1] else null
            val notAfterDot = prev?.kind != TokenKind.DOT
            val atLineStart = isFirstCodeTokenOnLine(tokens, i) && notAfterDot
            val isAccessorOpener = tok.kind == TokenKind.WORD &&
                atLineStart &&
                next?.kind != TokenKind.ASSIGN &&
                next?.kind != TokenKind.LPAREN

            if (openKind == null) {
                if (isAccessorOpener && tok.upper == "GET") {
                    if (seenGet) {
                        return MemberParseResult.Error(
                            StSplitResult.StructuralError(
                                "Doppelter GET-Block in PROPERTY '${header.name}'",
                                tok.line,
                            ),
                        )
                    }
                    seenGet = true
                    openKind = "GET"
                    openLine = tok.line
                    openTokenStartIdx = i + 1
                } else if (isAccessorOpener && tok.upper == "SET") {
                    if (seenSet) {
                        return MemberParseResult.Error(
                            StSplitResult.StructuralError(
                                "Doppelter SET-Block in PROPERTY '${header.name}'",
                                tok.line,
                            ),
                        )
                    }
                    seenSet = true
                    openKind = "SET"
                    openLine = tok.line
                    openTokenStartIdx = i + 1
                } else if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper == "END_GET") {
                    return MemberParseResult.Error(
                        StSplitResult.StructuralError("Unerwartetes END_GET ohne zugehöriges GET", tok.line),
                    )
                } else if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper == "END_SET") {
                    return MemberParseResult.Error(
                        StSplitResult.StructuralError("Unerwartetes END_SET ohne zugehöriges SET", tok.line),
                    )
                }
            } else {
                if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper == "END_GET") {
                    if (openKind != "GET") {
                        return MemberParseResult.Error(
                            StSplitResult.StructuralError(
                                "Unerwartetes END_GET innerhalb eines SET-Blocks",
                                tok.line,
                            ),
                        )
                    }
                    accessors.add(
                        RawAccessorBlock(
                            isGetter = true,
                            startLine = openLine,
                            endLine = tok.line,
                            tokens = tokens.subList(openTokenStartIdx, i),
                        ),
                    )
                    openKind = null
                } else if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper == "END_SET") {
                    if (openKind != "SET") {
                        return MemberParseResult.Error(
                            StSplitResult.StructuralError(
                                "Unerwartetes END_SET innerhalb eines GET-Blocks",
                                tok.line,
                            ),
                        )
                    }
                    accessors.add(
                        RawAccessorBlock(
                            isGetter = false,
                            startLine = openLine,
                            endLine = tok.line,
                            tokens = tokens.subList(openTokenStartIdx, i),
                        ),
                    )
                    openKind = null
                } else if (isAccessorOpener && (tok.upper == "GET" || tok.upper == "SET")) {
                    return MemberParseResult.Error(
                        StSplitResult.StructuralError("Offener $openKind-Block ohne END_$openKind", openLine),
                    )
                }
            }
        }

        if (openKind != null) {
            return MemberParseResult.Error(
                StSplitResult.StructuralError("Offener $openKind-Block ohne END_$openKind", openLine),
            )
        }

        val firstAccessorLine = accessors.minOfOrNull { it.startLine } ?: raw.endLine
        var propDeclEnd = firstAccessorLine - 1
        while (propDeclEnd > raw.startLine && lines[propDeclEnd - 1].isBlank()) {
            propDeclEnd--
        }
        val propDeclaration = lines.subList(raw.startLine - 1, propDeclEnd).joinToString("\n")
        segments.add(
            SourceMapSegment(
                section = XmlSectionKind.PROPERTY_DECLARATION,
                memberName = header.name,
                stStartLine = raw.startLine,
                stEndLine = propDeclEnd,
                localStartLine = 1,
            ),
        )

        var getterData: ParsedAccessorData? = null
        var setterData: ParsedAccessorData? = null

        for (accessor in accessors) {
            val accData = when (
                val parsedAcc = parseAccessorBlock(
                    propertyName = header.name,
                    accessor = accessor,
                    lines = lines,
                    segments = segments,
                )
            ) {
                is MemberParseResult.Error -> return parsedAcc
                is MemberParseResult.Ok -> parsedAcc.value
            }
            if (accessor.isGetter) {
                getterData = accData
            } else {
                setterData = accData
            }
        }

        return MemberParseResult.Ok(
            ParsedPropertyData(
                name = header.name,
                declaration = propDeclaration,
                getter = getterData,
                setter = setterData,
            ),
        )
    }

    private fun parseAccessorBlock(
        propertyName: String,
        accessor: RawAccessorBlock,
        lines: List<String>,
        segments: MutableList<SourceMapSegment>,
    ): MemberParseResult<ParsedAccessorData> {
        val declSection = if (accessor.isGetter) {
            XmlSectionKind.PROPERTY_GET_DECLARATION
        } else {
            XmlSectionKind.PROPERTY_SET_DECLARATION
        }
        val implSection = if (accessor.isGetter) {
            XmlSectionKind.PROPERTY_GET_IMPLEMENTATION
        } else {
            XmlSectionKind.PROPERTY_SET_IMPLEMENTATION
        }

        val bodyStart = accessor.startLine + 1
        val bodyEnd = accessor.endLine - 1
        if (bodyStart > bodyEnd || !hasNonBlankLine(lines, bodyStart, bodyEnd)) {
            return MemberParseResult.Ok(ParsedAccessorData(declaration = "", implementation = ""))
        }

        val lastEndVarLine = when (val varScan = scanLeadingVarBlocks(accessor.tokens, 0)) {
            is VarScanResult.Error -> return MemberParseResult.Error(varScan.error)
            is VarScanResult.Ok -> varScan.lastLeadingEndVarLine
        }

        if (lastEndVarLine != null) {
            var declStart = bodyStart
            while (declStart < lastEndVarLine && lines[declStart - 1].isBlank()) {
                declStart++
            }
            val declaration = lines.subList(declStart - 1, lastEndVarLine).joinToString("\n")
            segments.add(
                SourceMapSegment(
                    section = declSection,
                    memberName = propertyName,
                    stStartLine = declStart,
                    stEndLine = lastEndVarLine,
                    localStartLine = 1,
                ),
            )

            var implStart = lastEndVarLine + 1
            val implementation = if (implStart <= bodyEnd && hasNonBlankLine(lines, implStart, bodyEnd)) {
                if (lines[implStart - 1].isBlank() && implStart < bodyEnd) {
                    implStart++
                }
                segments.add(
                    SourceMapSegment(
                        section = implSection,
                        memberName = propertyName,
                        stStartLine = implStart,
                        stEndLine = bodyEnd,
                        localStartLine = 1,
                    ),
                )
                lines.subList(implStart - 1, bodyEnd).joinToString("\n")
            } else {
                ""
            }

            return MemberParseResult.Ok(ParsedAccessorData(declaration = declaration, implementation = implementation))
        }

        val implementation = lines.subList(bodyStart - 1, bodyEnd).joinToString("\n")
        segments.add(
            SourceMapSegment(
                section = implSection,
                memberName = propertyName,
                stStartLine = bodyStart,
                stEndLine = bodyEnd,
                localStartLine = 1,
            ),
        )
        return MemberParseResult.Ok(ParsedAccessorData(declaration = "", implementation = implementation))
    }

    private fun parseActionBlock(
        raw: RawMemberBlock,
        lines: List<String>,
        segments: MutableList<SourceMapSegment>,
    ): ParsedActionData {
        val bodyStart = raw.headerEndLine + 1
        val bodyEnd = raw.endLine - 1
        val implementation = if (bodyStart <= bodyEnd && hasNonBlankLine(lines, bodyStart, bodyEnd)) {
            segments.add(
                SourceMapSegment(
                    section = XmlSectionKind.ACTION_IMPLEMENTATION,
                    memberName = raw.name,
                    stStartLine = bodyStart,
                    stEndLine = bodyEnd,
                    localStartLine = 1,
                ),
            )
            lines.subList(bodyStart - 1, bodyEnd).joinToString("\n")
        } else {
            ""
        }
        return ParsedActionData(name = raw.name, implementation = implementation)
    }

    /**
     * Scans a token sequence for leading `VAR* ... END_VAR` blocks (before any executable statements)
     * while also verifying that all `VAR*` / `END_VAR` tokens in the entire range are balanced.
     */
    private fun scanLeadingVarBlocks(tokens: List<StToken>, startIndex: Int): VarScanResult {
        var openVarLine: Int? = null
        var inLeadingDeclarations = true
        var lastLeadingEndVarLine: Int? = null

        for (i in startIndex until tokens.size) {
            val tok = tokens[i]
            val prev = if (i > 0) tokens[i - 1] else null
            val notAfterDot = prev?.kind != TokenKind.DOT
            val atLineStart = isFirstCodeTokenOnLine(tokens, i) && notAfterDot

            if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper in VAR_BLOCK_OPENERS && atLineStart) {
                if (openVarLine != null) {
                    return VarScanResult.Error(
                        StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLine),
                    )
                }
                openVarLine = tok.line
            } else if (tok.kind == TokenKind.WORD && notAfterDot && tok.upper == "END_VAR") {
                if (openVarLine == null) {
                    return VarScanResult.Error(
                        StSplitResult.StructuralError("Unerwartetes END_VAR ohne zugehörigen VAR-Block", tok.line),
                    )
                }
                openVarLine = null
                if (inLeadingDeclarations) {
                    lastLeadingEndVarLine = tok.line
                }
            } else if (openVarLine == null) {
                inLeadingDeclarations = false
            }
        }

        if (openVarLine != null) {
            return VarScanResult.Error(
                StSplitResult.StructuralError("Offener VAR-Block ohne END_VAR", openVarLine),
            )
        }

        return VarScanResult.Ok(lastLeadingEndVarLine)
    }

    /**
     * Parses a `PROGRAM`, `FUNCTION_BLOCK`, `FUNCTION`, `METHOD`, or `PROPERTY` header
     * starting at [keywordIdx], extracting its name and last header line.
     */
    private fun parseDeclarationHeader(tokens: List<StToken>, keywordIdx: Int): HeaderInfo? {
        val keyword = tokens[keywordIdx].upper
        var i = keywordIdx + 1

        while (i < tokens.size &&
            tokens[i].kind == TokenKind.WORD &&
            tokens[i].upper in DECLARATION_MODIFIERS
        ) {
            val after = if (i + 1 < tokens.size) tokens[i + 1] else null
            if (after != null &&
                after.kind == TokenKind.WORD &&
                after.line == tokens[i].line &&
                after.upper != "EXTENDS" &&
                after.upper != "IMPLEMENTS" &&
                after.upper !in STRUCTURAL_STOP_KEYWORDS
            ) {
                i++
            } else {
                break
            }
        }

        if (i >= tokens.size) return null
        val nameToken = tokens[i]
        if (nameToken.kind != TokenKind.WORD || nameToken.upper in STRUCTURAL_STOP_KEYWORDS) {
            return null
        }

        val name = nameToken.text
        var endLine = nameToken.endLine
        i++

        if (keyword == "FUNCTION_BLOCK") {
            while (i < tokens.size && tokens[i].kind == TokenKind.WORD) {
                when (tokens[i].upper) {
                    "EXTENDS" -> {
                        endLine = tokens[i].endLine
                        i++
                        val consumed = consumeQualifiedIdentifier(tokens, i)
                        if (consumed != null) {
                            endLine = consumed.endLine
                            i = consumed.nextIndex
                        }
                    }

                    "IMPLEMENTS" -> {
                        endLine = tokens[i].endLine
                        i++
                        val first = consumeQualifiedIdentifier(tokens, i)
                        if (first != null) {
                            endLine = first.endLine
                            i = first.nextIndex
                            while (i < tokens.size && tokens[i].kind == TokenKind.COMMA) {
                                i++
                                val nextIface = consumeQualifiedIdentifier(tokens, i) ?: break
                                endLine = nextIface.endLine
                                i = nextIface.nextIndex
                            }
                        }
                    }

                    else -> break
                }
            }
        } else if (keyword == "FUNCTION" || keyword == "METHOD" || keyword == "PROPERTY") {
            if (i < tokens.size && tokens[i].kind == TokenKind.COLON) {
                endLine = tokens[i].endLine
                i++
                var parenDepth = 0
                var bracketDepth = 0
                var expectMore = true

                while (i < tokens.size) {
                    val t = tokens[i]
                    if (!expectMore && parenDepth == 0 && bracketDepth == 0 && t.line > endLine) {
                        break
                    }
                    if (parenDepth == 0 &&
                        bracketDepth == 0 &&
                        t.kind == TokenKind.WORD &&
                        t.upper in STRUCTURAL_STOP_KEYWORDS
                    ) {
                        break
                    }
                    endLine = t.endLine
                    when (t.kind) {
                        TokenKind.LPAREN -> parenDepth++
                        TokenKind.RPAREN -> if (parenDepth > 0) parenDepth--
                        TokenKind.LBRACKET -> bracketDepth++
                        TokenKind.RBRACKET -> if (bracketDepth > 0) bracketDepth--
                        else -> Unit
                    }
                    expectMore = t.kind == TokenKind.COLON ||
                        t.kind == TokenKind.DOT ||
                        t.kind == TokenKind.COMMA ||
                        (t.kind == TokenKind.WORD && t.upper in RETURN_TYPE_CONTINUATION_KEYWORDS)
                    i++
                    if (t.kind == TokenKind.SEMICOLON && parenDepth == 0 && bracketDepth == 0) {
                        break
                    }
                }
            }
        }

        return HeaderInfo(name = name, endLine = endLine, nextTokenIndex = i)
    }

    private fun parseActionHeader(tokens: List<StToken>, keywordIdx: Int): HeaderInfo? {
        if (keywordIdx + 2 >= tokens.size) return null
        val nameTok = tokens[keywordIdx + 1]
        val colonTok = tokens[keywordIdx + 2]
        if (nameTok.kind != TokenKind.WORD || nameTok.upper in STRUCTURAL_STOP_KEYWORDS) return null
        if (colonTok.kind != TokenKind.COLON) return null
        return HeaderInfo(
            name = nameTok.text,
            endLine = colonTok.endLine,
            nextTokenIndex = keywordIdx + 3,
        )
    }

    private fun consumeQualifiedIdentifier(tokens: List<StToken>, startIdx: Int): ConsumedRange? {
        if (startIdx >= tokens.size || tokens[startIdx].kind != TokenKind.WORD) return null
        var i = startIdx
        var endLine = tokens[i].endLine
        i++
        while (i + 1 < tokens.size &&
            tokens[i].kind == TokenKind.DOT &&
            tokens[i + 1].kind == TokenKind.WORD
        ) {
            endLine = tokens[i + 1].endLine
            i += 2
        }
        return ConsumedRange(endLine = endLine, nextIndex = i)
    }

    /**
     * Pulls contiguous leading TwinCAT `{attribute ...}` pragmas (and doc comments separated
     * from preceding code by a blank line or member boundary) into a `METHOD` or `PROPERTY` block.
     */
    private fun resolveMemberStartLine(
        keywordLine: Int,
        minAllowedLine: Int,
        scan: ScanResult,
    ): Int {
        var committedStart = keywordLine
        var pendingCommentStart: Int? = null
        var cur = keywordLine - 1

        while (cur >= minAllowedLine) {
            val hasCode = scan.lineHasCode[cur]
            val hasPragma = scan.lineHasPragma[cur]
            val hasComment = scan.lineHasComment[cur]

            when {
                hasCode -> break

                hasPragma -> {
                    committedStart = cur
                    pendingCommentStart = null
                }

                hasComment -> {
                    pendingCommentStart = cur
                }

                else -> {
                    if (pendingCommentStart != null) {
                        committedStart = pendingCommentStart
                    }
                    break
                }
            }
            cur--
        }

        if (cur < minAllowedLine && pendingCommentStart != null) {
            committedStart = pendingCommentStart
        }

        return committedStart
    }

    private fun isFirstCodeTokenOnLine(tokens: List<StToken>, index: Int): Boolean {
        if (index == 0) return true
        val prev = tokens[index - 1]
        return prev.endLine < tokens[index].line
    }

    private fun hasNonBlankLine(lines: List<String>, startLine: Int, endLine: Int): Boolean {
        for (lineNum in startLine..endLine) {
            if (lines[lineNum - 1].isNotBlank()) return true
        }
        return false
    }

    private fun <T> matchUnused(
        items: List<T>,
        used: BooleanArray,
        predicate: (T) -> Boolean,
    ): T? {
        for (idx in items.indices) {
            if (!used[idx] && predicate(items[idx])) {
                used[idx] = true
                return items[idx]
            }
        }
        return null
    }

    private fun updateNameAttribute(
        attributes: Map<String, String>,
        updatedName: String,
    ): Map<String, String> {
        if ("Name" !in attributes) return attributes
        val updated = LinkedHashMap<String, String>(attributes.size)
        for ((k, v) in attributes) {
            updated[k] = if (k == "Name") updatedName else v
        }
        return updated
    }

    private fun generateGuid(): String = "{${UUID.randomUUID().toString().lowercase()}}"

    /**
     * Comment-, pragma-, and string-aware Structured Text scanner.
     * Ignores `//`, `/* ... */`, nested `(* (* ... *) *)`, `'...'` (with `$` escapes),
     * and `"..."` (with `$` escapes) so embedded keywords never affect block structure.
     */
    private fun scanStructuredText(code: String, lineCount: Int): ScanResult {
        val lineHasCode = BooleanArray(lineCount + 1)
        val lineHasPragma = BooleanArray(lineCount + 1)
        val lineHasComment = BooleanArray(lineCount + 1)
        val codeTokens = mutableListOf<StToken>()

        var i = 0
        var line = 1
        val n = code.length

        while (i < n) {
            val c = code[i]
            val next = if (i + 1 < n) code[i + 1] else '\u0000'

            if (c == '\n') {
                line++
                i++
                continue
            }

            if (c.isWhitespace()) {
                i++
                continue
            }

            // Single-line comment: // ...
            if (c == '/' && next == '/') {
                if (line <= lineCount) lineHasComment[line] = true
                i += 2
                while (i < n && code[i] != '\n') {
                    i++
                }
                continue
            }

            // Nested IEC 61131-3 block comment: (* (* ... *) *)
            if (c == '(' && next == '*') {
                var depth = 1
                if (line <= lineCount) lineHasComment[line] = true
                i += 2
                while (i < n && depth > 0) {
                    val cc = code[i]
                    val cn = if (i + 1 < n) code[i + 1] else '\u0000'
                    if (cc == '(' && cn == '*') {
                        depth++
                        i += 2
                    } else if (cc == '*' && cn == ')') {
                        depth--
                        i += 2
                    } else if (cc == '\n') {
                        line++
                        if (line <= lineCount) lineHasComment[line] = true
                        i++
                    } else {
                        i++
                    }
                }
                continue
            }

            // C-style block comment: /* ... */
            if (c == '/' && next == '*') {
                if (line <= lineCount) lineHasComment[line] = true
                i += 2
                while (i < n) {
                    val cc = code[i]
                    val cn = if (i + 1 < n) code[i + 1] else '\u0000'
                    if (cc == '*' && cn == '/') {
                        i += 2
                        break
                    } else if (cc == '\n') {
                        line++
                        if (line <= lineCount) lineHasComment[line] = true
                        i++
                    } else {
                        i++
                    }
                }
                continue
            }

            // String literals: '...' and "..." with IEC '$' escape sequences
            if (c == '\'' || c == '"') {
                val quote = c
                val startLine = line
                val start = i
                if (line <= lineCount) lineHasCode[line] = true
                i++
                while (i < n) {
                    val sc = code[i]
                    if (sc == '\n') {
                        line++
                        if (line <= lineCount) lineHasCode[line] = true
                    }
                    i++
                    if (sc == '$' && i < n) {
                        if (code[i] == '\n') {
                            line++
                            if (line <= lineCount) lineHasCode[line] = true
                        }
                        i++
                    } else if (sc == quote) {
                        break
                    }
                }
                codeTokens.add(
                    StToken(
                        kind = TokenKind.STRING,
                        text = code.substring(start, i),
                        upper = "",
                        line = startLine,
                        endLine = line,
                    ),
                )
                continue
            }

            // TwinCAT pragma: { ... } (may contain quoted strings and span multiple lines)
            if (c == '{') {
                if (line <= lineCount) lineHasPragma[line] = true
                i++
                while (i < n) {
                    val pc = code[i]
                    if (pc == '\'' || pc == '"') {
                        val quote = pc
                        i++
                        while (i < n) {
                            val sc = code[i]
                            if (sc == '\n') {
                                line++
                                if (line <= lineCount) lineHasPragma[line] = true
                            }
                            i++
                            if (sc == '$' && i < n) {
                                if (code[i] == '\n') {
                                    line++
                                    if (line <= lineCount) lineHasPragma[line] = true
                                }
                                i++
                            } else if (sc == quote) {
                                break
                            }
                        }
                    } else if (pc == '}') {
                        i++
                        break
                    } else {
                        if (pc == '\n') {
                            line++
                            if (line <= lineCount) lineHasPragma[line] = true
                        }
                        i++
                    }
                }
                continue
            }

            // Identifier or keyword
            if (c.isLetter() || c == '_') {
                val start = i
                if (line <= lineCount) lineHasCode[line] = true
                i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) {
                    i++
                }
                val text = code.substring(start, i)
                codeTokens.add(
                    StToken(
                        kind = TokenKind.WORD,
                        text = text,
                        upper = text.uppercase(),
                        line = line,
                        endLine = line,
                    ),
                )
                continue
            }

            // Assignment operator :=
            if (c == ':' && next == '=') {
                if (line <= lineCount) lineHasCode[line] = true
                codeTokens.add(StToken(TokenKind.ASSIGN, ":=", ":=", line, line))
                i += 2
                continue
            }

            // Single-character punctuation / operators / digits
            if (line <= lineCount) lineHasCode[line] = true
            val kind = when (c) {
                ':' -> TokenKind.COLON
                '.' -> TokenKind.DOT
                ',' -> TokenKind.COMMA
                '(' -> TokenKind.LPAREN
                ')' -> TokenKind.RPAREN
                '[' -> TokenKind.LBRACKET
                ']' -> TokenKind.RBRACKET
                ';' -> TokenKind.SEMICOLON
                else -> TokenKind.OTHER
            }
            val text = c.toString()
            codeTokens.add(StToken(kind, text, text, line, line))
            i++
        }

        return ScanResult(
            codeTokens = codeTokens,
            lineHasCode = lineHasCode,
            lineHasPragma = lineHasPragma,
            lineHasComment = lineHasComment,
        )
    }

    private enum class TokenKind {
        WORD,
        STRING,
        COLON,
        ASSIGN,
        DOT,
        COMMA,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        SEMICOLON,
        OTHER,
    }

    private data class StToken(
        val kind: TokenKind,
        val text: String,
        val upper: String,
        val line: Int,
        val endLine: Int,
    )

    private class ScanResult(
        val codeTokens: List<StToken>,
        val lineHasCode: BooleanArray,
        val lineHasPragma: BooleanArray,
        val lineHasComment: BooleanArray,
    )

    private data class HeaderInfo(
        val name: String,
        val endLine: Int,
        val nextTokenIndex: Int,
    )

    private data class ConsumedRange(
        val endLine: Int,
        val nextIndex: Int,
    )

    private data class RawMemberBlock(
        val kind: TcMemberKind,
        val name: String,
        val startLine: Int,
        val keywordLine: Int,
        val headerEndLine: Int,
        val endLine: Int,
        val tokens: List<StToken>,
    )

    private data class RawAccessorBlock(
        val isGetter: Boolean,
        val startLine: Int,
        val endLine: Int,
        val tokens: List<StToken>,
    )

    private data class ParsedMethodData(
        val name: String,
        val declaration: String,
        val implementation: String,
    )

    private data class ParsedAccessorData(
        val declaration: String,
        val implementation: String,
    )

    private data class ParsedPropertyData(
        val name: String,
        val declaration: String,
        val getter: ParsedAccessorData?,
        val setter: ParsedAccessorData?,
    )

    private data class ParsedActionData(
        val name: String,
        val implementation: String,
    )

    private sealed interface MainPouSplitResult {
        data class Ok(
            val name: String,
            val declaration: String,
            val implementation: String,
        ) : MainPouSplitResult

        data class Error(val error: StSplitResult.StructuralError) : MainPouSplitResult
    }

    private sealed interface VarScanResult {
        data class Ok(val lastLeadingEndVarLine: Int?) : VarScanResult
        data class Error(val error: StSplitResult.StructuralError) : VarScanResult
    }

    private sealed interface MemberParseResult<out T> {
        data class Ok<T>(val value: T) : MemberParseResult<T>
        data class Error(val error: StSplitResult.StructuralError) : MemberParseResult<Nothing>
    }
}
