package de.podolak.tools.twincat.st.compiler.xae

import com.sun.jna.Platform
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.CompilerOutputParser
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.compiler.XaeBridgeClient
import de.podolak.tools.twincat.st.compiler.XaeErrorItem
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.project.PlcProjParser
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.settings.ToolchainAutoDetector
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolved TwinCAT solution (`.sln`) and optional PLC project (`.plcproj`) paths for a build or deploy request.
 */
internal data class ResolvedBuildTargets(
    val solutionPath: String?,
    val plcProjPath: String?,
)

/**
 * Shared resolution logic for TwinCAT `.sln` and `.plcproj` targets across XAE and CLI compiler backends.
 */
internal object XaeSolutionResolver {

    fun resolve(request: PlcBuildRequest, settings: TcSettingsState): ResolvedBuildTargets {
        var solutionPath = request.solutionPath?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.defaultSolutionPath.trim().takeIf { it.isNotEmpty() }
        var plcProjPath = request.plcProjPath?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.defaultPlcProjPath.trim().takeIf { it.isNotEmpty() }

        if (solutionPath == null && plcProjPath != null) {
            val plcPath = parsePathOrNull(plcProjPath)
            if (plcPath != null) {
                solutionPath = runCatching {
                    if (Files.isRegularFile(plcPath)) {
                        PlcProjParser.parse(plcPath).solutionPath?.takeIf { it.isNotBlank() }
                    } else {
                        val tsProj = PlcProjParser.findParentTsProj(plcPath)
                        PlcProjParser.findParentSolution(plcPath, tsProj)?.toString()
                    }
                }.getOrNull()
            }
        }

        if ((solutionPath == null || plcProjPath == null) && request.projectDir.isNotBlank()) {
            val projectDirPath = parsePathOrNull(request.projectDir)
            if (projectDirPath != null && Files.isDirectory(projectDirPath)) {
                val discovered = runCatching {
                    TcProjectService.discoverProjectsIn(projectDirPath)
                }.getOrDefault(emptyList())

                val primary = TcProjectService.selectPrimaryProject(discovered)
                if (plcProjPath == null) {
                    plcProjPath = primary?.plcProjPath?.takeIf { it.isNotBlank() }
                        ?: discovered.firstNotNullOfOrNull { it.plcProjPath.takeIf { p -> p.isNotBlank() } }
                }
                if (solutionPath == null) {
                    solutionPath = primary?.solutionPath?.takeIf { it.isNotBlank() }
                        ?: discovered.firstNotNullOfOrNull { it.solutionPath?.takeIf { s -> s.isNotBlank() } }
                        ?: findDirectSolutionIn(projectDirPath)?.toString()
                }
            }
        }

        return ResolvedBuildTargets(
            solutionPath = solutionPath,
            plcProjPath = plcProjPath,
        )
    }

    internal fun parsePathOrNull(raw: String?): Path? {
        val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
        if (cleaned.isEmpty()) return null
        return try {
            Path.of(cleaned).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun findDirectSolutionIn(projectDir: Path): Path? = runCatching {
        Files.list(projectDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .filter { it.fileName?.toString()?.endsWith(".sln", ignoreCase = true) == true }
                .map { it.toAbsolutePath().normalize() }
                .toList()
                .sortedBy { it.fileName?.toString().orEmpty().lowercase(Locale.ROOT) }
                .firstOrNull()
        }
    }.getOrNull()
}

/**
 * TwinCAT 3.1 (4026) compiler and deployment backend backed by the persistent XAE Automation Bridge
 * ([XaeBridgeClient]), supporting both [CompilerBackendMode.XAE_ROT_ATTACH] (attaching to a running
 * TcXaeShell / Visual Studio 2022 instance via Windows ROT) and [CompilerBackendMode.XAE_HEADLESS]
 * (persistent background `TcXaeShell.DTE.17.0` instance).
 */
class TwinCatXaeBridgeBackend(
    private val bridgeClient: XaeBridgeClient,
    private val settingsProvider: () -> TcSettingsState = { TcSettingsState() },
    override val mode: CompilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH,
    private val onCancel: () -> Unit = { (bridgeClient as? XaeBridgeProcessManager)?.cancelCurrentCommand() },
    private val errorItemConverter: (List<XaeErrorItem>) -> List<CompilerDiagnostic> = ::defaultConvertErrorItems,
    private val availabilityCheck: () -> Boolean = { defaultAvailabilityCheck(bridgeClient, settingsProvider) },
) : PlcCompilerBackend {

    init {
        require(mode == CompilerBackendMode.XAE_ROT_ATTACH || mode == CompilerBackendMode.XAE_HEADLESS) {
            "TwinCatXaeBridgeBackend only supports XAE_ROT_ATTACH or XAE_HEADLESS, got $mode"
        }
    }

    override fun isAvailable(): Boolean = runCatching { availabilityCheck() }.getOrDefault(false)

    override fun build(
        request: PlcBuildRequest,
        onOutputLine: (String) -> Unit,
    ): PlcBuildResult {
        val startNanos = System.nanoTime()
        val outputLines = mutableListOf<String>()

        fun emit(line: String) {
            outputLines.add(line)
            runCatching { onOutputLine(line) }
        }

        val settings = settingsProvider()
        val targets = XaeSolutionResolver.resolve(request, settings)
        val solutionPath = targets.solutionPath
        val plcProjPath = targets.plcProjPath

        if (solutionPath.isNullOrBlank()) {
            val message = "No TwinCAT solution (.sln) file could be resolved for '${request.projectDir}'. " +
                "Configure 'Default Solution Path (.sln)' in Settings -> Tools -> TwinCAT 3.1 Structured Text " +
                "or specify solutionPath in the build request."
            emit("[XAE] Error: $message")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_MISSING_SOLUTION,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_MISSING_SOLUTION,
                        message = message,
                    ),
                ),
                rawOutput = outputLines.joinToString("\n"),
                summary = "Build aborted: TwinCAT solution (.sln) path not configured or discovered.",
            )
        }

        val configuration = request.configuration.trim()
            .ifEmpty { settings.buildConfiguration.trim().ifEmpty { DEFAULT_CONFIGURATION } }
        val platform = request.targetPlatform.trim()
            .ifEmpty { settings.buildTargetPlatform.trim().ifEmpty { DEFAULT_PLATFORM } }
        val modeLabel = if (mode == CompilerBackendMode.XAE_HEADLESS) "HEADLESS" else "ROT"

        emit("[XAE][$modeLabel] Starting ${if (request.rebuild) "Rebuild" else "Build"} ($configuration|$platform) for '$solutionPath'...")

        if (settings.reloadProjectBeforeBuild && !plcProjPath.isNullOrBlank()) {
            emit("[XAE][$modeLabel] Reloading PLC project before build: $plcProjPath")
            val reloadResp = runCatching { bridgeClient.reloadProject(plcProjPath) }
                .getOrElse { ex ->
                    emit("[XAE][$modeLabel] Warning: Reload project request failed (${ex.message}); continuing build.")
                    null
                }
            if (reloadResp != null) {
                if (reloadResp.ok) {
                    emit("[XAE][$modeLabel] ${reloadResp.message.ifBlank { "PLC project reloaded." }}")
                } else {
                    emit("[XAE][$modeLabel] Warning: Reload project reported: ${reloadResp.message}")
                }
            }
        }

        val response = try {
            bridgeClient.build(
                solutionPath = solutionPath,
                plcProjPath = plcProjPath,
                rebuild = request.rebuild,
                configuration = configuration,
                platform = platform,
                onLog = { logLine -> emit(logLine) },
            )
        } catch (ex: Exception) {
            val errMsg = "TwinCAT XAE bridge invocation failed: ${ex.message ?: ex.javaClass.simpleName}"
            emit("[XAE][$modeLabel] Error: $errMsg")
            return PlcBuildResult(
                success = false,
                exitCode = EXIT_CODE_BRIDGE_ERROR,
                durationMs = elapsedMillisSince(startNanos),
                backendMode = mode,
                diagnostics = listOf(
                    CompilerDiagnostic(
                        severity = DiagnosticSeverity.ERROR,
                        code = CODE_BRIDGE_ERROR,
                        message = errMsg,
                    ),
                ),
                rawOutput = outputLines.joinToString("\n"),
                summary = errMsg,
            )
        }

        val buildOutput = response.data["buildOutput"]
        val diagnostics = if (buildOutput != null) {
            buildOutput.lineSequence().filter { it.isNotBlank() }.forEach(::emit)
            CompilerOutputParser.parseBuildOutput(buildOutput, nativeXaeOutput = true).toMutableList()
        } else {
            errorItemConverter(response.errors).toMutableList()
        }

        val elevationWarning = response.data[DATA_KEY_ELEVATION_WARNING]?.trim()?.takeIf { it.isNotEmpty() }
        if (elevationWarning != null) {
            emit("[XAE][UAC] $elevationWarning")
            val failedDueToElevation = !response.ok && (
                response.message.contains("elevation", ignoreCase = true) ||
                    response.message.contains("uac", ignoreCase = true) ||
                    response.message.contains("rot", ignoreCase = true) ||
                    response.message.contains("attach", ignoreCase = true) ||
                    response.message.contains("privilege", ignoreCase = true) ||
                    diagnostics.none { it.severity == DiagnosticSeverity.ERROR }
                )
            diagnostics.add(
                CompilerDiagnostic(
                    severity = if (failedDueToElevation) DiagnosticSeverity.ERROR else DiagnosticSeverity.WARNING,
                    code = CODE_UAC_ELEVATION,
                    message = elevationWarning,
                ),
            )
        }

        if (!response.ok && diagnostics.none { it.severity == DiagnosticSeverity.ERROR }) {
            val fallbackCode = when (response.exitCode) {
                XaeBridgeProcessManager.EXIT_CODE_CANCELLED -> CODE_CANCELLED
                XaeBridgeProcessManager.EXIT_CODE_TIMEOUT -> CODE_TIMEOUT
                else -> CODE_BRIDGE_ERROR
            }
            diagnostics.add(
                CompilerDiagnostic(
                    severity = DiagnosticSeverity.ERROR,
                    code = fallbackCode,
                    message = response.message.trim().ifEmpty {
                        "TwinCAT XAE build failed with exit code ${response.exitCode}."
                    },
                ),
            )
        }

        val durationMs = elapsedMillisSince(startNanos)
        val errorCount = diagnostics.count { it.severity == DiagnosticSeverity.ERROR }
        val warningCount = diagnostics.count { it.severity == DiagnosticSeverity.WARNING }
        val success = response.ok && errorCount == 0
        val exitCode = when {
            !success && response.exitCode != 0 -> response.exitCode
            !success -> 1
            else -> 0
        }
        val summary = response.message.trim().takeIf { buildOutput == null && it.isNotEmpty() } ?: run {
            if (success) {
                "TwinCAT XAE build succeeded in ${durationMs}ms ($warningCount warning(s))."
            } else {
                "TwinCAT XAE build failed in ${durationMs}ms ($errorCount error(s), $warningCount warning(s))."
            }
        }

        emit("[XAE][$modeLabel] $summary")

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
        val outputLines = mutableListOf<String>()

        fun emit(line: String) {
            outputLines.add(line)
            runCatching { onOutputLine(line) }
        }

        val settings = settingsProvider()
        val targets = XaeSolutionResolver.resolve(request, settings)
        val solutionPath = targets.solutionPath

        if (solutionPath.isNullOrBlank()) {
            val message = "Deploy aborted (${action.name}): No TwinCAT solution (.sln) file found for '${request.projectDir}'. " +
                "Configure 'Default Solution Path (.sln)' in Settings -> Tools -> TwinCAT 3.1 Structured Text."
            emit("[XAE] Error: $message")
            return PlcDeployResult(
                success = false,
                action = action,
                message = message,
                rawOutput = outputLines.joinToString("\n"),
            )
        }

        val modeLabel = if (mode == CompilerBackendMode.XAE_HEADLESS) "HEADLESS" else "ROT"
        emit("[XAE][$modeLabel] Executing deploy action ${action.name} on '$solutionPath'...")

        val response = try {
            bridgeClient.deploy(
                solutionPath = solutionPath,
                action = action,
                onLog = { logLine -> emit(logLine) },
            )
        } catch (ex: Exception) {
            val errMsg = "TwinCAT XAE deploy '${action.name}' failed: ${ex.message ?: ex.javaClass.simpleName}"
            emit("[XAE][$modeLabel] Error: $errMsg")
            return PlcDeployResult(
                success = false,
                action = action,
                message = errMsg,
                rawOutput = outputLines.joinToString("\n"),
            )
        }

        val elevationWarning = response.data[DATA_KEY_ELEVATION_WARNING]?.trim()?.takeIf { it.isNotEmpty() }
        if (elevationWarning != null) {
            emit("[XAE][UAC] $elevationWarning")
        }

        val baseMessage = response.message.trim().ifEmpty {
            if (response.ok) {
                "TwinCAT deploy action ${action.name} completed."
            } else {
                "TwinCAT deploy action ${action.name} failed (exit code ${response.exitCode})."
            }
        }
        emit("[XAE][$modeLabel] $baseMessage")

        val finalMessage = if (elevationWarning != null && !response.ok && !baseMessage.contains(elevationWarning)) {
            "$baseMessage ($elevationWarning)"
        } else {
            baseMessage
        }

        return PlcDeployResult(
            success = response.ok,
            action = action,
            message = finalMessage,
            rawOutput = outputLines.joinToString("\n"),
        )
    }

    override fun cancelCurrentBuild() {
        runCatching { onCancel() }
    }

    companion object {
        const val DATA_KEY_ELEVATION_WARNING: String = "elevationWarning"
        const val CODE_MISSING_SOLUTION: String = "TC_NO_SLN"
        const val CODE_UAC_ELEVATION: String = "XAE_UAC"
        const val CODE_BRIDGE_ERROR: String = "XAE_BRIDGE"
        const val CODE_CANCELLED: String = "XAE_CANCELLED"
        const val CODE_TIMEOUT: String = "XAE_TIMEOUT"

        const val EXIT_CODE_MISSING_SOLUTION: Int = 2
        const val EXIT_CODE_BRIDGE_ERROR: Int = -1

        private const val DEFAULT_CONFIGURATION: String = "Debug"
        private const val DEFAULT_PLATFORM: String = "TwinCAT RT (x64)"

        /**
         * Default mapper converting raw DTE ErrorList [XaeErrorItem] entries into normalized
         * [CompilerDiagnostic] instances.
         */
        fun defaultConvertErrorItems(items: List<XaeErrorItem>): List<CompilerDiagnostic> =
            items.map { item ->
                val filePath = item.fileName?.trim()?.takeIf { it.isNotEmpty() }
                CompilerDiagnostic(
                    severity = mapSeverity(item.level),
                    code = item.code?.trim()?.takeIf { it.isNotEmpty() },
                    message = item.description.trim().ifEmpty { "TwinCAT compiler diagnostic" },
                    filePath = filePath,
                    objectName = deriveObjectName(filePath),
                    line = item.line?.takeIf { it > 0 },
                    column = item.column?.takeIf { it > 0 },
                    projectName = item.project?.trim()?.takeIf { it.isNotEmpty() },
                )
            }

        /**
         * Maps raw XAE / DTE error level strings (e.g. `"ERROR"`, `"WARNING"`, `"INFO"`, `"HIGH"`, `"MEDIUM"`)
         * to [DiagnosticSeverity].
         */
        fun mapSeverity(rawLevel: String?): DiagnosticSeverity {
            val normalized = rawLevel?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return when {
                normalized.isEmpty() -> DiagnosticSeverity.ERROR
                normalized.contains("ERROR") || normalized.contains("HIGH") ||
                    normalized.contains("FATAL") || normalized.contains("CRITICAL") -> DiagnosticSeverity.ERROR
                normalized.contains("WARN") || normalized.contains("MEDIUM") -> DiagnosticSeverity.WARNING
                else -> DiagnosticSeverity.INFO
            }
        }

        internal fun deriveObjectName(filePath: String?): String? {
            if (filePath.isNullOrBlank()) return null
            val baseName = filePath.trim().substringAfterLast('/').substringAfterLast('\\')
            if (baseName.isEmpty()) return null
            val tcKind = TcFileKind.fromFileName(baseName)
            if (tcKind != null) {
                return baseName.substring(0, baseName.length - tcKind.extension.length)
                    .takeIf { it.isNotEmpty() }
            }
            if (baseName.endsWith(".st", ignoreCase = true)) {
                return baseName.substring(0, baseName.length - 3).takeIf { it.isNotEmpty() }
            }
            return null
        }

        private fun defaultAvailabilityCheck(
            bridgeClient: XaeBridgeClient,
            settingsProvider: () -> TcSettingsState,
        ): Boolean {
            if (!Platform.isWindows()) return false
            if ((bridgeClient as? XaeBridgeProcessManager)?.isWorkerRunning == true) return true

            val settings = settingsProvider()
            val psPath = settings.powerShellPath.trim()
            if (psPath.isNotEmpty() && (psPath.contains('\\') || psPath.contains('/'))) {
                val psFile = XaeSolutionResolver.parsePathOrNull(psPath)
                if (psFile == null || !Files.isRegularFile(psFile)) {
                    return false
                }
            }

            val detector = ToolchainAutoDetector()
            if (detector.detectDteProgIds().isNotEmpty()) return true
            if (detector.resolveDevenv(settings.tcXaeShellPath) != null) return true
            if (detector.resolveDevenv(settings.devenvPath) != null) return true
            return false
        }

        private fun elapsedMillisSince(startNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
    }
}
