package de.podolak.tools.twincat.st.compiler.mock

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.lexer.StLexerAdapter
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.project.PlcProjParser
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.psi.StTokenTypes
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParseException
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.xml.sax.SAXParseException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline TwinCAT 3.1 PLC compiler and deployment backend that operates without TwinCAT XAE,
 * COM/DTE, or Windows-specific binaries.
 *
 * Performs genuine lightweight static analysis across `.TcPOU`, `.TcDUT`, `.TcGVL`, and `.st`
 * project sources using [TcXmlParser], [TcStProjector], and [StLexerAdapter]:
 * - Reports malformed TwinCAT XML as `ERROR C0001`.
 * - Reports unclosed block comments (`(* ... *)`, `/* ... */`) and illegal characters
 *   ([TokenType.BAD_CHARACTER]) as `ERROR C0004`.
 * - Reports unbalanced block structures (`VAR`/`END_VAR`, `IF`/`END_IF`, `FOR`/`END_FOR`,
 *   `WHILE`/`END_WHILE`, `REPEAT`/`END_REPEAT`, `CASE`/`END_CASE`, `STRUCT`/`END_STRUCT`,
 *   `UNION`/`END_UNION`, `TYPE`/`END_TYPE`, `METHOD`/`END_METHOD`, `PROPERTY`/`END_PROPERTY`)
 *   as `ERROR C0018` mapped via [StXmlSourceMap.toXmlLocation].
 * - Supports explicit comment markers (`// MOCK_ERROR C0046: ...`, `// MOCK_WARNING C0195: ...`,
 *   `// MOCK_INFO ...`) and optional scenario hooks ([injectedDiagnostics], [simulatedDelayMs],
 *   [dynamicDiagnosticsProvider]) for deterministic E2E and CI testing.
 */
class MockCompilerBackend(
    private val injectedDiagnostics: List<CompilerDiagnostic> = emptyList(),
    private val simulatedDelayMs: Long = 0L,
    private val dynamicDiagnosticsProvider: ((PlcBuildRequest) -> List<CompilerDiagnostic>)? = null,
) : PlcCompilerBackend {

    override val mode: CompilerBackendMode = CompilerBackendMode.MOCK

    private val cancelled = AtomicBoolean(false)

    override fun isAvailable(): Boolean = true

    override fun build(
        request: PlcBuildRequest,
        onOutputLine: (String) -> Unit,
    ): PlcBuildResult {
        val startNanos = System.nanoTime()
        cancelled.set(false)

        val outputLines = mutableListOf<String>()
        fun emit(line: String) {
            outputLines.add(line)
            runCatching { onOutputLine(line) }
        }

        val actionLabel = if (request.rebuild) "Rebuild" else "Build"
        emit(
            "[MockCompiler] Starting offline PLC $actionLabel " +
                "(${request.configuration}|${request.targetPlatform}) in '${request.projectDir}'...",
        )

        if (!awaitSimulatedDelay()) {
            return buildCancelledResult(startNanos, outputLines, emptyList()) { emit(it) }
        }

        val discoveredFiles = discoverSourceFiles(request)
        emit("[MockCompiler] Discovered ${discoveredFiles.size} PLC source file(s) to analyze.")

        val diagnostics = mutableListOf<CompilerDiagnostic>()

        for (target in discoveredFiles) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                return buildCancelledResult(startNanos, outputLines, diagnostics) { emit(it) }
            }
            emit("[MockCompiler] Checking ${target.path.fileName} (${target.projectName})...")
            val fileDiagnostics = analyzeFile(target)
            diagnostics.addAll(fileDiagnostics)
        }

        if (injectedDiagnostics.isNotEmpty()) {
            diagnostics.addAll(injectedDiagnostics)
        }
        dynamicDiagnosticsProvider?.let { provider ->
            diagnostics.addAll(provider(request))
        }

        if (cancelled.get()) {
            return buildCancelledResult(startNanos, outputLines, diagnostics) { emit(it) }
        }

        for (diag in diagnostics) {
            emit(formatDiagnosticLogLine(diag))
        }

        val durationMs = elapsedMillisSince(startNanos)
        val errorCount = diagnostics.count { it.severity == DiagnosticSeverity.ERROR }
        val warningCount = diagnostics.count { it.severity == DiagnosticSeverity.WARNING }
        val success = errorCount == 0
        val exitCode = if (success) 0 else 1
        val summary = if (success) {
            "Mock PLC $actionLabel succeeded in ${durationMs}ms " +
                "(${discoveredFiles.size} file(s), $warningCount warning(s))."
        } else {
            "Mock PLC $actionLabel failed in ${durationMs}ms " +
                "($errorCount error(s), $warningCount warning(s) across ${discoveredFiles.size} file(s))."
        }

        emit("[MockCompiler] $summary")

        return PlcBuildResult(
            success = success,
            exitCode = exitCode,
            durationMs = durationMs,
            backendMode = mode,
            diagnostics = diagnostics,
            rawOutput = outputLines.joinToString("\n"),
            summary = summary,
        )
    }

    override fun deploy(
        request: PlcBuildRequest,
        action: PlcDeployAction,
        onOutputLine: (String) -> Unit,
    ): PlcDeployResult {
        cancelled.set(false)
        val outputLines = mutableListOf<String>()

        fun emit(line: String) {
            outputLines.add(line)
            runCatching { onOutputLine(line) }
        }

        val targetDesc = request.solutionPath?.takeIf { it.isNotBlank() }
            ?: request.plcProjPath?.takeIf { it.isNotBlank() }
            ?: request.projectDir.ifBlank { "<mock-project>" }

        emit("[MockCompiler] Executing simulated deploy action ${action.name} for '$targetDesc'...")

        if (!awaitSimulatedDelay()) {
            val cancelMsg = "Simulated deploy action ${action.name} was cancelled."
            emit("[MockCompiler] $cancelMsg")
            return PlcDeployResult(
                success = false,
                action = action,
                message = cancelMsg,
                rawOutput = outputLines.joinToString("\n"),
            )
        }

        val (progressLine, completionMessage) = when (action) {
            PlcDeployAction.ACTIVATE_CONFIGURATION ->
                "[MockCompiler] Activating TwinCAT target configuration (simulated)..." to
                    "Mock deploy: TwinCAT configuration activated."

            PlcDeployAction.GENERATE_BOOT_PROJECT ->
                "[MockCompiler] Generating PLC boot project with autostart enabled (simulated)..." to
                    "Mock deploy: PLC boot project generated."

            PlcDeployAction.PLC_DOWNLOAD_START ->
                "[MockCompiler] Logging in, downloading PLC application, and starting runtime (simulated)..." to
                    "Mock deploy: PLC application downloaded and started in RUN mode."

            PlcDeployAction.PLC_ONLINE_CHANGE ->
                "[MockCompiler] Computing and applying incremental PLC online change (simulated)..." to
                    "Mock deploy: PLC online change applied without runtime stop."

            PlcDeployAction.RESTART_TWINCAT ->
                "[MockCompiler] Restarting TwinCAT XAR runtime into Run Mode (simulated)..." to
                    "Mock deploy: TwinCAT runtime restarted into Run Mode."
        }

        emit(progressLine)
        emit("[MockCompiler] $completionMessage")

        return PlcDeployResult(
            success = true,
            action = action,
            message = completionMessage,
            rawOutput = outputLines.joinToString("\n"),
        )
    }

    override fun cancelCurrentBuild() {
        cancelled.set(true)
    }

    private fun buildCancelledResult(
        startNanos: Long,
        outputLines: MutableList<String>,
        diagnostics: List<CompilerDiagnostic>,
        emit: (String) -> Unit,
    ): PlcBuildResult {
        val message = "Mock PLC build was cancelled."
        emit("[MockCompiler] $message")
        val allDiagnostics = diagnostics + CompilerDiagnostic(
            severity = DiagnosticSeverity.ERROR,
            code = CODE_CANCELLED,
            message = message,
        )
        return PlcBuildResult(
            success = false,
            exitCode = EXIT_CODE_CANCELLED,
            durationMs = elapsedMillisSince(startNanos),
            backendMode = mode,
            diagnostics = allDiagnostics,
            rawOutput = outputLines.joinToString("\n"),
            summary = message,
        )
    }

    private fun awaitSimulatedDelay(): Boolean {
        if (simulatedDelayMs <= 0L) return !cancelled.get()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(simulatedDelayMs)
        while (System.nanoTime() < deadlineNanos) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                return false
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(1L)
            try {
                Thread.sleep(remainingMs.coerceAtMost(DELAY_POLL_SLICE_MS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return !cancelled.get()
    }

    private data class SourceFileTarget(
        val path: Path,
        val projectName: String,
    )

    private fun discoverSourceFiles(request: PlcBuildRequest): List<SourceFileTarget> {
        val discovered = LinkedHashMap<String, SourceFileTarget>()

        fun registerFile(path: Path, projectName: String) {
            val normalized = path.toAbsolutePath().normalize()
            if (!Files.isRegularFile(normalized)) return
            val fileName = normalized.fileName?.toString().orEmpty()
            if (!isSupportedSourceFileName(fileName)) return
            val key = normalizePathKey(normalized)
            if (key !in discovered) {
                discovered[key] = SourceFileTarget(path = normalized, projectName = projectName)
            }
        }

        // 1. Explicit .plcproj in request
        val explicitPlcProj = parsePathOrNull(request.plcProjPath)
        if (explicitPlcProj != null && Files.isRegularFile(explicitPlcProj)) {
            runCatching { PlcProjParser.parse(explicitPlcProj) }.getOrNull()?.let { proj ->
                for (ref in proj.files) {
                    parsePathOrNull(ref.absolutePath)?.let { registerFile(it, proj.name) }
                }
            }
        }

        // 2. Project directory discovery (via TcProjectService + standalone .st scan)
        val projectDirPath = parsePathOrNull(request.projectDir)
        val defaultProjectName = projectDirPath?.fileName?.toString()?.takeIf { it.isNotBlank() } ?: DEFAULT_PROJECT_NAME
        if (projectDirPath != null && Files.isDirectory(projectDirPath)) {
            val projects = runCatching { TcProjectService.discoverProjectsIn(projectDirPath) }
                .getOrDefault(emptyList())
            for (proj in projects) {
                val projName = proj.name.ifBlank { defaultProjectName }
                for (ref in proj.files) {
                    parsePathOrNull(ref.absolutePath)?.let { registerFile(it, projName) }
                }
            }
            for (stFile in scanStandaloneStFiles(projectDirPath)) {
                registerFile(stFile, defaultProjectName)
            }
        }

        // 3. Explicit modifiedFiles list (may include files outside .plcproj or when projectDir is empty)
        for (rawFile in request.modifiedFiles) {
            val candidate = parsePathOrNull(rawFile) ?: continue
            registerFile(candidate, defaultProjectName)
        }

        return discovered.values.sortedBy { it.path.toString().lowercase(Locale.ROOT) }
    }

    private fun scanStandaloneStFiles(rootDir: Path): List<Path> {
        val result = mutableListOf<Path>()
        try {
            Files.walkFileTree(
                rootDir,
                emptySet(),
                MAX_SCAN_DEPTH,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (dir != rootDir) {
                            val dirName = dir.fileName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                            if (dirName in IGNORED_DIRECTORY_NAMES) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile) {
                            val name = file.fileName?.toString().orEmpty()
                            if (name.endsWith(ST_EXTENSION, ignoreCase = true)) {
                                result.add(file.toAbsolutePath().normalize())
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        } catch (_: IOException) {
            // Best-effort scan for standalone .st files.
        }
        return result
    }

    private fun analyzeFile(target: SourceFileTarget): List<CompilerDiagnostic> {
        val absPath = target.path.toString()
        val fileName = target.path.fileName?.toString().orEmpty()
        val tcKind = TcFileKind.fromFileName(fileName)

        if (tcKind != null) {
            val baseObjectName = fileName.substring(0, fileName.length - tcKind.extension.length)
                .ifBlank { fileName }
            val model = try {
                TcXmlParser.parseFile(target.path)
            } catch (ex: TcXmlParseException) {
                val saxCause = findSaxParseException(ex)
                return listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_XML_PARSE_ERROR,
                        message = ex.message ?: "Failed to parse TwinCAT XML file '$fileName'.",
                        filePath = absPath,
                        objectName = baseObjectName,
                        line = saxCause?.lineNumber?.takeIf { it > 0 },
                        column = saxCause?.columnNumber?.takeIf { it > 0 },
                        projectName = target.projectName,
                    ),
                )
            } catch (ex: Exception) {
                return listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_XML_PARSE_ERROR,
                        message = "Failed to parse TwinCAT XML file '$fileName': ${ex.message}",
                        filePath = absPath,
                        objectName = baseObjectName,
                        projectName = target.projectName,
                    ),
                )
            }

            val projection = TcStProjector.project(model)
            return analyzeStText(
                stText = projection.stText,
                sourceMap = projection.sourceMap,
                filePath = absPath,
                objectName = model.name,
                projectName = target.projectName,
            )
        }

        // Plain .st file
        val rawText = try {
            Files.readString(target.path, StandardCharsets.UTF_8)
        } catch (ex: IOException) {
            return listOf(
                CompilerDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = CODE_XML_PARSE_ERROR,
                    message = "Failed to read Structured Text file '$fileName': ${ex.message}",
                    filePath = absPath,
                    objectName = fileName.substringBeforeLast('.'),
                    projectName = target.projectName,
                ),
            )
        }
        val normalized = rawText.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val objectName = if (fileName.endsWith(ST_EXTENSION, ignoreCase = true)) {
            fileName.substring(0, fileName.length - ST_EXTENSION.length).ifBlank { fileName }
        } else {
            fileName
        }

        return analyzeStText(
            stText = normalized,
            sourceMap = null,
            filePath = absPath,
            objectName = objectName,
            projectName = target.projectName,
        )
    }

    internal fun analyzeStText(
        stText: String,
        sourceMap: StXmlSourceMap?,
        filePath: String,
        objectName: String,
        projectName: String,
    ): List<CompilerDiagnostic> {
        val diagnostics = mutableListOf<CompilerDiagnostic>()
        val lineIndex = LineOffsetIndex(stText)
        val blockStack = ArrayDeque<OpenBlockEntry>()

        fun makeDiagnostic(
            severity: DiagnosticSeverity,
            code: String?,
            message: String,
            offset: Int,
        ): CompilerDiagnostic {
            val (stLine, column) = lineIndex.lineAndColumnAt(offset)
            val xmlLoc = sourceMap?.toXmlLocation(stLine, column)
            return CompilerDiagnostic(
                severity = severity,
                code = code,
                message = message,
                filePath = filePath,
                objectName = objectName,
                memberName = xmlLoc?.memberName,
                section = xmlLoc?.section,
                line = xmlLoc?.localLine ?: stLine,
                column = xmlLoc?.column ?: column,
                projectName = projectName,
            )
        }

        val lexer = StLexerAdapter()
        lexer.start(stText)

        var prevSignificantToken: IElementType? = null
        var pendingBadStart = -1
        var pendingBadEnd = -1

        fun flushPendingBadChars() {
            if (pendingBadStart >= 0) {
                val badText = stText.substring(pendingBadStart, pendingBadEnd)
                diagnostics.add(
                    makeDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_LEXICAL_ERROR,
                        message = "Unexpected character sequence '$badText'.",
                        offset = pendingBadStart,
                    ),
                )
                pendingBadStart = -1
                pendingBadEnd = -1
            }
        }

        while (true) {
            val tokenType = lexer.tokenType ?: break
            val tokenStart = lexer.tokenStart
            val tokenEnd = lexer.tokenEnd
            val tokenText = stText.substring(tokenStart, tokenEnd)

            if (tokenType == TokenType.BAD_CHARACTER) {
                if (pendingBadStart < 0) {
                    pendingBadStart = tokenStart
                    pendingBadEnd = tokenEnd
                } else if (tokenStart == pendingBadEnd && !tokenText.contains('\n')) {
                    pendingBadEnd = tokenEnd
                } else {
                    flushPendingBadChars()
                    pendingBadStart = tokenStart
                    pendingBadEnd = tokenEnd
                }
                lexer.advance()
                continue
            }

            flushPendingBadChars()

            when (tokenType) {
                TokenType.WHITE_SPACE -> {
                    // Ignore whitespace for structural analysis.
                }

                StTokenTypes.LINE_COMMENT -> {
                    parseMockMarkerComment(tokenText.removePrefix("//").trim())?.let { marker ->
                        diagnostics.add(
                            makeDiagnostic(
                                severity = marker.severity,
                                code = marker.code,
                                message = marker.message,
                                offset = tokenStart,
                            ),
                        )
                    }
                }

                StTokenTypes.BLOCK_COMMENT -> {
                    if (tokenText.startsWith("(*")) {
                        if (!isClosedIecBlockComment(tokenText)) {
                            diagnostics.add(
                                makeDiagnostic(
                                    severity = DiagnosticSeverity.ERROR,
                                    code = CODE_LEXICAL_ERROR,
                                    message = "Unclosed block comment '(* ... *)'.",
                                    offset = tokenStart,
                                ),
                            )
                        } else {
                            val inner = tokenText.substring(2, tokenText.length - 2).trim()
                            parseMockMarkerComment(inner)?.let { marker ->
                                diagnostics.add(
                                    makeDiagnostic(
                                        severity = marker.severity,
                                        code = marker.code,
                                        message = marker.message,
                                        offset = tokenStart,
                                    ),
                                )
                            }
                        }
                    } else if (tokenText.startsWith("/*")) {
                        if (!isClosedCBlockComment(tokenText)) {
                            diagnostics.add(
                                makeDiagnostic(
                                    severity = DiagnosticSeverity.ERROR,
                                    code = CODE_LEXICAL_ERROR,
                                    message = "Unclosed block comment '/* ... */'.",
                                    offset = tokenStart,
                                ),
                            )
                        } else {
                            val inner = tokenText.substring(2, tokenText.length - 2).trim()
                            parseMockMarkerComment(inner)?.let { marker ->
                                diagnostics.add(
                                    makeDiagnostic(
                                        severity = marker.severity,
                                        code = marker.code,
                                        message = marker.message,
                                        offset = tokenStart,
                                    ),
                                )
                            }
                        }
                    }
                }

                else -> {
                    if (prevSignificantToken != StTokenTypes.DOT) {
                        val openKind = OPEN_TOKEN_TO_BLOCK[tokenType]
                        if (openKind != null) {
                            blockStack.addLast(
                                OpenBlockEntry(
                                    kind = openKind,
                                    openText = tokenText.uppercase(Locale.ROOT),
                                    offset = tokenStart,
                                ),
                            )
                        } else {
                            val closeKind = CLOSE_TOKEN_TO_BLOCK[tokenType]
                            if (closeKind != null) {
                                handleClosingKeyword(
                                    blockStack = blockStack,
                                    closeKind = closeKind,
                                    closeText = tokenText.uppercase(Locale.ROOT),
                                    closeOffset = tokenStart,
                                    onError = { message, offset ->
                                        diagnostics.add(
                                            makeDiagnostic(
                                                severity = DiagnosticSeverity.ERROR,
                                                code = CODE_UNBALANCED_BLOCK,
                                                message = message,
                                                offset = offset,
                                            ),
                                        )
                                    },
                                )
                            }
                        }
                    }
                    prevSignificantToken = tokenType
                }
            }

            lexer.advance()
        }

        flushPendingBadChars()

        for (unclosed in blockStack) {
            diagnostics.add(
                makeDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = CODE_UNBALANCED_BLOCK,
                    message = "Unclosed '${unclosed.openText}' block: missing '${unclosed.kind.closeLabel}'.",
                    offset = unclosed.offset,
                ),
            )
        }

        return diagnostics
    }

    private fun handleClosingKeyword(
        blockStack: ArrayDeque<OpenBlockEntry>,
        closeKind: BlockKind,
        closeText: String,
        closeOffset: Int,
        onError: (String, Int) -> Unit,
    ) {
        if (blockStack.isEmpty()) {
            onError(
                "Unexpected '$closeText' without matching '${closeKind.openLabel}'.",
                closeOffset,
            )
            return
        }

        if (blockStack.last().kind == closeKind) {
            blockStack.removeLast()
            return
        }

        val matchingIndex = blockStack.indexOfLast { it.kind == closeKind }
        if (matchingIndex >= 0) {
            // Report every unclosed inner block above the matching opener, then close the matching opener.
            while (blockStack.size - 1 > matchingIndex) {
                val unclosedInner = blockStack.removeLast()
                onError(
                    "Unclosed '${unclosedInner.openText}' block: expected '${unclosedInner.kind.closeLabel}' before '$closeText'.",
                    unclosedInner.offset,
                )
            }
            blockStack.removeLast()
        } else {
            onError(
                "Unexpected '$closeText' without matching '${closeKind.openLabel}'.",
                closeOffset,
            )
        }
    }

    private enum class BlockKind(
        val openLabel: String,
        val closeLabel: String,
    ) {
        VAR("VAR", "END_VAR"),
        IF("IF", "END_IF"),
        FOR("FOR", "END_FOR"),
        WHILE("WHILE", "END_WHILE"),
        REPEAT("REPEAT", "END_REPEAT"),
        CASE("CASE", "END_CASE"),
        STRUCT("STRUCT", "END_STRUCT"),
        UNION("UNION", "END_UNION"),
        TYPE("TYPE", "END_TYPE"),
        METHOD("METHOD", "END_METHOD"),
        PROPERTY("PROPERTY", "END_PROPERTY"),
    }

    private data class OpenBlockEntry(
        val kind: BlockKind,
        val openText: String,
        val offset: Int,
    )

    private data class MockMarker(
        val severity: DiagnosticSeverity,
        val code: String?,
        val message: String,
    )

    private class LineOffsetIndex(text: String) {
        private val lineStarts: IntArray

        init {
            val starts = mutableListOf(0)
            for (i in text.indices) {
                if (text[i] == '\n') {
                    starts.add(i + 1)
                }
            }
            lineStarts = starts.toIntArray()
        }

        fun lineAndColumnAt(offset: Int): Pair<Int, Int> {
            val safeOffset = offset.coerceAtLeast(0)
            var low = 0
            var high = lineStarts.size - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (lineStarts[mid] <= safeOffset) {
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            val lineIndex = high.coerceAtLeast(0)
            val line = lineIndex + 1
            val column = (safeOffset - lineStarts[lineIndex]) + 1
            return line to column
        }
    }

    companion object {
        const val CODE_XML_PARSE_ERROR: String = "C0001"
        const val CODE_LEXICAL_ERROR: String = "C0004"
        const val CODE_UNBALANCED_BLOCK: String = "C0018"
        const val CODE_CANCELLED: String = "MOCK_CANCELLED"

        const val EXIT_CODE_CANCELLED: Int = -3

        private const val ST_EXTENSION: String = ".st"
        private const val DEFAULT_PROJECT_NAME: String = "MockPlc"
        private const val MAX_SCAN_DEPTH: Int = 10
        private const val DELAY_POLL_SLICE_MS: Long = 10L

        private val MOCK_MARKER_REGEX = Regex(
            """^MOCK_(ERROR|WARNING|INFO)(?:\s+([A-Za-z][A-Za-z0-9_-]*))?\s*:\s*(.+)$""",
            RegexOption.IGNORE_CASE,
        )

        private val IGNORED_DIRECTORY_NAMES: Set<String> = setOf(
            ".git",
            ".idea",
            ".gradle",
            ".vs",
            ".vscode",
            ".svn",
            ".hg",
            "node_modules",
            "build",
            "out",
            "target",
            "bin",
            "obj",
            "_boot",
            "_compileinfo",
            "_deployment",
            "_libraries",
            "_config",
        )

        private val OPEN_TOKEN_TO_BLOCK: Map<IElementType, BlockKind> = mapOf(
            StTokenTypes.KW_VAR to BlockKind.VAR,
            StTokenTypes.KW_VAR_INPUT to BlockKind.VAR,
            StTokenTypes.KW_VAR_OUTPUT to BlockKind.VAR,
            StTokenTypes.KW_VAR_IN_OUT to BlockKind.VAR,
            StTokenTypes.KW_VAR_TEMP to BlockKind.VAR,
            StTokenTypes.KW_VAR_STAT to BlockKind.VAR,
            StTokenTypes.KW_VAR_INST to BlockKind.VAR,
            StTokenTypes.KW_VAR_GLOBAL to BlockKind.VAR,
            StTokenTypes.KW_VAR_EXTERNAL to BlockKind.VAR,
            StTokenTypes.KW_VAR_CONSTANT to BlockKind.VAR,
            StTokenTypes.KW_IF to BlockKind.IF,
            StTokenTypes.KW_FOR to BlockKind.FOR,
            StTokenTypes.KW_WHILE to BlockKind.WHILE,
            StTokenTypes.KW_REPEAT to BlockKind.REPEAT,
            StTokenTypes.KW_CASE to BlockKind.CASE,
            StTokenTypes.KW_STRUCT to BlockKind.STRUCT,
            StTokenTypes.KW_UNION to BlockKind.UNION,
            StTokenTypes.KW_TYPE to BlockKind.TYPE,
            StTokenTypes.KW_METHOD to BlockKind.METHOD,
            StTokenTypes.KW_PROPERTY to BlockKind.PROPERTY,
        )

        private val CLOSE_TOKEN_TO_BLOCK: Map<IElementType, BlockKind> = mapOf(
            StTokenTypes.KW_END_VAR to BlockKind.VAR,
            StTokenTypes.KW_END_IF to BlockKind.IF,
            StTokenTypes.KW_END_FOR to BlockKind.FOR,
            StTokenTypes.KW_END_WHILE to BlockKind.WHILE,
            StTokenTypes.KW_END_REPEAT to BlockKind.REPEAT,
            StTokenTypes.KW_END_CASE to BlockKind.CASE,
            StTokenTypes.KW_END_STRUCT to BlockKind.STRUCT,
            StTokenTypes.KW_END_UNION to BlockKind.UNION,
            StTokenTypes.KW_END_TYPE to BlockKind.TYPE,
            StTokenTypes.KW_END_METHOD to BlockKind.METHOD,
            StTokenTypes.KW_END_PROPERTY to BlockKind.PROPERTY,
        )

        internal fun isClosedIecBlockComment(text: String): Boolean {
            if (text.length < 4 || !text.startsWith("(*")) return false
            var depth = 0
            var i = 0
            while (i < text.length - 1) {
                if (text[i] == '(' && text[i + 1] == '*') {
                    depth++
                    i += 2
                } else if (text[i] == '*' && text[i + 1] == ')') {
                    depth--
                    i += 2
                    if (depth == 0) {
                        return i == text.length
                    }
                } else {
                    i++
                }
            }
            return false
        }

        internal fun isClosedCBlockComment(text: String): Boolean =
            text.length >= 4 && text.startsWith("/*") && text.endsWith("*/")

        private fun parseMockMarkerComment(commentBody: String): MockMarker? {
            if (commentBody.isEmpty()) return null
            val match = MOCK_MARKER_REGEX.matchEntire(commentBody) ?: return null
            val severity = when (match.groupValues[1].uppercase(Locale.ROOT)) {
                "ERROR" -> DiagnosticSeverity.ERROR
                "WARNING" -> DiagnosticSeverity.WARNING
                else -> DiagnosticSeverity.INFO
            }
            val code = match.groupValues[2].trim().takeIf { it.isNotEmpty() }
            val message = match.groupValues[3].trim()
            if (message.isEmpty()) return null
            return MockMarker(severity = severity, code = code, message = message)
        }

        private fun isSupportedSourceFileName(fileName: String): Boolean =
            TcFileKind.fromFileName(fileName) != null || fileName.endsWith(ST_EXTENSION, ignoreCase = true)

        private fun parsePathOrNull(raw: String?): Path? {
            val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
            if (cleaned.isEmpty()) return null
            return try {
                Path.of(cleaned).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }
        }

        private fun normalizePathKey(path: Path): String {
            val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
            val raw = path.toAbsolutePath().normalize().toString()
            return if (isWindows) raw.lowercase(Locale.ROOT) else raw
        }

        private fun findSaxParseException(ex: Throwable): SAXParseException? {
            var current: Throwable? = ex
            while (current != null) {
                if (current is SAXParseException) return current
                current = current.cause
            }
            return null
        }

        private fun formatDiagnosticLogLine(diag: CompilerDiagnostic): String {
            val location = buildString {
                if (!diag.filePath.isNullOrBlank()) {
                    append(diag.filePath)
                    if (diag.line != null) {
                        append('(').append(diag.line)
                        if (diag.column != null) {
                            append(',').append(diag.column)
                        }
                        append(')')
                    }
                    append(": ")
                }
            }
            val severityLabel = when (diag.severity) {
                DiagnosticSeverity.ERROR -> "error"
                DiagnosticSeverity.WARNING -> "warning"
                DiagnosticSeverity.INFO -> "info"
            }
            val codePart = diag.code?.let { " $it" }.orEmpty()
            return "$location$severityLabel$codePart: ${diag.message}"
        }

        private fun elapsedMillisSince(startNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
    }
}
