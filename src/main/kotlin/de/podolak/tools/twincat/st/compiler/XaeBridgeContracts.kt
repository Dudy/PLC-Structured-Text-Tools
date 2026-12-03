package de.podolak.tools.twincat.st.compiler

/**
 * Live connection and health status of the persistent TwinCAT 3.1.4026 XAE Automation Bridge.
 */
data class XaeBridgeStatus(
    val connected: Boolean,
    val mode: String,
    val dteProgId: String? = null,
    val solutionOpen: String? = null,
    val elevationWarning: String? = null,
    val lastError: String? = null,
)

/**
 * Raw structured error item returned from `DTE2.ToolWindows.ErrorList.ErrorItems`.
 */
data class XaeErrorItem(
    val level: String,
    val code: String? = null,
    val description: String,
    val fileName: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val project: String? = null,
)

/**
 * Standard JSON-Lines response envelope from the persistent XAE Automation Bridge worker.
 */
data class XaeBridgeResponse(
    val ok: Boolean,
    val command: String,
    val message: String,
    val exitCode: Int = 0,
    val errors: List<XaeErrorItem> = emptyList(),
    val data: Map<String, String> = emptyMap(),
)

/**
 * Client contract for communicating with the TwinCAT XAE Automation Bridge (ROT-attach or headless DTE).
 */
interface XaeBridgeClient : AutoCloseable {
    fun status(): XaeBridgeStatus

    fun attachOrOpen(
        solutionPath: String,
        preferRot: Boolean = true,
    ): XaeBridgeResponse

    fun build(
        solutionPath: String,
        plcProjPath: String? = null,
        rebuild: Boolean = false,
        configuration: String = "Debug",
        platform: String = "TwinCAT RT (x64)",
        onLog: (String) -> Unit = {},
    ): XaeBridgeResponse

    fun deploy(
        solutionPath: String,
        action: PlcDeployAction,
        onLog: (String) -> Unit = {},
    ): XaeBridgeResponse

    fun reloadProject(plcProjPath: String): XaeBridgeResponse
}
