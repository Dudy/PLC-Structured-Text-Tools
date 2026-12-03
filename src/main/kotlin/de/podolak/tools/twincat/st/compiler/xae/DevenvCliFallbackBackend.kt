package de.podolak.tools.twincat.st.compiler.xae

import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.settings.ToolchainAutoDetector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Outcome of executing an external CLI process (`TcXaeShell.exe` or Visual Studio `devenv.exe`).
 */
data class CliExecutionResult(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
)

/**
 * Stateless CLI fallback compiler backend invoking `TcXaeShell.exe` or Visual Studio `devenv.exe`
 * with `/Build` or `/Rebuild` and `/Out <logFile>`.
 *
 * Suitable for CI pipelines or when the persistent XAE COM/ROT Automation Bridge is unavailable.
 * Deployment actions require XAE COM automation (`XAE_ROT_ATTACH` or `XAE_HEADLESS`) and are
 * reported as unsupported in CLI fallback mode.
 */
class DevenvCliFallbackBackend(
    private val settingsProvider: () -> TcSettingsState = { TcSettingsState() },
    private val toolchainDetector: ToolchainAutoDetector = ToolchainAutoDetector(),
    private val processExecutor: ((List<String>, Path, Long, (String) -> Unit) -> CliExecutionResult)? = null,
    private val outputDiagnosticParser: (String) -> List<CompilerDiagnostic> = ::defaultParseCliDiagnostics,
    private val onCancel: () -> Unit = {},
) : PlcCompilerBackend {

    override val mode: CompilerBackendMode = CompilerBackendMode.DEVENV_CLI

    private val currentProcess = AtomicReference<Process?>(null)
    private val cancelled = AtomicBoolean(false)

    /**
     * Resolves the executable binary in strict priority order:
     * 1. `settings.tcXaeShellPath` (when configured and existing)
     * 2. `settings.devenvPath` (when configured and existing)
     * 3. Auto-detected `TcXaeShell.exe` / `devenv.exe` via [ToolchainAutoDetector.resolveDevenv]
     */
    fun resolveExecutable(settings: TcSettingsState = settingsProvider()): Path? {
        resolveConfiguredExecutable(settings.tcXaeShellPath)?.let { return it }
        resolveConfiguredExecutable(settings.devenvPath)?.let { return it }
        return toolchainDetector.resolveDevenv("")
    }

    override fun isAvailable(): Boolean = runCatching { resolveExecutable() != null }.getOrDefault(false)

    override fun build(
        request: PlcBuildRequest,
        onOutputLine: (String) -> Unit,
    ): PlcBuildResult {
        val startNanos = System.nanoTime()
        cancelled.set(false)

        val outputLines = mutableListOf<String>()
        fun emit(line: String) {
            synchronized(outputLines) {
                outputLines.add(line)
            }
            runCatching { onOutputLine(line) }
        }

        val settings = settingsProvider()
        val executable = resolveExecutable(settings)
        if (executable == null) {
            val message = "Neither TcXaeShell.exe nor Visual Studio devenv.exe could be found. " +
                "Configure 'TcXaeShell.exe Path' or 'devenv.exe Path' in Settings -> Tools -> TwinCAT 3.1 Structured Text."
            emit("[devenv] Error: $message")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_EXECUTABLE_NOT_FOUND,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_EXECUTABLE_NOT_FOUND,
                        message = message,
                    ),
                ),
                rawOutput = snapshotLines(outputLines),
                summary = "Build aborted: TcXaeShell.exe / devenv.exe executable not found.",
            )
        }

        val targets = XaeSolutionResolver.resolve(request, settings)
        val solutionPath = targets.solutionPath
        if (solutionPath.isNullOrBlank()) {
            val message = "No TwinCAT solution (.sln) file could be resolved for '${request.projectDir}'. " +
                "Configure 'Default Solution Path (.sln)' in Settings -> Tools -> TwinCAT 3.1 Structured Text " +
                "or provide solutionPath in the build request."
            emit("[devenv] Error: $message")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_MISSING_SOLUTION,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = TwinCatXaeBridgeBackend.CODE_MISSING_SOLUTION,
                        message = message,
                    ),
                ),
                rawOutput = snapshotLines(outputLines),
                summary = "Build aborted: TwinCAT solution (.sln) path not configured or discovered.",
            )
        }

        val configuration = request.configuration.trim()
            .ifEmpty { settings.buildConfiguration.trim().ifEmpty { DEFAULT_CONFIGURATION } }
        val platform = request.targetPlatform.trim()
            .ifEmpty { settings.buildTargetPlatform.trim().ifEmpty { DEFAULT_PLATFORM } }
        val timeoutMs = (settings.buildTimeoutSeconds.toLong() * 1_000L).coerceAtLeast(MIN_TIMEOUT_MS)
        val workingDir = resolveWorkingDirectory(solutionPath, request.projectDir)

        val tempLogFile = try {
            Files.createTempFile("twincat-devenv-build-", ".log")
        } catch (ex: Exception) {
            val message = "Failed to create temporary build log file for devenv.exe: ${ex.message}"
            emit("[devenv] Error: $message")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_EXECUTION_ERROR,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_EXECUTION_ERROR,
                        message = message,
                    ),
                ),
                rawOutput = snapshotLines(outputLines),
                summary = message,
            )
        }

        val command = buildCommandLine(
            executable = executable,
            solutionPath = solutionPath,
            rebuild = request.rebuild,
            configuration = configuration,
            platform = platform,
            outLogFile = tempLogFile,
        )

        emit("[devenv] Executing: ${command.joinToString(" ")}")

        var outLogContent = ""
        val execResult = try {
            val executor = processExecutor ?: ::defaultExecuteProcess
            executor(command, workingDir, timeoutMs) { line -> emit(line) }.also {
                outLogContent = readLogFile(tempLogFile)
                if (outLogContent.isNotEmpty()) {
                    for (logLine in outLogContent.lineSequence()) {
                        emit(logLine)
                    }
                }
            }
        } catch (ex: Exception) {
            val message = "Failed to execute devenv CLI build: ${ex.message ?: ex.javaClass.simpleName}"
            emit("[devenv] Error: $message")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_EXECUTION_ERROR,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_EXECUTION_ERROR,
                        message = message,
                    ),
                ),
                rawOutput = snapshotLines(outputLines),
                summary = message,
            )
        } finally {
            runCatching { Files.deleteIfExists(tempLogFile) }
        }

        val wasCancelled = execResult.cancelled || cancelled.get()
        val combinedOutput = buildCombinedOutput(
            stdout = execResult.stdout,
            stderr = execResult.stderr,
            outLog = outLogContent,
            streamedLines = snapshotLines(outputLines),
        )

        val diagnostics = outputDiagnosticParser(combinedOutput).toMutableList()

        if (wasCancelled) {
            val cancelMsg = "TwinCAT devenv.exe build was cancelled."
            emit("[devenv] $cancelMsg")
            if (diagnostics.none { it.severity == DiagnosticSeverity.ERROR && it.code == CODE_CANCELLED }) {
                diagnostics.add(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_CANCELLED,
                        message = cancelMsg,
                    ),
                )
            }
        } else if (execResult.timedOut) {
            val timeoutMsg = "TwinCAT devenv.exe build timed out after ${timeoutMs}ms."
            emit("[devenv] Error: $timeoutMsg")
            diagnostics.add(
                CompilerDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = CODE_TIMEOUT,
                    message = timeoutMsg,
                ),
            )
        } else if (execResult.exitCode != 0 && diagnostics.none { it.severity == DiagnosticSeverity.ERROR }) {
            val exitMsg = "devenv.exe exited with code ${execResult.exitCode}."
            emit("[devenv] Error: $exitMsg")
            diagnostics.add(
                CompilerDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = CODE_EXECUTION_ERROR,
                    message = exitMsg,
                ),
            )
        }

        val durationMs = elapsedMillisSince(startNanos)
        val errorCount = diagnostics.count { it.severity == DiagnosticSeverity.ERROR }
        val warningCount = diagnostics.count { it.severity == DiagnosticSeverity.WARNING }
        val success = !wasCancelled && !execResult.timedOut && execResult.exitCode == 0 && errorCount == 0
        val effectiveExitCode = when {
            wasCancelled -> EXIT_CODE_CANCELLED
            execResult.timedOut -> EXIT_CODE_TIMEOUT
            execResult.exitCode != 0 -> execResult.exitCode
            errorCount > 0 -> 1
            else -> 0
        }
        val summary = when {
            wasCancelled -> "devenv.exe build cancelled after ${durationMs}ms."
            execResult.timedOut -> "devenv.exe build timed out after ${timeoutMs}ms."
            success -> "devenv.exe build succeeded in ${durationMs}ms ($warningCount warning(s))."
            else -> "devenv.exe build failed in ${durationMs}ms ($errorCount error(s), $warningCount warning(s), exit code $effectiveExitCode)."
        }

        emit("[devenv] $summary")

        return PlcBuildResult(
            success = success,
            exitCode = effectiveExitCode,
            durationMs = durationMs,
            backendMode = mode,
            diagnostics = diagnostics,
            rawOutput = combinedOutput,
            summary = summary,
        )
    }

    override fun deploy(
        request: PlcBuildRequest,
        action: PlcDeployAction,
        onOutputLine: (String) -> Unit,
    ): PlcDeployResult {
        val message = "Deploy action '${action.name}' is not supported in DEVENV_CLI mode: " +
            "devenv.exe / TcXaeShell.exe CLI supports Build and Rebuild only. " +
            "Switch the compiler backend to XAE_ROT_ATTACH or XAE_HEADLESS in Settings -> Tools -> TwinCAT 3.1 Structured Text " +
            "for ActivateConfiguration, GenerateBootProject, PLC Download/Start, Online-Change, and RestartTwinCAT."
        runCatching { onOutputLine("[devenv] $message") }
        return PlcDeployResult(
            success = false,
            action = action,
            message = message,
            rawOutput = "[devenv] $message",
        )
    }

    override fun cancelCurrentBuild() {
        cancelled.set(true)
        currentProcess.getAndSet(null)?.let { process ->
            runCatching { process.destroyForcibly() }
        }
        runCatching { onCancel() }
    }

    private fun resolveConfiguredExecutable(configuredPath: String): Path? {
        val parsed = XaeSolutionResolver.parsePathOrNull(configuredPath) ?: return null
        if (Files.isRegularFile(parsed)) {
            return parsed
        }
        val resolvedViaDetector = toolchainDetector.resolveDevenv(configuredPath)
        if (resolvedViaDetector != null && pathsEqual(resolvedViaDetector, parsed)) {
            return resolvedViaDetector
        }
        return null
    }

    private fun defaultExecuteProcess(
        command: List<String>,
        workingDir: Path,
        timeoutMs: Long,
        onOutputLine: (String) -> Unit,
    ): CliExecutionResult {
        if (cancelled.get()) {
            return CliExecutionResult(exitCode = EXIT_CODE_CANCELLED, cancelled = true)
        }

        val builder = ProcessBuilder(command).redirectErrorStream(false)
        if (Files.isDirectory(workingDir)) {
            builder.directory(workingDir.toFile())
        }

        val process = builder.start()
        currentProcess.set(process)
        if (cancelled.get()) {
            runCatching { process.destroyForcibly() }
        }

        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()

        val stdoutThread = Thread(
            {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(stdoutBuf) {
                            if (stdoutBuf.isNotEmpty()) stdoutBuf.append('\n')
                            stdoutBuf.append(line)
                        }
                        runCatching { onOutputLine(line) }
                    }
                }
            },
            "twincat-devenv-stdout",
        ).apply {
            isDaemon = true
            start()
        }

        val stderrThread = Thread(
            {
                BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(stderrBuf) {
                            if (stderrBuf.isNotEmpty()) stderrBuf.append('\n')
                            stderrBuf.append(line)
                        }
                        runCatching { onOutputLine(line) }
                    }
                }
            },
            "twincat-devenv-stderr",
        ).apply {
            isDaemon = true
            start()
        }

        try {
            val finished = process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { process.destroyForcibly() }
                runCatching { stdoutThread.join(1_000L) }
                runCatching { stderrThread.join(1_000L) }
                return CliExecutionResult(
                    exitCode = EXIT_CODE_TIMEOUT,
                    stdout = synchronized(stdoutBuf) { stdoutBuf.toString() },
                    stderr = synchronized(stderrBuf) { stderrBuf.toString() },
                    timedOut = true,
                    cancelled = cancelled.get(),
                )
            }

            runCatching { stdoutThread.join(2_000L) }
            runCatching { stderrThread.join(2_000L) }

            val wasCancelled = cancelled.get()
            return CliExecutionResult(
                exitCode = if (wasCancelled) EXIT_CODE_CANCELLED else process.exitValue(),
                stdout = synchronized(stdoutBuf) { stdoutBuf.toString() },
                stderr = synchronized(stderrBuf) { stderrBuf.toString() },
                timedOut = false,
                cancelled = wasCancelled,
            )
        } catch (_: InterruptedException) {
            runCatching { process.destroyForcibly() }
            Thread.currentThread().interrupt()
            return CliExecutionResult(
                exitCode = EXIT_CODE_CANCELLED,
                stdout = synchronized(stdoutBuf) { stdoutBuf.toString() },
                stderr = synchronized(stderrBuf) { stderrBuf.toString() },
                cancelled = true,
            )
        } finally {
            currentProcess.compareAndSet(process, null)
        }
    }

    private fun resolveWorkingDirectory(solutionPath: String, projectDir: String): Path {
        val slnParent = XaeSolutionResolver.parsePathOrNull(solutionPath)?.parent
        if (slnParent != null && Files.isDirectory(slnParent)) {
            return slnParent
        }
        val projPath = XaeSolutionResolver.parsePathOrNull(projectDir)
        if (projPath != null && Files.isDirectory(projPath)) {
            return projPath
        }
        return slnParent ?: projPath ?: Path.of(".").toAbsolutePath().normalize()
    }

    private fun buildCombinedOutput(
        stdout: String,
        stderr: String,
        outLog: String,
        streamedLines: String,
    ): String {
        val normalizedStreamed = streamedLines.replace("\r\n", "\n").replace('\r', '\n')
        val normalizedStdout = stdout.replace("\r\n", "\n").replace('\r', '\n').trim()
        val normalizedStderr = stderr.replace("\r\n", "\n").replace('\r', '\n').trim()
        val normalizedOutLog = outLog.replace("\r\n", "\n").replace('\r', '\n').trim()

        val sections = mutableListOf<String>()
        if (normalizedStreamed.isNotBlank()) {
            sections.add(normalizedStreamed)
        }
        if (normalizedStdout.isNotBlank() && !normalizedStreamed.contains(normalizedStdout)) {
            sections.add(normalizedStdout)
        }
        if (normalizedStderr.isNotBlank() && !normalizedStreamed.contains(normalizedStderr)) {
            sections.add(normalizedStderr)
        }
        if (normalizedOutLog.isNotBlank() && !normalizedStreamed.contains(normalizedOutLog)) {
            sections.add(normalizedOutLog)
        }
        return sections.joinToString("\n")
    }

    private fun snapshotLines(lines: MutableList<String>): String = synchronized(lines) {
        lines.joinToString("\n")
    }

    companion object {
        const val CODE_EXECUTABLE_NOT_FOUND: String = "DEVENV_NOT_FOUND"
        const val CODE_EXECUTION_ERROR: String = "DEVENV_ERROR"
        const val CODE_TIMEOUT: String = "DEVENV_TIMEOUT"
        const val CODE_CANCELLED: String = "DEVENV_CANCELLED"

        const val EXIT_CODE_EXECUTABLE_NOT_FOUND: Int = 127
        const val EXIT_CODE_MISSING_SOLUTION: Int = 2
        const val EXIT_CODE_EXECUTION_ERROR: Int = -1
        const val EXIT_CODE_TIMEOUT: Int = -2
        const val EXIT_CODE_CANCELLED: Int = -3

        private const val DEFAULT_CONFIGURATION: String = "Debug"
        private const val DEFAULT_PLATFORM: String = "TwinCAT RT (x64)"
        private const val MIN_TIMEOUT_MS: Long = 5_000L

        private val LOCATION_DIAGNOSTIC_REGEX = Regex(
            """^(?:\d+>)?\s*(.+?)\((\d+)(?:,(\d+))?(?:,\d+(?:,\d+)?)?\)\s*:\s*(error|warning|info|message)\s*([A-Za-z]{1,4}\d{3,5})?\s*:\s*(.+?)(?:\s+\[([^\]]+)\])?\s*$""",
            RegexOption.IGNORE_CASE,
        )

        private val GENERIC_DIAGNOSTIC_REGEX = Regex(
            """^(?:\d+>)?\s*(?:([^:()]+?)\s*:\s*)?(error|warning)\s*([A-Za-z]{1,4}\d{3,5})?\s*:\s*(.+?)(?:\s+\[([^\]]+)\])?\s*$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Builds the standard Visual Studio / TcXaeShell CLI invocation:
         * `[exe, solutionPath, "/Build" | "/Rebuild", "$configuration|$platform", "/Out", outLogFile]`.
         */
        fun buildCommandLine(
            executable: Path,
            solutionPath: String,
            rebuild: Boolean,
            configuration: String,
            platform: String,
            outLogFile: Path,
        ): List<String> = listOf(
            executable.toAbsolutePath().normalize().toString(),
            solutionPath,
            if (rebuild) "/Rebuild" else "/Build",
            "$configuration|$platform",
            "/Out",
            outLogFile.toAbsolutePath().normalize().toString(),
        )

        /**
         * Default regex fallback parser for TwinCAT / Visual Studio / MSBuild CLI output lines,
         * matching both located diagnostics (`file(line,col): error C0046: msg`) and generic lines
         * (`error : ...`, `warning C0195: ...`).
         */
        fun defaultParseCliDiagnostics(output: String): List<CompilerDiagnostic> {
            if (output.isBlank()) return emptyList()

            val results = LinkedHashSet<CompilerDiagnostic>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue

                val locMatch = LOCATION_DIAGNOSTIC_REGEX.matchEntire(line)
                if (locMatch != null) {
                    val filePath = locMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
                    val lineNumber = locMatch.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
                    val columnNumber = locMatch.groupValues[3].toIntOrNull()?.takeIf { it > 0 }
                    val severity = TwinCatXaeBridgeBackend.mapSeverity(locMatch.groupValues[4])
                    val code = locMatch.groupValues[5].trim().takeIf { it.isNotEmpty() }
                    val message = locMatch.groupValues[6].trim()
                    val project = locMatch.groupValues[7].trim().takeIf { it.isNotEmpty() }
                    if (message.isNotEmpty()) {
                        results.add(
                            CompilerDiagnostic(
                                severity = severity,
                                code = code,
                                message = message,
                                filePath = filePath,
                                objectName = TwinCatXaeBridgeBackend.deriveObjectName(filePath),
                                line = lineNumber,
                                column = columnNumber,
                                projectName = project,
                            ),
                        )
                    }
                    continue
                }

                val genericMatch = GENERIC_DIAGNOSTIC_REGEX.matchEntire(line)
                if (genericMatch != null) {
                    val origin = genericMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
                    val severity = TwinCatXaeBridgeBackend.mapSeverity(genericMatch.groupValues[2])
                    val code = genericMatch.groupValues[3].trim().takeIf { it.isNotEmpty() }
                    val message = genericMatch.groupValues[4].trim()
                    val project = genericMatch.groupValues[5].trim().takeIf { it.isNotEmpty() }
                        ?: origin?.takeIf { !it.contains(' ') }
                    if (message.isNotEmpty()) {
                        results.add(
                            CompilerDiagnostic(
                                severity = severity,
                                code = code,
                                message = message,
                                projectName = project,
                            ),
                        )
                    }
                }
            }
            return results.toList()
        }

        internal fun readLogFile(path: Path): String {
            if (!Files.isRegularFile(path)) return ""
            val bytes = runCatching { Files.readAllBytes(path) }.getOrNull() ?: return ""
            if (bytes.isEmpty()) return ""

            val text = when {
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                    String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                    String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
                bytes.size >= 3 &&
                    bytes[0] == 0xEF.toByte() &&
                    bytes[1] == 0xBB.toByte() &&
                    bytes[2] == 0xBF.toByte() ->
                    String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
                else -> String(bytes, StandardCharsets.UTF_8)
            }
            return text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        }

        private fun pathsEqual(a: Path, b: Path): Boolean {
            val normA = a.toAbsolutePath().normalize()
            val normB = b.toAbsolutePath().normalize()
            if (normA == normB) return true
            val isWin = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
            return isWin && normA.toString().equals(normB.toString(), ignoreCase = true)
        }

        private fun elapsedMillisSince(startNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
    }
}
