package de.podolak.tools.twincat.st.index

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcObjectModel
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Pure, stateless, thread-safe symbol extractor for TwinCAT 3.1 Structured Text files
 * (`.TcPOU`, `.TcDUT`, `.TcGVL`, and standalone `.st`).
 *
 * Uses [StLexerAdapter] with a lightweight recursive-descent declaration scanner so indexing works
 * identically both inside IntelliJ IDEA and in standalone headless JUnit tests without requiring
 * an IntelliJ Application instance.
 */
object TcSymbolIndex {

    private val QUALIFIED_ONLY_PRAGMA_REGEX = Regex(
        """^\{\s*attribute\s+['"]qualified_only['"]\s*\}$""",
        RegexOption.IGNORE_CASE,
    )

    private val WHITESPACE_RUN_REGEX = Regex("""\s+""")

    private val POU_MODIFIER_TOKENS: Set<IElementType> = setOf(
        StTokenTypes.KW_PUBLIC,
        StTokenTypes.KW_PRIVATE,
        StTokenTypes.KW_PROTECTED,
        StTokenTypes.KW_INTERNAL,
        StTokenTypes.KW_ABSTRACT,
        StTokenTypes.KW_FINAL,
    )

    private val ACCESS_MODIFIER_TOKENS: Set<IElementType> = setOf(
        StTokenTypes.KW_PUBLIC,
        StTokenTypes.KW_PRIVATE,
        StTokenTypes.KW_PROTECTED,
        StTokenTypes.KW_INTERNAL,
    )

    private val TOP_LEVEL_DECL_TOKENS: Set<IElementType> = setOf(
        StTokenTypes.KW_PROGRAM,
        StTokenTypes.KW_FUNCTION_BLOCK,
        StTokenTypes.KW_FUNCTION,
        StTokenTypes.KW_INTERFACE,
        StTokenTypes.KW_TYPE,
    )

    private val POU_MEMBER_TOKENS: Set<IElementType> = setOf(
        StTokenTypes.KW_METHOD,
        StTokenTypes.KW_PROPERTY,
        StTokenTypes.KW_ACTION,
    )

    private val VAR_BLOCK_SCOPE_MAP: Map<IElementType, TcVarScope> = mapOf(
        StTokenTypes.KW_VAR to TcVarScope.VAR,
        StTokenTypes.KW_VAR_INPUT to TcVarScope.VAR_INPUT,
        StTokenTypes.KW_VAR_OUTPUT to TcVarScope.VAR_OUTPUT,
        StTokenTypes.KW_VAR_IN_OUT to TcVarScope.VAR_IN_OUT,
        StTokenTypes.KW_VAR_TEMP to TcVarScope.VAR_TEMP,
        StTokenTypes.KW_VAR_STAT to TcVarScope.VAR_STAT,
        StTokenTypes.KW_VAR_INST to TcVarScope.VAR_INST,
        StTokenTypes.KW_VAR_GLOBAL to TcVarScope.VAR_GLOBAL,
        StTokenTypes.KW_VAR_EXTERNAL to TcVarScope.VAR_EXTERNAL,
        StTokenTypes.KW_VAR_CONSTANT to TcVarScope.VAR_CONSTANT,
    )

    private val VAR_BLOCK_END_TOKENS: Set<IElementType> = setOf(
        StTokenTypes.KW_END_VAR,
        StTokenTypes.KW_END_STRUCT,
        StTokenTypes.KW_END_UNION,
        StTokenTypes.KW_END_TYPE,
        StTokenTypes.KW_END_PROGRAM,
        StTokenTypes.KW_END_FUNCTION_BLOCK,
        StTokenTypes.KW_END_FUNCTION,
        StTokenTypes.KW_END_METHOD,
        StTokenTypes.KW_END_PROPERTY,
        StTokenTypes.KW_END_GET,
        StTokenTypes.KW_END_SET,
        StTokenTypes.KW_END_ACTION,
        StTokenTypes.KW_END_INTERFACE,
        StTokenTypes.KW_GET,
        StTokenTypes.KW_SET,
    ) + TOP_LEVEL_DECL_TOKENS + POU_MEMBER_TOKENS + VAR_BLOCK_SCOPE_MAP.keys

    /**
     * Parses a TwinCAT XML file (`.TcPOU`, `.TcDUT`, or `.TcGVL`) from disk via [TcXmlParser],
     * projects it via [TcStProjector], and extracts all symbols with exact 1-based ST locations.
     */
    fun indexXmlFile(path: Path): TcFileSymbols {
        val normalizedPath = path.toAbsolutePath().normalize()
        val mtime = runCatching { Files.getLastModifiedTime(normalizedPath).toMillis() }.getOrDefault(0L)
        val model = TcXmlParser.parseFile(normalizedPath)
        return indexXmlModel(
            model = model,
            filePath = normalizedPath.toString(),
            modificationStamp = mtime,
        )
    }

    /**
     * Parses raw UTF-8 bytes of a TwinCAT XML file and extracts all symbols with exact projected ST locations.
     */
    fun indexXmlBytes(
        bytes: ByteArray,
        filePath: String,
        modificationStamp: Long = 0L,
    ): TcFileSymbols {
        val model = TcXmlParser.parseBytes(bytes, fileName = extractFileName(filePath))
        return indexXmlModel(model = model, filePath = filePath, modificationStamp = modificationStamp)
    }

    /**
     * Projects an already-parsed [TcObjectModel] via [TcStProjector] and extracts all symbols.
     */
    fun indexXmlModel(
        model: TcObjectModel,
        filePath: String,
        modificationStamp: Long = 0L,
    ): TcFileSymbols {
        val projection = TcStProjector.project(model)
        val qualifiedOnlyHint = (model as? TcGvlModel)?.qualifiedOnly ?: false
        return indexStText(
            stText = projection.stText,
            filePath = filePath,
            fileKind = model.kind,
            objectNameHint = model.name,
            qualifiedOnlyHint = qualifiedOnlyHint,
            modificationStamp = modificationStamp,
        )
    }

    /**
     * Extracts all POU, INTERFACE, DUT (`STRUCT`/`ENUM`/`UNION`/`ALIAS`), GVL, member, and variable
     * symbols from flat Structured Text [stText] with exact 1-based line/column and character offsets.
     */
    fun indexStText(
        stText: String,
        filePath: String,
        fileKind: TcFileKind? = null,
        objectNameHint: String? = null,
        qualifiedOnlyHint: Boolean = false,
        modificationStamp: Long = 0L,
    ): TcFileSymbols {
        val effectiveFileKind = fileKind ?: TcFileKind.fromFileName(filePath)
        val explicitObjectName = objectNameHint?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveObjectName = explicitObjectName ?: deriveObjectNameFromPath(filePath)

        val scanner = StSymbolScanner(
            text = stText,
            filePath = filePath,
            fileKind = effectiveFileKind,
            objectNameHint = effectiveObjectName,
            hasExplicitObjectNameHint = explicitObjectName != null,
            qualifiedOnlyHint = qualifiedOnlyHint,
            modificationStamp = modificationStamp,
        )
        return scanner.scan()
    }

    internal fun deriveObjectNameFromPath(filePath: String): String {
        val baseName = extractFileName(filePath)
        if (baseName.isEmpty()) return ""
        val knownSuffixes = listOf(".TcPOU", ".TcDUT", ".TcGVL", ".st")
        for (suffix in knownSuffixes) {
            if (baseName.endsWith(suffix, ignoreCase = true) && baseName.length > suffix.length) {
                return baseName.substring(0, baseName.length - suffix.length)
            }
        }
        val dotIdx = baseName.lastIndexOf('.')
        return if (dotIdx > 0) baseName.substring(0, dotIdx) else baseName
    }

    private fun extractFileName(filePath: String): String =
        filePath.trim().substringAfterLast('/').substringAfterLast('\\')

    private data class RawToken(
        val type: IElementType,
        val start: Int,
        val end: Int,
    )

    private class LineIndex(text: String) {
        private val lineStarts: IntArray

        init {
            val starts = ArrayList<Int>(64)
            starts.add(0)
            var i = 0
            val len = text.length
            while (i < len) {
                val c = text[i]
                if (c == '\n') {
                    starts.add(i + 1)
                } else if (c == '\r') {
                    if (i + 1 < len && text[i + 1] == '\n') {
                        i++
                    }
                    starts.add(i + 1)
                }
                i++
            }
            lineStarts = IntArray(starts.size) { starts[it] }
        }

        fun lineOf(offset: Int): Int {
            val clamped = offset.coerceAtLeast(0)
            var lo = 0
            var hi = lineStarts.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (lineStarts[mid] <= clamped) {
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return hi.coerceAtLeast(0) + 1
        }

        fun locationOf(filePath: String, offset: Int, nameLength: Int): TcSymbolLocation {
            val line = lineOf(offset)
            val col = (offset - lineStarts[line - 1]).coerceAtLeast(0) + 1
            return TcSymbolLocation(
                filePath = filePath,
                stLine = line,
                stColumn = col,
                textOffset = offset,
                nameLength = nameLength,
            )
        }
    }

    private class StSymbolScanner(
        private val text: String,
        private val filePath: String,
        private val fileKind: TcFileKind?,
        private val objectNameHint: String,
        private val hasExplicitObjectNameHint: Boolean,
        private val qualifiedOnlyHint: Boolean,
        private val modificationStamp: Long,
    ) {
        private val lineIndex = LineIndex(text)
        private val rawTokens: List<RawToken>
        private val codeRawIndices: IntArray
        private val consumedComments: BooleanArray
        private var pos: Int = 0

        init {
            val raw = ArrayList<RawToken>(256)
            val codeIdxList = ArrayList<Int>(256)
            val lexer = StLexerAdapter()
            lexer.start(text)
            while (true) {
                val tokenType = lexer.tokenType ?: break
                val start = lexer.tokenStart
                val end = lexer.tokenEnd
                if (tokenType != TokenType.WHITE_SPACE) {
                    val idx = raw.size
                    raw.add(RawToken(tokenType, start, end))
                    if (tokenType != StTokenTypes.LINE_COMMENT && tokenType != StTokenTypes.BLOCK_COMMENT) {
                        codeIdxList.add(idx)
                    }
                }
                lexer.advance()
            }
            rawTokens = raw
            codeRawIndices = IntArray(codeIdxList.size) { codeIdxList[it] }
            consumedComments = BooleanArray(raw.size)
        }

        fun scan(): TcFileSymbols {
            val types = mutableListOf<TcTypeSymbol>()
            val globalVariables = mutableListOf<TcVariableSymbol>()
            val gvlVariables = mutableListOf<TcVariableSymbol>()
            var gvlLocation: TcSymbolLocation? = null
            var gvlDocumentation: String? = null
            var gvlQualifiedOnly = qualifiedOnlyHint
            var hasTopLevelVarGlobal = false

            val pendingPragmas = mutableListOf<String>()

            while (!isAtEnd()) {
                val tokenType = currentType()
                when (tokenType) {
                    StTokenTypes.PRAGMA -> {
                        pendingPragmas.add(tokenText(pos))
                        pos++
                    }

                    StTokenTypes.KW_PROGRAM -> {
                        val doc = extractLeadingDoc(pos)
                        pendingPragmas.clear()
                        parsePou(TcSymbolKind.PROGRAM, StTokenTypes.KW_END_PROGRAM, doc)?.let(types::add)
                    }

                    StTokenTypes.KW_FUNCTION_BLOCK -> {
                        val doc = extractLeadingDoc(pos)
                        pendingPragmas.clear()
                        parsePou(TcSymbolKind.FUNCTION_BLOCK, StTokenTypes.KW_END_FUNCTION_BLOCK, doc)?.let(types::add)
                    }

                    StTokenTypes.KW_FUNCTION -> {
                        val doc = extractLeadingDoc(pos)
                        pendingPragmas.clear()
                        parsePou(TcSymbolKind.FUNCTION, StTokenTypes.KW_END_FUNCTION, doc)?.let(types::add)
                    }

                    StTokenTypes.KW_INTERFACE -> {
                        val doc = extractLeadingDoc(pos)
                        pendingPragmas.clear()
                        parseInterface(doc)?.let(types::add)
                    }

                    StTokenTypes.KW_TYPE -> {
                        val typeBlockQualifiedOnly = hasQualifiedOnlyPragma(pendingPragmas)
                        val typeBlockDoc = extractLeadingDoc(pos)
                        pendingPragmas.clear()
                        types.addAll(parseTypeBlock(typeBlockQualifiedOnly, typeBlockDoc))
                    }

                    StTokenTypes.KW_VAR_GLOBAL -> {
                        hasTopLevelVarGlobal = true
                        if (hasQualifiedOnlyPragma(pendingPragmas)) {
                            gvlQualifiedOnly = true
                        }
                        if (gvlLocation == null) {
                            gvlLocation = locationOfToken(pos)
                            gvlDocumentation = extractLeadingDoc(pos)
                        }
                        pendingPragmas.clear()
                        val gvlOwner = objectNameHint.ifEmpty { null }
                        val vars = parseVarBlock(ownerName = gvlOwner)
                        globalVariables.addAll(vars)
                        gvlVariables.addAll(vars)
                    }

                    in VAR_BLOCK_SCOPE_MAP.keys -> {
                        pendingPragmas.clear()
                        val vars = parseVarBlock(ownerName = objectNameHint.ifEmpty { null })
                        if (fileKind == TcFileKind.GVL) {
                            globalVariables.addAll(vars)
                            gvlVariables.addAll(vars)
                        }
                    }

                    else -> {
                        pendingPragmas.clear()
                        pos++
                    }
                }
            }

            val shouldCreateGvlType = fileKind == TcFileKind.GVL ||
                (hasTopLevelVarGlobal && (types.isEmpty() || hasExplicitObjectNameHint))

            if (shouldCreateGvlType && objectNameHint.isNotEmpty() &&
                types.none { it.name.equals(objectNameHint, ignoreCase = true) }
            ) {
                val effectiveLoc = gvlLocation ?: lineIndex.locationOf(filePath, 0, 0)
                types.add(
                    TcTypeSymbol(
                        name = objectNameHint,
                        kind = TcSymbolKind.GVL,
                        filePath = filePath,
                        qualifiedOnly = gvlQualifiedOnly,
                        variables = gvlVariables.toList(),
                        documentation = gvlDocumentation,
                        location = effectiveLoc,
                    ),
                )
            }

            return TcFileSymbols(
                filePath = filePath,
                modificationStamp = modificationStamp,
                types = types,
                globalVariables = globalVariables,
            )
        }

        // ---------------------------------------------------------------------
        // POU & INTERFACE Declarations
        // ---------------------------------------------------------------------

        private fun parsePou(
            kind: TcSymbolKind,
            endKeyword: IElementType,
            documentation: String?,
        ): TcTypeSymbol? {
            pos++ // consume PROGRAM / FUNCTION_BLOCK / FUNCTION
            consumePouModifiers()

            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) {
                return null
            }
            val nameIndex = pos
            val pouName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            var extendsType: String? = null
            val implementsTypes = mutableListOf<String>()
            var returnType: String? = null

            // Header clauses: EXTENDS, IMPLEMENTS, or : ReturnType
            while (!isAtEnd()) {
                when (currentType()) {
                    StTokenTypes.KW_EXTENDS -> {
                        pos++
                        extendsType = parseQualifiedName()
                    }

                    StTokenTypes.KW_IMPLEMENTS -> {
                        pos++
                        parseQualifiedName()?.let(implementsTypes::add)
                        while (!isAtEnd() && currentType() == StTokenTypes.COMMA) {
                            pos++
                            parseQualifiedName()?.let(implementsTypes::add)
                        }
                    }

                    StTokenTypes.COLON -> {
                        pos++
                        returnType = parseTypeRef()
                    }

                    else -> break
                }
            }

            val variables = mutableListOf<TcVariableSymbol>()
            val members = mutableListOf<TcMemberSymbol>()

            // Parse POU VAR blocks, skip implementation statements, and parse nested METHOD/PROPERTY/ACTION members
            while (!isAtEnd()) {
                val t = currentType()
                if (t == endKeyword) {
                    pos++
                    break
                }
                if (t in TOP_LEVEL_DECL_TOKENS || t == StTokenTypes.KW_VAR_GLOBAL) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    if (isPragmasFollowedByTopLevel()) {
                        break
                    }
                    pos++
                    continue
                }
                if (t in POU_MEMBER_TOKENS) {
                    val memberDoc = extractLeadingDoc(pos)
                    val member = when (t) {
                        StTokenTypes.KW_METHOD -> parseMethod(pouName, memberDoc)
                        StTokenTypes.KW_PROPERTY -> parseProperty(pouName, memberDoc)
                        else -> parseAction(pouName, memberDoc)
                    }
                    if (member != null) {
                        members.add(member)
                    }
                    continue
                }
                if (t in VAR_BLOCK_SCOPE_MAP.keys) {
                    variables.addAll(parseVarBlock(ownerName = pouName))
                    continue
                }
                pos++
            }

            return TcTypeSymbol(
                name = pouName,
                kind = kind,
                filePath = filePath,
                extendsType = extendsType,
                implementsTypes = implementsTypes,
                returnType = returnType,
                variables = variables,
                members = members,
                documentation = documentation,
                location = location,
            )
        }

        private fun parseInterface(documentation: String?): TcTypeSymbol? {
            pos++ // consume INTERFACE
            consumePouModifiers()

            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) {
                return null
            }
            val nameIndex = pos
            val interfaceName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            var extendsType: String? = null
            val additionalBaseInterfaces = mutableListOf<String>()

            if (!isAtEnd() && peekType() == StTokenTypes.KW_EXTENDS) {
                pos++
                extendsType = parseQualifiedName()
                while (!isAtEnd() && peekType() == StTokenTypes.COMMA) {
                    pos++
                    parseQualifiedName()?.let(additionalBaseInterfaces::add)
                }
            }

            val members = mutableListOf<TcMemberSymbol>()
            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_INTERFACE) {
                    pos++
                    break
                }
                if (t in TOP_LEVEL_DECL_TOKENS || t == StTokenTypes.KW_VAR_GLOBAL) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    if (isPragmasFollowedByTopLevel()) {
                        break
                    }
                    pos++
                    continue
                }
                when (t) {
                    StTokenTypes.KW_METHOD -> {
                        val doc = extractLeadingDoc(pos)
                        parseMethod(interfaceName, doc)?.let(members::add)
                    }

                    StTokenTypes.KW_PROPERTY -> {
                        val doc = extractLeadingDoc(pos)
                        parseProperty(interfaceName, doc)?.let(members::add)
                    }

                    else -> pos++
                }
            }

            return TcTypeSymbol(
                name = interfaceName,
                kind = TcSymbolKind.INTERFACE,
                filePath = filePath,
                extendsType = extendsType,
                implementsTypes = additionalBaseInterfaces,
                members = members,
                documentation = documentation,
                location = location,
            )
        }

        // ---------------------------------------------------------------------
        // POU & INTERFACE Members: METHOD, PROPERTY, ACTION
        // ---------------------------------------------------------------------

        private fun parseMethod(ownerName: String, documentation: String?): TcMemberSymbol? {
            pos++ // consume METHOD
            val accessModifier = consumePouModifiers()

            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) {
                return null
            }
            val nameIndex = pos
            val methodName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            var returnType: String? = null
            if (!isAtEnd() && peekType() == StTokenTypes.COLON) {
                pos++
                returnType = parseTypeRef()
            }

            val parameters = mutableListOf<TcVariableSymbol>()
            val localVars = mutableListOf<TcVariableSymbol>()
            val memberOwner = "$ownerName.$methodName"

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_METHOD) {
                    pos++
                    break
                }
                if (isMemberRecoveryBoundary(t)) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    if (isPragmasFollowedByMemberOrTopLevel()) {
                        break
                    }
                    pos++
                    continue
                }
                if (t in VAR_BLOCK_SCOPE_MAP.keys && t != StTokenTypes.KW_VAR_GLOBAL) {
                    val vars = parseVarBlock(ownerName = memberOwner)
                    for (variable in vars) {
                        if (variable.isParameter) {
                            parameters.add(variable)
                        } else {
                            localVars.add(variable)
                        }
                    }
                    continue
                }
                pos++
            }

            return TcMemberSymbol(
                name = methodName,
                kind = TcSymbolKind.METHOD,
                ownerName = ownerName,
                returnType = returnType,
                accessModifier = accessModifier,
                parameters = parameters,
                localVars = localVars,
                documentation = documentation,
                location = location,
            )
        }

        private fun parseProperty(ownerName: String, documentation: String?): TcMemberSymbol? {
            pos++ // consume PROPERTY
            val accessModifier = consumePouModifiers()

            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) {
                return null
            }
            val nameIndex = pos
            val propertyName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            var returnType: String? = null
            if (!isAtEnd() && peekType() == StTokenTypes.COLON) {
                pos++
                returnType = parseTypeRef()
            }

            var hasGetter = false
            var hasSetter = false
            val localVars = mutableListOf<TcVariableSymbol>()
            val memberOwner = "$ownerName.$propertyName"

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_PROPERTY) {
                    pos++
                    break
                }
                if (isMemberRecoveryBoundary(t)) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    if (isPragmasFollowedByMemberOrTopLevel()) {
                        break
                    }
                    pos++
                    continue
                }
                when (t) {
                    StTokenTypes.KW_GET -> {
                        hasGetter = true
                        pos++
                        consumeAccessModifiers()
                        parsePropertyAccessorBody(StTokenTypes.KW_END_GET, StTokenTypes.KW_SET, memberOwner, localVars)
                    }

                    StTokenTypes.KW_SET -> {
                        hasSetter = true
                        pos++
                        consumeAccessModifiers()
                        parsePropertyAccessorBody(StTokenTypes.KW_END_SET, StTokenTypes.KW_GET, memberOwner, localVars)
                    }

                    else -> pos++
                }
            }

            return TcMemberSymbol(
                name = propertyName,
                kind = TcSymbolKind.PROPERTY,
                ownerName = ownerName,
                returnType = returnType,
                accessModifier = accessModifier,
                localVars = localVars,
                hasGetter = hasGetter,
                hasSetter = hasSetter,
                documentation = documentation,
                location = location,
            )
        }

        private fun parsePropertyAccessorBody(
            endToken: IElementType,
            siblingAccessorToken: IElementType,
            ownerName: String,
            localVars: MutableList<TcVariableSymbol>,
        ) {
            while (!isAtEnd()) {
                val t = currentType()
                if (t == endToken) {
                    pos++
                    break
                }
                if (t == siblingAccessorToken || t == StTokenTypes.KW_END_PROPERTY || isMemberRecoveryBoundary(t)) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    if (isPragmasFollowedByMemberOrTopLevel()) {
                        break
                    }
                    pos++
                    continue
                }
                if (t in VAR_BLOCK_SCOPE_MAP.keys && t != StTokenTypes.KW_VAR_GLOBAL) {
                    localVars.addAll(parseVarBlock(ownerName = ownerName))
                    continue
                }
                pos++
            }
        }

        private fun parseAction(ownerName: String, documentation: String?): TcMemberSymbol? {
            pos++ // consume ACTION
            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) {
                return null
            }
            val nameIndex = pos
            val actionName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            if (!isAtEnd() && peekType() == StTokenTypes.COLON) {
                pos++
            }

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_ACTION) {
                    pos++
                    break
                }
                if (isMemberRecoveryBoundary(t)) {
                    break
                }
                if (t == StTokenTypes.PRAGMA && isPragmasFollowedByMemberOrTopLevel()) {
                    break
                }
                pos++
            }

            return TcMemberSymbol(
                name = actionName,
                kind = TcSymbolKind.ACTION,
                ownerName = ownerName,
                documentation = documentation,
                location = location,
            )
        }

        // ---------------------------------------------------------------------
        // DUT / TYPE Declarations (STRUCT, UNION, ENUM, ALIAS)
        // ---------------------------------------------------------------------

        private fun parseTypeBlock(
            blockQualifiedOnly: Boolean,
            blockDocumentation: String?,
        ): List<TcTypeSymbol> {
            pos++ // consume TYPE
            val result = mutableListOf<TcTypeSymbol>()
            val itemPragmas = mutableListOf<String>()
            var isFirstItem = true

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_TYPE) {
                    pos++
                    if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                        pos++
                    }
                    break
                }
                if (t in TOP_LEVEL_DECL_TOKENS || t in POU_MEMBER_TOKENS || t in VAR_BLOCK_SCOPE_MAP.keys) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    itemPragmas.add(tokenText(pos))
                    pos++
                    continue
                }
                if (t != StTokenTypes.IDENTIFIER) {
                    itemPragmas.clear()
                    pos++
                    continue
                }

                val itemQualifiedOnly = blockQualifiedOnly || hasQualifiedOnlyPragma(itemPragmas)
                val itemDoc = extractLeadingDoc(pos) ?: if (isFirstItem) blockDocumentation else null
                itemPragmas.clear()
                isFirstItem = false

                val parsed = parseTypeDefinition(itemQualifiedOnly, itemDoc)
                if (parsed != null) {
                    result.add(parsed)
                }
            }

            return result
        }

        private fun parseTypeDefinition(
            qualifiedOnly: Boolean,
            documentation: String?,
        ): TcTypeSymbol? {
            val nameIndex = pos
            val typeName = tokenText(nameIndex)
            val location = locationOfToken(nameIndex)
            pos++

            var extendsType: String? = null
            if (!isAtEnd() && peekType() == StTokenTypes.KW_EXTENDS) {
                pos++
                extendsType = parseQualifiedName()
            }

            if (isAtEnd() || peekType() != StTokenTypes.COLON) {
                return null
            }
            pos++ // consume ':'

            if (isAtEnd()) return null

            return when (peekType()) {
                StTokenTypes.KW_STRUCT -> parseStructTypeDef(typeName, extendsType, qualifiedOnly, documentation, location)
                StTokenTypes.KW_UNION -> parseUnionTypeDef(typeName, qualifiedOnly, documentation, location)
                StTokenTypes.LPAREN -> parseParenthesizedEnumTypeDef(typeName, qualifiedOnly, documentation, location)
                StTokenTypes.IDENTIFIER -> {
                    if (isExplicitEnumBlockStart()) {
                        parseExplicitEnumTypeDef(typeName, qualifiedOnly, documentation, location)
                    } else {
                        parseAliasTypeDef(typeName, qualifiedOnly, documentation, location)
                    }
                }
                else -> parseAliasTypeDef(typeName, qualifiedOnly, documentation, location)
            }
        }

        private fun parseStructTypeDef(
            typeName: String,
            extendsType: String?,
            qualifiedOnly: Boolean,
            documentation: String?,
            location: TcSymbolLocation,
        ): TcTypeSymbol {
            pos++ // consume STRUCT
            val fields = parseVariableDeclarations(
                scope = TcVarScope.FIELD,
                isConstant = false,
                isRetain = false,
                ownerName = typeName,
                endTokens = setOf(StTokenTypes.KW_END_STRUCT, StTokenTypes.KW_END_TYPE),
            )
            if (!isAtEnd() && peekType() == StTokenTypes.KW_END_STRUCT) {
                pos++
            }
            if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                pos++
            }
            return TcTypeSymbol(
                name = typeName,
                kind = TcSymbolKind.STRUCT,
                filePath = filePath,
                extendsType = extendsType,
                qualifiedOnly = qualifiedOnly,
                variables = fields,
                documentation = documentation,
                location = location,
            )
        }

        private fun parseUnionTypeDef(
            typeName: String,
            qualifiedOnly: Boolean,
            documentation: String?,
            location: TcSymbolLocation,
        ): TcTypeSymbol {
            pos++ // consume UNION
            val fields = parseVariableDeclarations(
                scope = TcVarScope.FIELD,
                isConstant = false,
                isRetain = false,
                ownerName = typeName,
                endTokens = setOf(StTokenTypes.KW_END_UNION, StTokenTypes.KW_END_TYPE),
            )
            if (!isAtEnd() && peekType() == StTokenTypes.KW_END_UNION) {
                pos++
            }
            if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                pos++
            }
            return TcTypeSymbol(
                name = typeName,
                kind = TcSymbolKind.UNION,
                filePath = filePath,
                qualifiedOnly = qualifiedOnly,
                variables = fields,
                documentation = documentation,
                location = location,
            )
        }

        private fun parseParenthesizedEnumTypeDef(
            typeName: String,
            qualifiedOnly: Boolean,
            documentation: String?,
            location: TcSymbolLocation,
        ): TcTypeSymbol {
            pos++ // consume '('
            val values = mutableListOf<TcEnumValueSymbol>()

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.RPAREN) {
                    pos++
                    break
                }
                if (t == StTokenTypes.KW_END_TYPE || t in TOP_LEVEL_DECL_TOKENS) {
                    break
                }
                if (t == StTokenTypes.PRAGMA || t == StTokenTypes.COMMA) {
                    pos++
                    continue
                }
                if (t != StTokenTypes.IDENTIFIER) {
                    pos++
                    continue
                }
                val valIndex = pos
                val valName = tokenText(valIndex)
                val valLocation = locationOfToken(valIndex)
                pos++

                var explicitValue: String? = null
                if (!isAtEnd() && peekType() == StTokenTypes.ASSIGN) {
                    pos++
                    explicitValue = consumeBalancedExpression(
                        stopTokens = setOf(StTokenTypes.COMMA, StTokenTypes.RPAREN, StTokenTypes.KW_END_TYPE),
                    )
                }

                values.add(
                    TcEnumValueSymbol(
                        name = valName,
                        ownerEnumName = typeName,
                        explicitValue = explicitValue,
                        location = valLocation,
                    ),
                )

                if (!isAtEnd() && peekType() == StTokenTypes.COMMA) {
                    pos++
                }
            }

            // Optional underlying base type (e.g. UINT, INT, DINT)
            if (!isAtEnd()) {
                val nextType = peekType()
                val isBaseType = nextType == StTokenTypes.BUILTIN_TYPE ||
                    (
                        nextType == StTokenTypes.IDENTIFIER &&
                            peekType(1) != StTokenTypes.COLON &&
                            peekType(1) != StTokenTypes.KW_EXTENDS
                        )
                if (isBaseType) {
                    parseTypeRef()
                }
            }

            // Optional default initializer `:= DefaultMember`
            if (!isAtEnd() && peekType() == StTokenTypes.ASSIGN) {
                pos++
                consumeBalancedExpression(stopTokens = setOf(StTokenTypes.SEMICOLON, StTokenTypes.KW_END_TYPE))
            }

            if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                pos++
            }

            return TcTypeSymbol(
                name = typeName,
                kind = TcSymbolKind.ENUM,
                filePath = filePath,
                qualifiedOnly = qualifiedOnly,
                enumValues = values,
                documentation = documentation,
                location = location,
            )
        }

        private fun isExplicitEnumBlockStart(): Boolean {
            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) return false
            if (!tokenText(pos).equals("ENUM", ignoreCase = true)) return false
            val next = peekType(1) ?: return false
            return next != StTokenTypes.SEMICOLON && next != StTokenTypes.ASSIGN && next != StTokenTypes.KW_END_TYPE
        }

        private fun parseExplicitEnumTypeDef(
            typeName: String,
            qualifiedOnly: Boolean,
            documentation: String?,
            location: TcSymbolLocation,
        ): TcTypeSymbol {
            pos++ // consume ENUM identifier
            val values = mutableListOf<TcEnumValueSymbol>()

            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.KW_END_TYPE || t in TOP_LEVEL_DECL_TOKENS) {
                    break
                }
                if (t == StTokenTypes.IDENTIFIER && tokenText(pos).equals("END_ENUM", ignoreCase = true)) {
                    pos++
                    break
                }
                if (t == StTokenTypes.PRAGMA || t == StTokenTypes.COMMA || t == StTokenTypes.SEMICOLON) {
                    pos++
                    continue
                }
                if (t != StTokenTypes.IDENTIFIER) {
                    pos++
                    continue
                }
                val valIndex = pos
                val valName = tokenText(valIndex)
                val valLocation = locationOfToken(valIndex)
                pos++

                var explicitValue: String? = null
                if (!isAtEnd() && peekType() == StTokenTypes.ASSIGN) {
                    pos++
                    explicitValue = consumeExplicitEnumValueExpr()
                }

                values.add(
                    TcEnumValueSymbol(
                        name = valName,
                        ownerEnumName = typeName,
                        explicitValue = explicitValue,
                        location = valLocation,
                    ),
                )

                if (!isAtEnd() && (peekType() == StTokenTypes.COMMA || peekType() == StTokenTypes.SEMICOLON)) {
                    pos++
                }
            }

            if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                pos++
            }

            return TcTypeSymbol(
                name = typeName,
                kind = TcSymbolKind.ENUM,
                filePath = filePath,
                qualifiedOnly = qualifiedOnly,
                enumValues = values,
                documentation = documentation,
                location = location,
            )
        }

        private fun consumeExplicitEnumValueExpr(): String? {
            val startPos = pos
            var parenDepth = 0
            var bracketDepth = 0
            while (!isAtEnd()) {
                val t = peekType()
                if (parenDepth == 0 && bracketDepth == 0) {
                    if (t == StTokenTypes.COMMA || t == StTokenTypes.SEMICOLON || t == StTokenTypes.KW_END_TYPE) {
                        break
                    }
                    if (t == StTokenTypes.IDENTIFIER && tokenText(pos).equals("END_ENUM", ignoreCase = true)) {
                        break
                    }
                }
                when (t) {
                    StTokenTypes.LPAREN -> parenDepth++
                    StTokenTypes.RPAREN -> if (parenDepth > 0) parenDepth--
                    StTokenTypes.LBRACKET -> bracketDepth++
                    StTokenTypes.RBRACKET -> if (bracketDepth > 0) bracketDepth--
                }
                pos++
            }
            if (pos <= startPos) return null
            return sliceNormalized(startPos, pos - 1)
        }

        private fun parseAliasTypeDef(
            typeName: String,
            qualifiedOnly: Boolean,
            documentation: String?,
            location: TcSymbolLocation,
        ): TcTypeSymbol? {
            val targetType = parseTypeRef()
            if (!isAtEnd() && peekType() == StTokenTypes.ASSIGN) {
                pos++
                consumeBalancedExpression(stopTokens = setOf(StTokenTypes.SEMICOLON, StTokenTypes.KW_END_TYPE))
            }
            if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                pos++
            }
            if (targetType.isNullOrBlank()) return null

            return TcTypeSymbol(
                name = typeName,
                kind = TcSymbolKind.ALIAS,
                filePath = filePath,
                qualifiedOnly = qualifiedOnly,
                aliasTarget = targetType,
                documentation = documentation,
                location = location,
            )
        }

        // ---------------------------------------------------------------------
        // VAR Blocks & Variable Declarations
        // ---------------------------------------------------------------------

        private fun parseVarBlock(ownerName: String?): List<TcVariableSymbol> {
            if (isAtEnd()) return emptyList()
            val scope = VAR_BLOCK_SCOPE_MAP[currentType()] ?: return emptyList()
            pos++ // consume VAR* keyword

            var isConstant = scope == TcVarScope.VAR_CONSTANT
            var isRetain = false

            while (!isAtEnd()) {
                when (currentType()) {
                    StTokenTypes.KW_CONSTANT -> {
                        isConstant = true
                        pos++
                    }

                    StTokenTypes.KW_RETAIN, StTokenTypes.KW_PERSISTENT -> {
                        isRetain = true
                        pos++
                    }

                    in ACCESS_MODIFIER_TOKENS -> pos++
                    else -> break
                }
            }

            val vars = parseVariableDeclarations(
                scope = scope,
                isConstant = isConstant,
                isRetain = isRetain,
                ownerName = ownerName,
                endTokens = setOf(StTokenTypes.KW_END_VAR),
            )

            if (!isAtEnd() && peekType() == StTokenTypes.KW_END_VAR) {
                pos++
            }
            return vars
        }

        private fun parseVariableDeclarations(
            scope: TcVarScope,
            isConstant: Boolean,
            isRetain: Boolean,
            ownerName: String?,
            endTokens: Set<IElementType>,
        ): List<TcVariableSymbol> {
            val result = mutableListOf<TcVariableSymbol>()

            while (!isAtEnd()) {
                val t = currentType()
                if (t in endTokens || t in VAR_BLOCK_END_TOKENS) {
                    break
                }
                if (t == StTokenTypes.PRAGMA) {
                    pos++
                    continue
                }
                if (t != StTokenTypes.IDENTIFIER) {
                    pos++
                    continue
                }

                val firstIdentPos = pos
                val names = mutableListOf<Pair<String, TcSymbolLocation>>()
                names.add(tokenText(pos) to locationOfToken(pos))
                pos++

                while (!isAtEnd() && peekType() == StTokenTypes.COMMA) {
                    pos++
                    if (!isAtEnd() && peekType() == StTokenTypes.IDENTIFIER) {
                        names.add(tokenText(pos) to locationOfToken(pos))
                        pos++
                    } else {
                        break
                    }
                }

                var directAddress: String? = null
                if (!isAtEnd() && peekType() == StTokenTypes.KW_AT) {
                    pos++
                    if (!isAtEnd() && peekType() == StTokenTypes.DIRECT_ADDRESS) {
                        directAddress = tokenText(pos)
                        pos++
                    }
                }

                if (isAtEnd() || peekType() != StTokenTypes.COLON) {
                    skipToNextDeclBoundary(endTokens)
                    continue
                }
                pos++ // consume ':'

                val typeName = parseTypeRef()
                if (typeName.isNullOrBlank()) {
                    skipToNextDeclBoundary(endTokens)
                    continue
                }

                var initialValue: String? = null
                if (!isAtEnd() && (peekType() == StTokenTypes.ASSIGN || peekType() == StTokenTypes.REF_ASSIGN)) {
                    pos++
                    initialValue = consumeBalancedExpression(stopTokens = setOf(StTokenTypes.SEMICOLON) + endTokens)
                }

                val leadingDoc = extractLeadingDoc(firstIdentPos)
                var trailingDoc: String? = null
                if (!isAtEnd() && peekType() == StTokenTypes.SEMICOLON) {
                    trailingDoc = extractTrailingDoc(pos)
                    pos++
                }
                val doc = combineDocs(leadingDoc, trailingDoc)

                for ((varName, varLoc) in names) {
                    result.add(
                        TcVariableSymbol(
                            name = varName,
                            typeName = typeName,
                            scope = scope,
                            initialValue = initialValue,
                            directAddress = directAddress,
                            isConstant = isConstant,
                            isRetain = isRetain,
                            documentation = doc,
                            ownerName = ownerName,
                            location = varLoc,
                        ),
                    )
                }
            }

            return result
        }

        private fun skipToNextDeclBoundary(endTokens: Set<IElementType>) {
            while (!isAtEnd()) {
                val t = currentType()
                if (t == StTokenTypes.SEMICOLON) {
                    pos++
                    return
                }
                if (t in endTokens || t in VAR_BLOCK_END_TOKENS) {
                    return
                }
                pos++
            }
        }

        // ---------------------------------------------------------------------
        // Type Reference & Expression Helpers
        // ---------------------------------------------------------------------

        private fun parseTypeRef(): String? {
            if (isAtEnd()) return null

            return when (peekType()) {
                StTokenTypes.KW_ARRAY -> {
                    val startPos = pos
                    pos++ // consume ARRAY
                    if (!isAtEnd() && peekType() == StTokenTypes.LBRACKET) {
                        consumeBalanced(StTokenTypes.LBRACKET, StTokenTypes.RBRACKET)
                    }
                    val prefixEnd = pos - 1
                    val arrayPrefix = sliceNormalized(startPos, prefixEnd)
                    if (!isAtEnd() && peekType() == StTokenTypes.KW_OF) {
                        pos++ // consume OF
                        val elemType = parseTypeRef()
                        if (elemType != null) "$arrayPrefix OF $elemType" else arrayPrefix
                    } else {
                        arrayPrefix
                    }
                }

                StTokenTypes.KW_POINTER -> {
                    pos++ // consume POINTER
                    if (!isAtEnd() && peekType() == StTokenTypes.KW_TO) {
                        pos++ // consume TO
                        val target = parseTypeRef()
                        if (target != null) "POINTER TO $target" else "POINTER"
                    } else {
                        "POINTER"
                    }
                }

                StTokenTypes.KW_REFERENCE -> {
                    pos++ // consume REFERENCE
                    if (!isAtEnd() && peekType() == StTokenTypes.KW_TO) {
                        pos++ // consume TO
                        val target = parseTypeRef()
                        if (target != null) "REFERENCE TO $target" else "REFERENCE"
                    } else {
                        "REFERENCE"
                    }
                }

                StTokenTypes.KW_STRING, StTokenTypes.KW_WSTRING -> {
                    val startPos = pos
                    pos++
                    if (!isAtEnd() && peekType() == StTokenTypes.LPAREN) {
                        consumeBalanced(StTokenTypes.LPAREN, StTokenTypes.RPAREN)
                    } else if (!isAtEnd() && peekType() == StTokenTypes.LBRACKET) {
                        consumeBalanced(StTokenTypes.LBRACKET, StTokenTypes.RBRACKET)
                    }
                    sliceNormalized(startPos, pos - 1)
                }

                StTokenTypes.BUILTIN_TYPE -> {
                    val startPos = pos
                    pos++
                    if (!isAtEnd() && peekType() == StTokenTypes.LPAREN) {
                        consumeBalanced(StTokenTypes.LPAREN, StTokenTypes.RPAREN)
                    }
                    sliceNormalized(startPos, pos - 1)
                }

                StTokenTypes.IDENTIFIER -> {
                    val startPos = pos
                    val qualifiedName = parseQualifiedName() ?: return null
                    if (!isAtEnd() && peekType() == StTokenTypes.LPAREN) {
                        val isSubrange = lookaheadParenContainsRange()
                        consumeBalanced(StTokenTypes.LPAREN, StTokenTypes.RPAREN)
                        if (isSubrange) {
                            sliceNormalized(startPos, pos - 1)
                        } else {
                            // FB_init constructor arguments (e.g. FB_Motor(nAxisId := 1)) are not part of the type name
                            qualifiedName
                        }
                    } else {
                        qualifiedName
                    }
                }

                else -> null
            }
        }

        private fun parseQualifiedName(): String? {
            if (isAtEnd() || peekType() != StTokenTypes.IDENTIFIER) return null
            val sb = StringBuilder(tokenText(pos))
            pos++
            while (!isAtEnd() && peekType() == StTokenTypes.DOT && peekType(1) == StTokenTypes.IDENTIFIER) {
                pos++ // consume '.'
                sb.append('.').append(tokenText(pos))
                pos++ // consume IDENTIFIER
            }
            return sb.toString()
        }

        private fun lookaheadParenContainsRange(): Boolean {
            var depth = 0
            var i = pos
            while (i < codeRawIndices.size) {
                val t = rawTokens[codeRawIndices[i]].type
                when (t) {
                    StTokenTypes.LPAREN -> depth++
                    StTokenTypes.RPAREN -> {
                        depth--
                        if (depth <= 0) return false
                    }
                    StTokenTypes.RANGE -> if (depth == 1) return true
                    StTokenTypes.SEMICOLON -> return false
                }
                i++
            }
            return false
        }

        private fun consumeBalanced(openType: IElementType, closeType: IElementType) {
            if (isAtEnd() || peekType() != openType) return
            var depth = 0
            while (!isAtEnd()) {
                val t = peekType()
                if (t == openType) {
                    depth++
                } else if (t == closeType) {
                    depth--
                    pos++
                    if (depth <= 0) return
                    continue
                } else if (t == StTokenTypes.SEMICOLON && depth == 0) {
                    return
                }
                pos++
            }
        }

        private fun consumeBalancedExpression(stopTokens: Set<IElementType>): String? {
            val startPos = pos
            var parenDepth = 0
            var bracketDepth = 0

            while (!isAtEnd()) {
                val t = currentType()
                if (parenDepth == 0 && bracketDepth == 0 && (t in stopTokens || t in VAR_BLOCK_END_TOKENS)) {
                    break
                }
                when (t) {
                    StTokenTypes.LPAREN -> parenDepth++
                    StTokenTypes.RPAREN -> {
                        if (parenDepth == 0 && StTokenTypes.RPAREN in stopTokens) break
                        if (parenDepth > 0) parenDepth--
                    }
                    StTokenTypes.LBRACKET -> bracketDepth++
                    StTokenTypes.RBRACKET -> if (bracketDepth > 0) bracketDepth--
                }
                pos++
            }

            if (pos <= startPos) return null
            return sliceNormalized(startPos, pos - 1)
        }

        // ---------------------------------------------------------------------
        // Modifier, Pragma & Boundary Helpers
        // ---------------------------------------------------------------------

        private fun consumePouModifiers(): String? {
            var accessModifier: String? = null
            while (!isAtEnd()) {
                val t = currentType()
                if (t !in POU_MODIFIER_TOKENS) break
                if (accessModifier == null && t in ACCESS_MODIFIER_TOKENS) {
                    accessModifier = tokenText(pos).uppercase(Locale.ROOT)
                }
                pos++
            }
            return accessModifier
        }

        private fun consumeAccessModifiers() {
            while (!isAtEnd() && currentType() in ACCESS_MODIFIER_TOKENS) {
                pos++
            }
        }

        private fun isMemberRecoveryBoundary(t: IElementType): Boolean =
            t in POU_MEMBER_TOKENS ||
                t in TOP_LEVEL_DECL_TOKENS ||
                t == StTokenTypes.KW_VAR_GLOBAL ||
                t == StTokenTypes.KW_END_PROGRAM ||
                t == StTokenTypes.KW_END_FUNCTION_BLOCK ||
                t == StTokenTypes.KW_END_FUNCTION ||
                t == StTokenTypes.KW_END_INTERFACE

        private fun isPragmasFollowedByTopLevel(): Boolean {
            var look = pos
            while (look < codeRawIndices.size && rawTokens[codeRawIndices[look]].type == StTokenTypes.PRAGMA) {
                look++
            }
            if (look >= codeRawIndices.size) return false
            val nextType = rawTokens[codeRawIndices[look]].type
            return nextType in TOP_LEVEL_DECL_TOKENS || nextType == StTokenTypes.KW_VAR_GLOBAL
        }

        private fun isPragmasFollowedByMemberOrTopLevel(): Boolean {
            var look = pos
            while (look < codeRawIndices.size && rawTokens[codeRawIndices[look]].type == StTokenTypes.PRAGMA) {
                look++
            }
            if (look >= codeRawIndices.size) return false
            return isMemberRecoveryBoundary(rawTokens[codeRawIndices[look]].type)
        }

        private fun hasQualifiedOnlyPragma(pragmas: List<String>): Boolean =
            pragmas.any { QUALIFIED_ONLY_PRAGMA_REGEX.matches(it) }

        // ---------------------------------------------------------------------
        // Documentation Comment Extraction
        // ---------------------------------------------------------------------

        private fun extractLeadingDoc(codePos: Int): String? {
            if (codePos < 0 || codePos >= codeRawIndices.size) return null
            val targetRawIdx = codeRawIndices[codePos]
            var anchorStartLine = lineIndex.lineOf(rawTokens[targetRawIdx].start)

            val collected = mutableListOf<String>()
            var idx = targetRawIdx - 1

            while (idx >= 0) {
                val tok = rawTokens[idx]
                val tokEndLine = lineIndex.lineOf((tok.end - 1).coerceAtLeast(tok.start))
                val tokStartLine = lineIndex.lineOf(tok.start)

                if (anchorStartLine - tokEndLine > 1) {
                    break
                }

                when (tok.type) {
                    StTokenTypes.PRAGMA -> {
                        val pragmaText = rawText(tok)
                        if (pragmaText.startsWith("{endregion", ignoreCase = true) ||
                            pragmaText.startsWith("{region", ignoreCase = true)
                        ) {
                            break
                        }
                        anchorStartLine = tokStartLine
                        idx--
                    }

                    StTokenTypes.LINE_COMMENT, StTokenTypes.BLOCK_COMMENT -> {
                        if (consumedComments[idx]) break
                        // Do not steal an inline trailing comment that shares a line with an earlier code token
                        if (hasPrecedingNonCommentOnLine(idx, tokStartLine)) break

                        val cleaned = cleanComment(rawText(tok))
                        if (cleaned.isNotEmpty()) {
                            collected.add(cleaned)
                        }
                        anchorStartLine = tokStartLine
                        idx--
                    }

                    else -> break
                }
            }

            if (collected.isEmpty()) return null
            return collected.asReversed().joinToString("\n")
        }

        private fun extractTrailingDoc(anchorCodePos: Int): String? {
            if (anchorCodePos < 0 || anchorCodePos >= codeRawIndices.size) return null
            val anchorRawIdx = codeRawIndices[anchorCodePos]
            val anchorLine = lineIndex.lineOf(rawTokens[anchorRawIdx].end - 1)

            val collected = mutableListOf<String>()
            var idx = anchorRawIdx + 1
            while (idx < rawTokens.size) {
                val tok = rawTokens[idx]
                val tokStartLine = lineIndex.lineOf(tok.start)
                if (tokStartLine != anchorLine) break
                if (tok.type == StTokenTypes.LINE_COMMENT || tok.type == StTokenTypes.BLOCK_COMMENT) {
                    consumedComments[idx] = true
                    val cleaned = cleanComment(rawText(tok))
                    if (cleaned.isNotEmpty()) {
                        collected.add(cleaned)
                    }
                    idx++
                } else {
                    break
                }
            }

            return collected.takeIf { it.isNotEmpty() }?.joinToString(" ")
        }

        private fun hasPrecedingNonCommentOnLine(commentRawIdx: Int, commentStartLine: Int): Boolean {
            var i = commentRawIdx - 1
            while (i >= 0) {
                val prev = rawTokens[i]
                val prevEndLine = lineIndex.lineOf((prev.end - 1).coerceAtLeast(prev.start))
                if (prevEndLine < commentStartLine) return false
                if (prev.type != StTokenTypes.LINE_COMMENT && prev.type != StTokenTypes.BLOCK_COMMENT) {
                    return true
                }
                i--
            }
            return false
        }

        private fun cleanComment(raw: String): String {
            val trimmed = raw.trim()
            return when {
                trimmed.startsWith("///") -> trimmed.removePrefix("///").trim()
                trimmed.startsWith("//") -> trimmed.removePrefix("//").trim()
                trimmed.startsWith("(*") -> {
                    val inner = trimmed.removePrefix("(*").let {
                        if (it.endsWith("*)")) it.dropLast(2) else it
                    }
                    cleanBlockLines(inner)
                }

                trimmed.startsWith("/*") -> {
                    val inner = trimmed.removePrefix("/*").let {
                        if (it.endsWith("*/")) it.dropLast(2) else it
                    }
                    cleanBlockLines(inner)
                }

                else -> trimmed
            }
        }

        private fun cleanBlockLines(inner: String): String {
            val lines = inner.lines().map { line ->
                line.trim().removePrefix("*").trim()
            }
            val firstNonBlank = lines.indexOfFirst { it.isNotEmpty() }
            if (firstNonBlank == -1) return ""
            val lastNonBlank = lines.indexOfLast { it.isNotEmpty() }
            return lines.subList(firstNonBlank, lastNonBlank + 1).joinToString("\n")
        }

        private fun combineDocs(leading: String?, trailing: String?): String? =
            when {
                !leading.isNullOrBlank() && !trailing.isNullOrBlank() -> "$leading\n$trailing"
                !leading.isNullOrBlank() -> leading
                !trailing.isNullOrBlank() -> trailing
                else -> null
            }

        // ---------------------------------------------------------------------
        // Low-Level Token Accessors
        // ---------------------------------------------------------------------

        private fun isAtEnd(): Boolean = pos >= codeRawIndices.size

        private fun currentType(): IElementType = rawTokens[codeRawIndices[pos]].type

        private fun peekType(offset: Int = 0): IElementType? {
            val target = pos + offset
            if (target < 0 || target >= codeRawIndices.size) return null
            return rawTokens[codeRawIndices[target]].type
        }

        private fun tokenText(codePos: Int): String = rawText(rawTokens[codeRawIndices[codePos]])

        private fun rawText(tok: RawToken): String = text.substring(tok.start, tok.end)

        private fun locationOfToken(codePos: Int): TcSymbolLocation {
            val tok = rawTokens[codeRawIndices[codePos]]
            return lineIndex.locationOf(filePath, tok.start, tok.end - tok.start)
        }

        private fun sliceNormalized(startCodePos: Int, endCodePos: Int): String {
            if (startCodePos > endCodePos || startCodePos < 0 || endCodePos >= codeRawIndices.size) return ""
            val startRaw = codeRawIndices[startCodePos]
            val endRaw = codeRawIndices[endCodePos]

            // Fast path: no embedded comments or line breaks between start and end
            var hasComments = false
            for (r in startRaw..endRaw) {
                val t = rawTokens[r].type
                if (t == StTokenTypes.LINE_COMMENT || t == StTokenTypes.BLOCK_COMMENT) {
                    hasComments = true
                    break
                }
            }

            if (!hasComments) {
                val rawSlice = text.substring(rawTokens[startRaw].start, rawTokens[endRaw].end).trim()
                return if ('\n' in rawSlice || '\r' in rawSlice || '\t' in rawSlice) {
                    WHITESPACE_RUN_REGEX.replace(rawSlice, " ")
                } else {
                    rawSlice
                }
            }

            val sb = StringBuilder()
            var prevTok: RawToken? = null
            for (r in startRaw..endRaw) {
                val tok = rawTokens[r]
                if (tok.type == StTokenTypes.LINE_COMMENT || tok.type == StTokenTypes.BLOCK_COMMENT) continue
                if (prevTok != null && tok.start > prevTok.end) {
                    sb.append(' ')
                }
                sb.append(rawText(tok))
                prevTok = tok
            }
            return WHITESPACE_RUN_REGEX.replace(sb.toString().trim(), " ")
        }
    }
}
