package de.podolak.tools.twincat.st.compiler

import de.podolak.tools.twincat.st.model.XmlSectionKind

/**
 * Execution backend used to build and deploy TwinCAT 3.1 (4026) PLC projects.
 */
enum class CompilerBackendMode {
    XAE_ROT_ATTACH,
    XAE_HEADLESS,
    DEVENV_CLI,
    MOCK,
}

/**
 * Severity level of a normalized PLC compiler diagnostic.
 */
enum class DiagnosticSeverity {
    ERROR,
    WARNING,
    INFO,
}

/**
 * Normalized compiler diagnostic mapped from XAE DTE ErrorList items or CLI build logs.
 */
data class CompilerDiagnostic(
    val severity: DiagnosticSeverity,
    val code: String? = null,
    val message: String,
    val filePath: String? = null,
    val objectName: String? = null,
    val memberName: String? = null,
    val section: XmlSectionKind? = null,
    val line: Int? = null,
    val column: Int? = null,
    val projectName: String? = null,
    val isProjectedLine: Boolean = false,
)

/**
 * Input parameters for a TwinCAT PLC build or deploy request.
 */
data class PlcBuildRequest(
    val projectDir: String,
    val solutionPath: String? = null,
    val plcProjPath: String? = null,
    val rebuild: Boolean = false,
    val targetPlatform: String = "TwinCAT RT (x64)",
    val configuration: String = "Debug",
    val modifiedFiles: List<String> = emptyList(),
)

/**
 * Outcome of executing a PLC build through a [PlcCompilerBackend].
 */
data class PlcBuildResult(
    val success: Boolean,
    val exitCode: Int,
    val durationMs: Long,
    val backendMode: CompilerBackendMode,
    val diagnostics: List<CompilerDiagnostic> = emptyList(),
    val rawOutput: String = "",
    val summary: String = "",
)

/**
 * Supported TwinCAT XAE / XAR deployment operations.
 */
enum class PlcDeployAction {
    ACTIVATE_CONFIGURATION,
    GENERATE_BOOT_PROJECT,
    PLC_DOWNLOAD_START,
    PLC_ONLINE_CHANGE,
    RESTART_TWINCAT,
}

/**
 * Outcome of executing a deployment action on a TwinCAT target runtime.
 */
data class PlcDeployResult(
    val success: Boolean,
    val action: PlcDeployAction,
    val message: String,
    val rawOutput: String = "",
)

/**
 * Abstraction for TwinCAT PLC compilation and deployment backends.
 */
interface PlcCompilerBackend {
    val mode: CompilerBackendMode

    fun isAvailable(): Boolean

    fun build(
        request: PlcBuildRequest,
        onOutputLine: (String) -> Unit = {},
    ): PlcBuildResult

    fun deploy(
        request: PlcBuildRequest,
        action: PlcDeployAction,
        onOutputLine: (String) -> Unit = {},
    ): PlcDeployResult

    fun cancelCurrentBuild()
}
