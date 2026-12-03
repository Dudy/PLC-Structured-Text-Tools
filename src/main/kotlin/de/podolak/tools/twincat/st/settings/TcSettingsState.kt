package de.podolak.tools.twincat.st.settings

import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsTransportMode
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode

/**
 * Persistent plugin settings state for TwinCAT 3.1 (4026) XAE compilation, ADS runtime monitoring,
 * and plain-text XML projection editor behavior.
 *
 * All properties are mutable `var`s with default values so Kotlin generates a public no-arg
 * constructor compatible with IntelliJ's `PersistentStateComponent` XML serializer.
 */
data class TcSettingsState(
    // --- TwinCAT 3.1 (4026) XAE & Compiler Bridge ---
    var compilerBackendMode: CompilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH,
    var preferRunningXaeRot: Boolean = true,
    var keepHeadlessXaeWarm: Boolean = true,
    var xaeDteProgId: String = "TcXaeShell.DTE.17.0",
    var tcXaeShellPath: String = "",
    var devenvPath: String = "",
    var powerShellPath: String = "powershell.exe",
    var defaultSolutionPath: String = "",
    var defaultPlcProjPath: String = "",
    var buildConfiguration: String = "Debug",
    var buildTargetPlatform: String = "TwinCAT RT (x64)",
    var buildTimeoutSeconds: Int = 300,
    var reloadProjectBeforeBuild: Boolean = false,
    var autoFocusAdsLogOnDeploy: Boolean = true,

    // --- TwinCAT 3.1 (4026) XAR Runtime & ADS Logger ---
    var adsTransportMode: AdsTransportMode = AdsTransportMode.AUTO,
    var adsAmsNetId: String = AdsConstants.LOCAL_AMS_NET_ID,
    var adsHost: String = "127.0.0.1",
    var adsTcpPort: Int = AdsConstants.DEFAULT_AMS_TCP_PORT,
    var adsPlcPort: Int = AdsConstants.AMSPORT_PLC_RUNTIME_1,
    var adsLoggerPort: Int = AdsConstants.AMSPORT_LOGGER,
    var tcAdsDllPath: String = "",
    var adsAutoConnectOnStartup: Boolean = true,
    var adsAutoReconnect: Boolean = true,
    var adsPollIntervalMs: Int = 2000,
    var adsLogMaxLines: Int = 10_000,

    // --- Plain-Text ST Editor & XML Round-Trip ---
    var openXmlAsStTextByDefault: Boolean = true,
    var showRawXmlEditorTab: Boolean = true,
    var flushStToXmlOnSave: Boolean = true,
    var flushStToXmlBeforeBuild: Boolean = true,
    var autoReloadOnExternalXmlChange: Boolean = true,
    var enforceVarBlockTopConvention: Boolean = true,
    var defaultProductVersion: String = "3.1.4026.0",
) {
    /**
     * Builds an immutable [AdsConnectionConfig] snapshot from the current ADS settings.
     */
    fun toAdsConnectionConfig(): AdsConnectionConfig = AdsConnectionConfig(
        amsNetId = adsAmsNetId,
        host = adsHost,
        tcpPort = adsTcpPort,
        plcPort = adsPlcPort,
        loggerPort = adsLoggerPort,
        transportMode = adsTransportMode,
        tcAdsDllPath = tcAdsDllPath,
    )
}
