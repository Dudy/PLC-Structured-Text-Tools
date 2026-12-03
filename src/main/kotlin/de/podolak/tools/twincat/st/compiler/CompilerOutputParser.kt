package de.podolak.tools.twincat.st.compiler

import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.XmlSectionKind

/**
 * Normalizes both structured TwinCAT 3.1 (4024/4026) XAE DTE `ErrorList` items ([XaeErrorItem])
 * and raw `devenv.exe` / `TcXaeShell.exe` / MSBuild / TwinCAT PLC compiler build log output
 * into canonical [CompilerDiagnostic] instances.
 */
object CompilerOutputParser {

    internal enum class SectionHint {
        DECLARATION,
        IMPLEMENTATION,
    }

    internal enum class AccessorHint {
        GET,
        SET,
    }

    internal data class QualifiedObjectRef(
        val objectName: String,
        val memberName: String? = null,
        val accessorHint: AccessorHint? = null,
    )

    private data class ParsedOrigin(
        val filePath: String? = null,
        val fileKind: TcFileKind? = null,
        val objectName: String? = null,
        val memberName: String? = null,
        val accessorHint: AccessorHint? = null,
        val sectionHint: SectionHint? = null,
        val line: Int? = null,
        val column: Int? = null,
    )

    private data class ParsedLocationMeta(
        val cleanedText: String,
        val line: Int? = null,
        val column: Int? = null,
        val sectionHint: SectionHint? = null,
        val embeddedOrigin: ParsedOrigin? = null,
    )

    private val TC_CODE_REGEX = Regex("""\b(C\d{4})\b""", RegexOption.IGNORE_CASE)
    private val GENERAL_CODE_REGEX = Regex(
        """\b(C\d{4}|TC\d{4}|SA\d{4}|MSB\d{4}|CS\d{4}|AD\d{4}|L\d{4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_CODE_PREFIX_REGEX = Regex(
        """^\s*(C\d{4}|TC\d{4}|SA\d{4}|MSB\d{4}|CS\d{4}|AD\d{4}|L\d{4})\s*[:\-]\s*(.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_CODE_SPACE_REGEX = Regex(
        """^\s*(C\d{4}|TC\d{4}|SA\d{4}|MSB\d{4}|CS\d{4}|AD\d{4}|L\d{4})\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val MSBUILD_NODE_PREFIX_REGEX = Regex("""^\d+>\s*""")
    private val LEADING_TIMESTAMP_REGEX = Regex(
        """^(?:\[\d{1,2}:\d{2}:\d{2}(?:[.,]\d{1,3})?\]|\d{1,2}:\d{2}:\d{2}(?:[.,]\d{1,3})?)\s+""",
    )
    private val BANNER_SUMMARY_COUNT_REGEX = Regex(
        """^\d+\s+(?:error|warning|fehler|warnung)(?:\(s\)|\(en\)|s|en)?\.?$""",
        RegexOption.IGNORE_CASE,
    )
    private val BANNER_LINE_REGEX = Regex(
        """^(?:(?:build|rebuild|clean|erstellen|neuerstellung)\s+(?:started|succeeded|failed|gestartet|erfolgreich|fehlgeschlagen)|time\s+elapsed|verstrichene\s+zeit|microsoft\s+\(r\)|copyright\s+\(c\)|compile\s+complete|done\s+building\s+project|compiling\s+plc\s+project|error\s+list\s*:|build\s+output\s*:).*$""",
        RegexOption.IGNORE_CASE,
    )

    private val MSBUILD_LINE_REGEX = Regex(
        """^(.+?)\s*(?:\((\d+)(?:\s*,\s*(\d+)(?:(?:\s*,\s*\d+\s*,\s*\d+)|(?:\s*-\s*\d+))?)?\))?\s*:\s*(fatal\s+error|error|warning|message|info|fehler|warnung|meldung|hinweis)(?:\s+([A-Za-z]{1,4}\d{3,6}))?\s*:\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SEVERITY_START_REGEX = Regex(
        """^(?:fatal\s+error|error|warning|message|info|fehler|warnung|meldung|hinweis)\s+""",
        RegexOption.IGNORE_CASE,
    )
    private val TAB_ERRORLIST_LINE_REGEX = Regex(
        """^(error|warning|message|info|fehler|warnung|meldung|hinweis)\t(?:\d+\t)?([^\t]+)\t([^\t]*)\t(\d*)\t(\d*)(?:\t([^\t]*))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val TWINCAT_MESSAGE_LINE_REGEX = Regex(
        """^(fatal\s+error|error|warning|message|info|fehler|warnung|meldung|hinweis)(?:\s+(\d+))?(?:(\s*:\s*)|\s+)(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_PROJECT_REGEX = Regex("""^(.*?)\s+\[([^\]]+)\]\s*$""")
    private val ORIGIN_TRAILING_PARENS_LOC_REGEX = Regex(
        """^(.+?)\s*\((\d+)(?:\s*,\s*(\d+))?\)\s*$""",
    )
    private val ORIGIN_TRAILING_SECTION_REGEX = Regex(
        """^(.+?)\s*\(\s*(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)\s*\)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val PARENTHESIZED_LOCATION_REGEX = Regex(
        """\(\s*(?:Line|Zeile)\s+(\d+)(?:\s*,\s*(?:Column|Col|Spalte|Pos(?:ition)?)\s+(\d+))?(?:\s*(?:,|\s)\s*(?:\(\s*(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)\s*\)|(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)))?\s*\)""",
        RegexOption.IGNORE_CASE,
    )
    private val BARE_LOCATION_REGEX = Regex(
        """\b(?:Line|Zeile)\s+(\d+)(?:\s*,\s*(?:Column|Col|Spalte|Pos(?:ition)?)\s+(\d+))?(?:\s*(?:,|\s)\s*(?:\(\s*(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)\s*\)|\b(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)\b))?""",
        RegexOption.IGNORE_CASE,
    )
    private val STANDALONE_SECTION_REGEX = Regex(
        """\(\s*(Impl(?:ementation|ementierung)?|Decl(?:aration)?|Dekl(?:aration)?)\s*\)""",
        RegexOption.IGNORE_CASE,
    )

    private val IDENTIFIER_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val DRIVE_PATH_REGEX = Regex("""^[A-Za-z]:[\\/]""")
    private val ALL_CAPS_IDENT_REGEX = Regex("""^[A-Z][A-Z0-9_]+$""")
    private val UNDERSCORE_IDENT_REGEX = Regex("""^[A-Za-z][A-Za-z0-9]*_[A-Za-z0-9_]+$""")
    private val PASCAL_COMPOUND_IDENT_REGEX = Regex("""^[A-Z][a-z0-9]+[A-Z][A-Za-z0-9]*$""")
    private val ACTION_HINT_REGEX = Regex("""\b(?:Action|Aktion)\b""", RegexOption.IGNORE_CASE)
    private val PROPERTY_HINT_REGEX = Regex("""\b(?:Property|Eigenschaft)\b""", RegexOption.IGNORE_CASE)

    private val KNOWN_FILE_EXTENSIONS: Set<String> = setOf(
        ".tcpou",
        ".tcdut",
        ".tcgvl",
        ".st",
        ".iecst",
        ".exp",
        ".plcproj",
        ".tsproj",
        ".tspproj",
        ".sln",
        ".xml",
        ".tctto",
        ".tcvis",
        ".tcio",
        ".tmc",
        ".tpy",
        ".xti",
        ".csproj",
        ".vcxproj",
        ".c",
        ".cpp",
        ".h",
    )

    private val MSBUILD_TOOL_ORIGINS: Set<String> = setOf(
        "exec",
        "msbuild",
        "twincat",
        "plc",
        "tcbuild",
        "tcxaeshell",
        "devenv",
        "csc",
        "vbc",
        "link",
        "cl",
    )

    private val PROSE_STOP_WORDS: Set<String> = setOf(
        "line",
        "zeile",
        "column",
        "col",
        "spalte",
        "pos",
        "position",
        "error",
        "fehler",
        "warning",
        "warnung",
        "message",
        "meldung",
        "info",
        "hint",
        "hinweis",
        "impl",
        "decl",
        "dekl",
        "implementation",
        "declaration",
        "deklaration",
        "implementierung",
        "identifier",
        "bezeichner",
        "type",
        "typ",
        "syntax",
        "file",
        "datei",
        "project",
        "projekt",
        "in",
        "at",
        "of",
        "from",
        "to",
        "for",
        "not",
        "is",
        "are",
        "the",
        "and",
        "or",
        "defined",
        "expected",
        "found",
        "missing",
        "failed",
        "unknown",
        "invalid",
        "nicht",
        "definiert",
        "erwartet",
        "gefunden",
        "unbekannt",
        // IEC 61131-3 elementary types and keywords that frequently appear inside compiler diagnostics
        "bool",
        "byte",
        "word",
        "dword",
        "lword",
        "sint",
        "usint",
        "int",
        "uint",
        "dint",
        "udint",
        "lint",
        "ulint",
        "real",
        "lreal",
        "string",
        "wstring",
        "time",
        "ltime",
        "date",
        "tod",
        "dt",
        "pointer",
        "reference",
        "array",
        "struct",
        "enum",
        "union",
        "true",
        "false",
        "null",
        "var",
        "var_input",
        "var_output",
        "var_in_out",
        "var_temp",
        "var_global",
        "end_var",
        "if",
        "then",
        "else",
        "elsif",
        "end_if",
        "for",
        "end_for",
        "while",
        "end_while",
        "repeat",
        "until",
        "end_repeat",
        "case",
        "end_case",
        "return",
        "exit",
        "continue",
        "xor",
        "mod",
        "public",
        "private",
        "protected",
        "internal",
        "final",
        "abstract",
        "extends",
        "implements",
        "method",
        "end_method",
        "property",
        "end_property",
        "action",
        "end_action",
        "program",
        "function",
        "function_block",
        "interface",
        "end_type",
        "this",
        "super",
    )

    /**
     * Normalizes a single structured [XaeErrorItem] returned from TwinCAT XAE
     * `DTE2.ToolWindows.ErrorList.ErrorItems` into a canonical [CompilerDiagnostic].
     */
    fun fromXaeErrorItem(item: XaeErrorItem): CompilerDiagnostic {
        val severity = parseSeverity(item.level)
        val rawDescription = item.description.trim()
        val code = extractCode(item.code, rawDescription)
        val withoutLeadingCode = stripLeadingCode(rawDescription, code)

        val originFromFile = item.fileName?.let(::parseOrigin)
        val locationMeta = extractLocationMetaFromText(
            text = withoutLeadingCode,
            allowOriginBeforeLocation = true,
            existingObjectName = originFromFile?.objectName,
        )

        val mergedOrigin = mergeOrigins(originFromFile, locationMeta.embeddedOrigin)

        val effectiveLine = when {
            item.line != null && item.line > 0 -> item.line
            locationMeta.line != null -> locationMeta.line
            mergedOrigin?.line != null -> mergedOrigin.line
            item.line != null -> item.line
            else -> null
        }

        val effectiveColumn = when {
            item.column != null && item.column > 0 -> item.column
            locationMeta.column != null -> locationMeta.column
            mergedOrigin?.column != null -> mergedOrigin.column
            item.column != null -> item.column
            else -> null
        }

        val effectiveSectionHint = locationMeta.sectionHint ?: mergedOrigin?.sectionHint
        val section = resolveSection(
            fileKind = mergedOrigin?.fileKind,
            memberName = mergedOrigin?.memberName,
            accessorHint = mergedOrigin?.accessorHint,
            sectionHint = effectiveSectionHint,
            descriptionContext = rawDescription,
        )

        val cleanedMessage = locationMeta.cleanedText.ifBlank {
            withoutLeadingCode.ifBlank { rawDescription }
        }

        return CompilerDiagnostic(
            severity = severity,
            code = code,
            message = cleanedMessage,
            filePath = mergedOrigin?.filePath,
            objectName = mergedOrigin?.objectName,
            memberName = mergedOrigin?.memberName,
            section = section,
            line = effectiveLine,
            column = effectiveColumn,
            projectName = normalizeProjectName(item.project),
        )
    }

    /**
     * Normalizes a sequence/collection of [XaeErrorItem] entries into canonical [CompilerDiagnostic] instances.
     */
    fun fromXaeErrorItems(items: Iterable<XaeErrorItem>): List<CompilerDiagnostic> =
        items.map(::fromXaeErrorItem)

    /**
     * Parses multi-line raw `devenv.exe`, `TcXaeShell.exe`, MSBuild, or TwinCAT PLC compiler output
     * into deduplicated canonical [CompilerDiagnostic] instances, ignoring build banners, timestamps,
     * summaries, and empty lines.
     */
    fun parseBuildOutput(rawOutput: String, nativeXaeOutput: Boolean = false): List<CompilerDiagnostic> {
        if (rawOutput.isBlank()) return emptyList()

        val result = mutableListOf<CompilerDiagnostic>()
        val seenKeys = HashSet<String>()

        for (rawLine in rawOutput.lineSequence()) {
            val diagnostic = parseBuildLine(rawLine, nativeXaeOutput) ?: continue
            val dedupKey = buildDedupKey(diagnostic)
            if (seenKeys.add(dedupKey)) {
                result.add(diagnostic)
            }
        }

        return result
    }

    /**
     * Parses a single line of raw build output into a [CompilerDiagnostic], or returns `null` if the line
     * is blank, a build banner/summary, or does not represent a compiler diagnostic.
     */
    fun parseBuildLine(rawLine: String, nativeXaeOutput: Boolean = false): CompilerDiagnostic? {
        var line = rawLine.removePrefix("\uFEFF").trim()
        if (line.isEmpty()) return null

        line = LEADING_TIMESTAMP_REGEX.replaceFirst(line, "").trimStart()
        line = MSBUILD_NODE_PREFIX_REGEX.replaceFirst(line, "").trimStart()
        line = LEADING_TIMESTAMP_REGEX.replaceFirst(line, "").trimStart()
        if (line.isEmpty()) return null

        if (isBuildBannerOrSummary(line)) return null

        parseTabSeparatedErrorListLine(line)?.let { return it }
        parseMsBuildLine(line, nativeXaeOutput)?.let { return it }
        parseTwinCatOrGenericLine(line)?.let { return it }

        return null
    }

    /**
     * Maps a raw severity level label (e.g. from DTE `ErrorLevel`, MSBuild, or localized English/German logs)
     * to a canonical [DiagnosticSeverity].
     */
    fun parseSeverity(rawLevel: String?): DiagnosticSeverity {
        val normalized = rawLevel?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return DiagnosticSeverity.ERROR

        return when {
            normalized == "warning" ||
                normalized == "warn" ||
                normalized == "medium" ||
                normalized == "warnung" ||
                normalized == "2" ||
                normalized.contains("warn") ||
                normalized.contains("medium") -> DiagnosticSeverity.WARNING

            normalized == "message" ||
                normalized == "info" ||
                normalized == "information" ||
                normalized == "hint" ||
                normalized == "low" ||
                normalized == "meldung" ||
                normalized == "hinweis" ||
                normalized == "nachricht" ||
                normalized == "1" ||
                normalized.contains("info") ||
                normalized.contains("message") ||
                normalized.contains("meldung") ||
                normalized.contains("hinweis") ||
                normalized.contains("hint") ||
                normalized.contains("low") -> DiagnosticSeverity.INFO

            normalized == "error" ||
                normalized == "high" ||
                normalized == "fatal" ||
                normalized == "fatal error" ||
                normalized == "critical" ||
                normalized == "fehler" ||
                normalized == "4" ||
                normalized.contains("error") ||
                normalized.contains("fatal") ||
                normalized.contains("high") ||
                normalized.contains("fehler") -> DiagnosticSeverity.ERROR

            else -> DiagnosticSeverity.INFO
        }
    }

    /**
     * Splits a TwinCAT dot-qualified logical object name (such as `FB_Conveyor.Start`,
     * `FB_Conveyor.TargetSpeed.Get`, `FB_Conveyor.TargetSpeed.Set`, `FB_Conveyor.Act_EmergencyStop`,
     * or `SamplePlc.FB_Conveyor.Start`) into its owning object name, nested member name, and optional
     * property accessor hint.
     */
    internal fun splitQualifiedObjectName(raw: String): QualifiedObjectRef? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val parts = trimmed.split('.')
        if (parts.any { !IDENTIFIER_REGEX.matches(it) }) {
            return null
        }

        return when (parts.size) {
            1 -> QualifiedObjectRef(objectName = parts[0])
            2 -> QualifiedObjectRef(objectName = parts[0], memberName = parts[1])
            3 -> {
                val accessor = parseAccessorHint(parts[2])
                if (accessor != null) {
                    QualifiedObjectRef(
                        objectName = parts[0],
                        memberName = parts[1],
                        accessorHint = accessor,
                    )
                } else {
                    QualifiedObjectRef(
                        objectName = parts[1],
                        memberName = parts[2],
                    )
                }
            }

            else -> {
                val lastAccessor = parseAccessorHint(parts.last())
                if (lastAccessor != null) {
                    QualifiedObjectRef(
                        objectName = parts[parts.size - 3],
                        memberName = parts[parts.size - 2],
                        accessorHint = lastAccessor,
                    )
                } else {
                    QualifiedObjectRef(
                        objectName = parts[parts.size - 2],
                        memberName = parts[parts.size - 1],
                    )
                }
            }
        }
    }

    internal fun parseAccessorHint(token: String?): AccessorHint? = when (token?.trim()?.lowercase()) {
        "get" -> AccessorHint.GET
        "set" -> AccessorHint.SET
        else -> null
    }

    // -------------------------------------------------------------------------
    // Line Format Parsers
    // -------------------------------------------------------------------------

    private fun isBuildBannerOrSummary(line: String): Boolean {
        if (line.startsWith("------") || line.startsWith("======")) return true
        if (BANNER_SUMMARY_COUNT_REGEX.matches(line)) return true
        if (BANNER_LINE_REGEX.matches(line)) return true
        return false
    }

    private fun parseTabSeparatedErrorListLine(line: String): CompilerDiagnostic? {
        val match = TAB_ERRORLIST_LINE_REGEX.matchEntire(line) ?: return null
        val item = XaeErrorItem(
            level = match.groupValues[1],
            description = match.groupValues[2].trim(),
            fileName = match.groupValues[3].trim().takeIf { it.isNotEmpty() },
            line = match.groupValues[4].trim().toIntOrNull(),
            column = match.groupValues[5].trim().toIntOrNull(),
            project = match.groupValues[6].trim().takeIf { it.isNotEmpty() },
        )
        return fromXaeErrorItem(item)
    }

    private fun parseMsBuildLine(line: String, nativeXaeOutput: Boolean): CompilerDiagnostic? {
        val match = MSBUILD_LINE_REGEX.matchEntire(line) ?: return null

        val rawOrigin = match.groupValues[1].trim()
        // Prevent TwinCAT message lines such as "Error 1 C0046: ...: error: ..." from being misread as a file origin.
        if (SEVERITY_START_REGEX.containsMatchIn(rawOrigin)) return null

        val explicitLine = match.groupValues[2].toIntOrNull()
        val explicitCol = match.groupValues[3].toIntOrNull()
        val severity = parseSeverity(match.groupValues[4])
        val explicitCode = match.groupValues[5].trim().takeIf { it.isNotEmpty() }
        val rawMessageAndProject = match.groupValues[6].trim()

        val (rawMessage, projectName) = extractTrailingProject(rawMessageAndProject)
        val code = extractCode(explicitCode, rawMessage)
        val withoutLeadingCode = stripLeadingCode(rawMessage, code)

        val originFromPrefix = if (isMsBuildToolOrigin(rawOrigin) && explicitLine == null) {
            null
        } else {
            parseOrigin(rawOrigin)
        }

        val locationMeta = extractLocationMetaFromText(
            text = withoutLeadingCode,
            allowOriginBeforeLocation = true,
            existingObjectName = originFromPrefix?.objectName,
        )
        val mergedOrigin = mergeOrigins(originFromPrefix, locationMeta.embeddedOrigin)

        val effectiveLine = explicitLine ?: locationMeta.line ?: mergedOrigin?.line
        val effectiveCol = explicitCol ?: locationMeta.column ?: mergedOrigin?.column
        val effectiveSectionHint = locationMeta.sectionHint ?: mergedOrigin?.sectionHint

        val section = resolveSection(
            fileKind = mergedOrigin?.fileKind,
            memberName = mergedOrigin?.memberName,
            accessorHint = mergedOrigin?.accessorHint,
            sectionHint = effectiveSectionHint,
            descriptionContext = rawMessage,
        )

        val cleanedMessage = locationMeta.cleanedText.ifBlank {
            withoutLeadingCode.ifBlank { rawMessage }
        }

        return CompilerDiagnostic(
            severity = severity,
            code = code,
            message = cleanedMessage,
            filePath = mergedOrigin?.filePath,
            objectName = mergedOrigin?.objectName,
            memberName = mergedOrigin?.memberName,
            section = section,
            line = effectiveLine,
            column = effectiveCol,
            projectName = projectName,
            // XAE reports a top-level POU file location in the combined ST document.
            isProjectedLine = nativeXaeOutput && explicitLine != null &&
                effectiveSectionHint == null && mergedOrigin?.memberName == null &&
                rawOrigin.endsWith(".TcPOU", ignoreCase = true),
        )
    }

    private fun parseTwinCatOrGenericLine(line: String): CompilerDiagnostic? {
        val match = TWINCAT_MESSAGE_LINE_REGEX.matchEntire(line) ?: return null

        val severity = parseSeverity(match.groupValues[1])
        val itemIndex = match.groupValues[2].takeIf { it.isNotEmpty() }
        val hasDirectColon = match.groupValues[3].isNotEmpty()
        val rawBodyAndProject = match.groupValues[4].trim()
        if (rawBodyAndProject.isEmpty()) return null

        val (rawBody, projectName) = extractTrailingProject(rawBodyAndProject)
        val leadingCodeMatch = LEADING_CODE_PREFIX_REGEX.matchEntire(rawBody)
            ?: LEADING_CODE_SPACE_REGEX.matchEntire(rawBody)
        val leadingCode = leadingCodeMatch?.groupValues?.get(1)?.uppercase()
        val bodyAfterCode = leadingCodeMatch?.groupValues?.get(2)?.trim() ?: rawBody

        val locationMeta = extractLocationMetaFromText(
            text = bodyAfterCode,
            allowOriginBeforeLocation = true,
            existingObjectName = null,
        )

        val hasLocation = locationMeta.line != null
        val extractedCode = leadingCode ?: extractCode(null, rawBody)

        // Filter out prose lines like "Warning level is set to 4" or "Error occurred during cleanup".
        val isRecognizedDiagnostic = leadingCode != null ||
            hasLocation ||
            itemIndex != null ||
            hasDirectColon ||
            extractedCode != null
        if (!isRecognizedDiagnostic) return null

        val origin = locationMeta.embeddedOrigin
        val section = resolveSection(
            fileKind = origin?.fileKind,
            memberName = origin?.memberName,
            accessorHint = origin?.accessorHint,
            sectionHint = locationMeta.sectionHint ?: origin?.sectionHint,
            descriptionContext = rawBody,
        )

        val cleanedMessage = locationMeta.cleanedText.ifBlank {
            bodyAfterCode.ifBlank { rawBody }
        }

        return CompilerDiagnostic(
            severity = severity,
            code = extractedCode,
            message = cleanedMessage,
            filePath = origin?.filePath,
            objectName = origin?.objectName,
            memberName = origin?.memberName,
            section = section,
            line = locationMeta.line ?: origin?.line,
            column = locationMeta.column ?: origin?.column,
            projectName = projectName,
        )
    }

    // -------------------------------------------------------------------------
    // Origin, Code, Location, and Section Extraction Helpers
    // -------------------------------------------------------------------------

    private fun extractCode(explicitCode: String?, description: String): String? {
        val trimmedExplicit = explicitCode?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedExplicit != null) {
            TC_CODE_REGEX.find(trimmedExplicit)?.let { return it.groupValues[1].uppercase() }
            GENERAL_CODE_REGEX.find(trimmedExplicit)?.let { return it.groupValues[1].uppercase() }
            return trimmedExplicit.uppercase()
        }

        if (description.isNotBlank()) {
            TC_CODE_REGEX.find(description)?.let { return it.groupValues[1].uppercase() }
            LEADING_CODE_PREFIX_REGEX.matchEntire(description)?.let { return it.groupValues[1].uppercase() }
            GENERAL_CODE_REGEX.find(description)?.let { return it.groupValues[1].uppercase() }
        }

        return null
    }

    private fun stripLeadingCode(description: String, code: String?): String {
        val match = LEADING_CODE_PREFIX_REGEX.matchEntire(description) ?: return description
        val prefixCode = match.groupValues[1]
        if (code != null && !prefixCode.equals(code, ignoreCase = true)) {
            return description
        }
        val remainder = match.groupValues[2].trim()
        return remainder.ifEmpty { description }
    }

    private fun parseOrigin(rawOrigin: String): ParsedOrigin? {
        var working = rawOrigin.trim().trim('"').trim()
        if (working.isEmpty()) return null

        var sectionHint: SectionHint? = null
        var embeddedLine: Int? = null
        var embeddedCol: Int? = null

        // Strip trailing section tag such as "FB_Conveyor.TcPOU (Decl)" or "FB_Conveyor.Start (Impl)"
        ORIGIN_TRAILING_SECTION_REGEX.matchEntire(working)?.let { m ->
            working = m.groupValues[1].trim()
            sectionHint = parseSectionHint(m.groupValues[2])
        }

        // Strip trailing "(line,col)" or "(line)" if embedded inside fileName
        ORIGIN_TRAILING_PARENS_LOC_REGEX.matchEntire(working)?.let { m ->
            working = m.groupValues[1].trim()
            embeddedLine = m.groupValues[2].toIntOrNull()
            embeddedCol = m.groupValues[3].toIntOrNull()
        }

        if (working.isEmpty()) return null

        val baseName = working.substringAfterLast('/').substringAfterLast('\\')
        val tcKind = TcFileKind.fromFileName(baseName)
        val hasKnownFileExt = hasKnownFileExtension(baseName)
        val hasDriveOrRoot = DRIVE_PATH_REGEX.containsMatchIn(working) ||
            working.startsWith("/") ||
            working.startsWith("\\\\")

        if (tcKind != null) {
            val objectName = baseName.substring(0, baseName.length - tcKind.extension.length)
                .takeIf { it.isNotEmpty() }
            return ParsedOrigin(
                filePath = working,
                fileKind = tcKind,
                objectName = objectName,
                sectionHint = sectionHint,
                line = embeddedLine,
                column = embeddedCol,
            )
        }

        if (hasKnownFileExt || hasDriveOrRoot) {
            val stem = baseName.substringBeforeLast('.').takeIf { it.isNotEmpty() }
            return ParsedOrigin(
                filePath = working,
                fileKind = null,
                objectName = stem,
                sectionHint = sectionHint,
                line = embeddedLine,
                column = embeddedCol,
            )
        }

        // Logical TwinCAT object notation (e.g. "FB_Conveyor", "FB_Conveyor.Start", "FB_Conveyor.TargetSpeed.Get",
        // or folder-prefixed "POUs\FB_Conveyor.Start").
        val qualified = splitQualifiedObjectName(baseName)
        if (qualified != null) {
            return ParsedOrigin(
                filePath = null,
                fileKind = null,
                objectName = qualified.objectName,
                memberName = qualified.memberName,
                accessorHint = qualified.accessorHint,
                sectionHint = sectionHint,
                line = embeddedLine,
                column = embeddedCol,
            )
        }

        // Unrecognized file/path token: keep as filePath so downstream fallback preserves it.
        return ParsedOrigin(
            filePath = working,
            fileKind = null,
            objectName = baseName.substringBeforeLast('.').takeIf { it.isNotEmpty() },
            sectionHint = sectionHint,
            line = embeddedLine,
            column = embeddedCol,
        )
    }

    private fun extractLocationMetaFromText(
        text: String,
        allowOriginBeforeLocation: Boolean,
        existingObjectName: String?,
    ): ParsedLocationMeta {
        if (text.isBlank()) {
            return ParsedLocationMeta(cleanedText = text.trim())
        }

        val locMatch = PARENTHESIZED_LOCATION_REGEX.findAll(text).lastOrNull()
            ?: BARE_LOCATION_REGEX.findAll(text).lastOrNull()

        if (locMatch != null) {
            val line = locMatch.groupValues[1].toIntOrNull()
            val col = locMatch.groupValues[2].toIntOrNull()
            val rawSec = locMatch.groupValues[3].ifEmpty { locMatch.groupValues[4] }
            val sectionHint = parseSectionHint(rawSec)

            val before = text.substring(0, locMatch.range.first)
            val after = text.substring(locMatch.range.last + 1).trim()

            var embeddedOrigin: ParsedOrigin? = null
            var cleanedBefore = before

            if (allowOriginBeforeLocation) {
                val extracted = extractTrailingOriginCandidate(before, existingObjectName)
                if (extracted != null) {
                    cleanedBefore = extracted.first
                    embeddedOrigin = extracted.second
                }
            }

            cleanedBefore = trimDanglingSeparators(cleanedBefore)
            val cleanedAfter = after.trimStart(':', '-', '–', ',', ';', ' ').trim()
            val combined = when {
                cleanedBefore.isNotEmpty() && cleanedAfter.isNotEmpty() -> "$cleanedBefore $cleanedAfter"
                cleanedBefore.isNotEmpty() -> cleanedBefore
                else -> cleanedAfter
            }

            return ParsedLocationMeta(
                cleanedText = combined.trim(),
                line = line,
                column = col,
                sectionHint = sectionHint,
                embeddedOrigin = embeddedOrigin,
            )
        }

        // No explicit Line/Zeile match: check for standalone "(Impl)" / "(Decl)" / "(Declaration)" / "(Dekl)" tags.
        val secMatch = STANDALONE_SECTION_REGEX.findAll(text).lastOrNull()
        if (secMatch != null) {
            val sectionHint = parseSectionHint(secMatch.groupValues[1])
            val before = trimDanglingSeparators(text.substring(0, secMatch.range.first))
            val after = text.substring(secMatch.range.last + 1).trim()
            val combined = when {
                before.isNotEmpty() && after.isNotEmpty() -> "$before $after"
                before.isNotEmpty() -> before
                else -> after
            }
            return ParsedLocationMeta(
                cleanedText = combined.trim(),
                sectionHint = sectionHint,
            )
        }

        return ParsedLocationMeta(cleanedText = text.trim())
    }

    /**
     * Checks whether the text immediately preceding a `(Line X, Column Y (Impl))` suffix ends with
     * an unquoted TwinCAT object/member/file token (such as `  MAIN`, `  FB_Conveyor.Start`,
     * `in FB_Conveyor.TargetSpeed.Set`, or `POUs\FB_Conveyor.TcPOU`).
     */
    private fun extractTrailingOriginCandidate(
        beforeLocation: String,
        existingObjectName: String?,
    ): Pair<String, ParsedOrigin>? {
        val trimmedRight = beforeLocation.trimEnd(' ', '\t', ',', ';', ':', '-', '–')
        if (trimmedRight.isEmpty()) return null

        val lastWsIdx = trimmedRight.lastIndexOfAny(charArrayOf(' ', '\t'))
        val candidateToken = if (lastWsIdx >= 0) {
            trimmedRight.substring(lastWsIdx + 1)
        } else {
            trimmedRight
        }

        // Never interpret quoted identifiers inside error messages (e.g. "'DriveState.bFault'") as error origins.
        if (candidateToken.isEmpty() ||
            candidateToken.startsWith('\'') ||
            candidateToken.endsWith('\'') ||
            candidateToken.startsWith('"') ||
            candidateToken.endsWith('"')
        ) {
            return null
        }

        val prefixBeforeToken = if (lastWsIdx >= 0) trimmedRight.substring(0, lastWsIdx) else ""
        val whitespaceRun = if (lastWsIdx >= 0) {
            trimmedRight.substring(prefixBeforeToken.trimEnd(' ', '\t').length, lastWsIdx + 1)
        } else {
            ""
        }

        val trimmedPrefix = prefixBeforeToken.trimEnd()
        val hasStrongDelimiter = whitespaceRun.length >= 2 ||
            whitespaceRun.contains('\t') ||
            trimmedPrefix.endsWith('-') ||
            trimmedPrefix.endsWith('–') ||
            trimmedPrefix.endsWith('|') ||
            trimmedPrefix.endsWith(',') ||
            trimmedPrefix.endsWith(" in", ignoreCase = true) ||
            trimmedPrefix.endsWith(" at", ignoreCase = true) ||
            trimmedPrefix.endsWith(" von", ignoreCase = true) ||
            lastWsIdx < 0

        val isFileOrQualified = candidateToken.contains('.') ||
            candidateToken.contains('\\') ||
            candidateToken.contains('/')

        val matchesExistingObject = existingObjectName != null &&
            (candidateToken.equals(existingObjectName, ignoreCase = true) ||
                candidateToken.startsWith("$existingObjectName.", ignoreCase = true))

        val looksValid = when {
            matchesExistingObject -> true
            existingObjectName != null -> {
                val base = candidateToken.substringAfterLast('/').substringAfterLast('\\')
                TcFileKind.fromFileName(base) != null ||
                    (hasStrongDelimiter && isFileOrQualified && looksLikeObjectOrFileToken(candidateToken))
            }
            isFileOrQualified -> looksLikeObjectOrFileToken(candidateToken)
            hasStrongDelimiter -> IDENTIFIER_REGEX.matches(candidateToken) &&
                candidateToken.lowercase() !in PROSE_STOP_WORDS
            else -> looksLikeTwinCatIdentifier(candidateToken)
        }

        if (!looksValid) return null

        val parsed = parseOrigin(candidateToken) ?: return null
        var cleanedPrefix = trimmedPrefix
        if (cleanedPrefix.endsWith(" in", ignoreCase = true) && cleanedPrefix.length > 3) {
            cleanedPrefix = cleanedPrefix.dropLast(3)
        } else if (cleanedPrefix.endsWith(" at", ignoreCase = true) && cleanedPrefix.length > 3) {
            cleanedPrefix = cleanedPrefix.dropLast(3)
        }
        return cleanedPrefix to parsed
    }

    private fun looksLikeObjectOrFileToken(token: String): Boolean {
        val base = token.substringAfterLast('/').substringAfterLast('\\')
        if (TcFileKind.fromFileName(base) != null || hasKnownFileExtension(base)) return true
        return splitQualifiedObjectName(base) != null
    }

    private fun looksLikeTwinCatIdentifier(token: String): Boolean {
        if (!IDENTIFIER_REGEX.matches(token)) return false
        if (token.lowercase() in PROSE_STOP_WORDS) return false
        return ALL_CAPS_IDENT_REGEX.matches(token) ||
            UNDERSCORE_IDENT_REGEX.matches(token) ||
            PASCAL_COMPOUND_IDENT_REGEX.matches(token)
    }

    private fun mergeOrigins(primary: ParsedOrigin?, secondary: ParsedOrigin?): ParsedOrigin? {
        if (primary == null) return secondary
        if (secondary == null) return primary

        val sameObject = primary.objectName == null ||
            secondary.objectName == null ||
            primary.objectName.equals(secondary.objectName, ignoreCase = true)

        return ParsedOrigin(
            filePath = primary.filePath ?: secondary.filePath,
            fileKind = primary.fileKind ?: secondary.fileKind,
            objectName = primary.objectName ?: secondary.objectName,
            memberName = primary.memberName ?: if (sameObject) secondary.memberName else null,
            accessorHint = primary.accessorHint ?: if (sameObject) secondary.accessorHint else null,
            sectionHint = primary.sectionHint ?: secondary.sectionHint,
            line = primary.line ?: secondary.line,
            column = primary.column ?: secondary.column,
        )
    }

    private fun resolveSection(
        fileKind: TcFileKind?,
        memberName: String?,
        accessorHint: AccessorHint?,
        sectionHint: SectionHint?,
        descriptionContext: String,
    ): XmlSectionKind? {
        if (fileKind == TcFileKind.DUT) return XmlSectionKind.DUT_DECLARATION
        if (fileKind == TcFileKind.GVL) return XmlSectionKind.GVL_DECLARATION

        if (accessorHint == AccessorHint.GET) {
            return if (sectionHint == SectionHint.DECLARATION) {
                XmlSectionKind.PROPERTY_GET_DECLARATION
            } else {
                XmlSectionKind.PROPERTY_GET_IMPLEMENTATION
            }
        }

        if (accessorHint == AccessorHint.SET) {
            return if (sectionHint == SectionHint.DECLARATION) {
                XmlSectionKind.PROPERTY_SET_DECLARATION
            } else {
                XmlSectionKind.PROPERTY_SET_IMPLEMENTATION
            }
        }

        if (!memberName.isNullOrBlank()) {
            val isAction = memberName.startsWith("Act_", ignoreCase = true) ||
                ACTION_HINT_REGEX.containsMatchIn(descriptionContext)
            if (isAction) {
                return XmlSectionKind.ACTION_IMPLEMENTATION
            }

            val isProperty = PROPERTY_HINT_REGEX.containsMatchIn(descriptionContext)
            if (isProperty) {
                return if (sectionHint == SectionHint.IMPLEMENTATION) {
                    XmlSectionKind.PROPERTY_GET_IMPLEMENTATION
                } else {
                    XmlSectionKind.PROPERTY_DECLARATION
                }
            }

            return if (sectionHint == SectionHint.DECLARATION) {
                XmlSectionKind.METHOD_DECLARATION
            } else {
                XmlSectionKind.METHOD_IMPLEMENTATION
            }
        }

        if (fileKind == TcFileKind.POU) {
            return if (sectionHint == SectionHint.DECLARATION) {
                XmlSectionKind.POU_DECLARATION
            } else {
                XmlSectionKind.POU_IMPLEMENTATION
            }
        }

        return when (sectionHint) {
            SectionHint.DECLARATION -> XmlSectionKind.POU_DECLARATION
            SectionHint.IMPLEMENTATION -> XmlSectionKind.POU_IMPLEMENTATION
            null -> null
        }
    }

    private fun parseSectionHint(raw: String?): SectionHint? {
        val norm = raw?.trim()?.lowercase().orEmpty()
        return when {
            norm.startsWith("decl") || norm.startsWith("dekl") -> SectionHint.DECLARATION
            norm.startsWith("impl") -> SectionHint.IMPLEMENTATION
            else -> null
        }
    }

    private fun extractTrailingProject(raw: String): Pair<String, String?> {
        val match = TRAILING_PROJECT_REGEX.matchEntire(raw) ?: return raw to null
        val bracketed = match.groupValues[2].trim()
        val looksLikeProject = bracketed.contains('\\') ||
            bracketed.contains('/') ||
            bracketed.endsWith("proj", ignoreCase = true) ||
            bracketed.endsWith(".sln", ignoreCase = true)
        if (!looksLikeProject) return raw to null
        return match.groupValues[1].trimEnd() to normalizeProjectName(bracketed)
    }

    private fun normalizeProjectName(rawProject: String?): String? {
        val trimmed = rawProject?.trim()?.trim('"')?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val base = trimmed.substringAfterLast('/').substringAfterLast('\\')
        val lower = base.lowercase()
        val projectExtensions = listOf(".plcproj", ".tsproj", ".tspproj", ".sln", ".csproj", ".vcxproj")
        for (ext in projectExtensions) {
            if (lower.endsWith(ext) && base.length > ext.length) {
                return base.substring(0, base.length - ext.length)
            }
        }
        return base
    }

    private fun hasKnownFileExtension(baseName: String): Boolean {
        val dotIdx = baseName.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == baseName.length - 1) return false
        return baseName.substring(dotIdx).lowercase() in KNOWN_FILE_EXTENSIONS
    }

    private fun isMsBuildToolOrigin(origin: String): Boolean =
        origin.trim().lowercase() in MSBUILD_TOOL_ORIGINS

    private fun trimDanglingSeparators(text: String): String =
        text.trimEnd(' ', '\t', '-', '–', '|', ',', ';', ':').trim()

    private fun buildDedupKey(diag: CompilerDiagnostic): String = buildString {
        append(diag.severity.name).append('|')
        append(diag.code?.uppercase().orEmpty()).append('|')
        append(diag.message.trim()).append('|')
        append(diag.filePath?.replace('\\', '/')?.lowercase().orEmpty()).append('|')
        append(diag.objectName?.lowercase().orEmpty()).append('|')
        append(diag.memberName?.lowercase().orEmpty()).append('|')
        append(diag.section?.name.orEmpty()).append('|')
        append(diag.line?.toString().orEmpty()).append('|')
        append(diag.column?.toString().orEmpty())
    }
}
