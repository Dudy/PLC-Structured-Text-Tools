package de.podolak.tools.twincat.st.compiler

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import de.podolak.tools.twincat.st.compiler.mock.MockCompilerBackend
import de.podolak.tools.twincat.st.compiler.xae.DevenvCliFallbackBackend
import de.podolak.tools.twincat.st.compiler.xae.TwinCatXaeBridgeBackend
import de.podolak.tools.twincat.st.compiler.xae.XaeBridgeProcessManager
import de.podolak.tools.twincat.st.settings.TcSettingsService
import de.podolak.tools.twincat.st.settings.TcSettingsState

/**
 * Project-scoped registry and lifecycle owner for TwinCAT 3.1 (4026) PLC compiler & deploy backends.
 *
 * Owns a single persistent [XaeBridgeProcessManager] per IntelliJ project so that Settings
 * connection tests, incremental builds, and target deployment actions reuse the same warm
 * COM/DTE XAE worker, and shuts it down cleanly when the project is disposed.
 */
@Service(Service.Level.PROJECT)
class PlcCompilerBackendRegistry internal constructor(
    private val settingsProvider: () -> TcSettingsState,
    private val xaeBridgeManager: XaeBridgeProcessManager,
    private val xaeRotBackendFactory: (XaeBridgeProcessManager, () -> TcSettingsState) -> PlcCompilerBackend,
    private val xaeHeadlessBackendFactory: (XaeBridgeProcessManager, () -> TcSettingsState) -> PlcCompilerBackend,
    private val devenvBackendFactory: (() -> TcSettingsState) -> PlcCompilerBackend,
    private val mockBackendFactory: () -> PlcCompilerBackend,
) : Disposable {

    @Suppress("unused")
    constructor(project: Project) : this(
        settingsProvider = ::readAppSettingsOrDefault,
        xaeBridgeManager = XaeBridgeProcessManager(settingsProvider = ::readAppSettingsOrDefault),
        xaeRotBackendFactory = { manager, settings ->
            TwinCatXaeBridgeBackend(
                bridgeClient = manager,
                settingsProvider = settings,
                mode = CompilerBackendMode.XAE_ROT_ATTACH,
            )
        },
        xaeHeadlessBackendFactory = { manager, settings ->
            TwinCatXaeBridgeBackend(
                bridgeClient = manager,
                settingsProvider = settings,
                mode = CompilerBackendMode.XAE_HEADLESS,
            )
        },
        devenvBackendFactory = { settings ->
            DevenvCliFallbackBackend(settingsProvider = settings)
        },
        mockBackendFactory = { MockCompilerBackend() },
    )

    private val xaeRotBackend: PlcCompilerBackend by lazy {
        xaeRotBackendFactory(xaeBridgeManager, settingsProvider)
    }

    private val xaeHeadlessBackend: PlcCompilerBackend by lazy {
        xaeHeadlessBackendFactory(xaeBridgeManager, settingsProvider)
    }

    private val devenvBackend: PlcCompilerBackend by lazy {
        devenvBackendFactory(settingsProvider)
    }

    private val mockBackend: PlcCompilerBackend by lazy {
        mockBackendFactory()
    }

    /**
     * Returns the single project-scoped persistent [XaeBridgeProcessManager] shared across
     * Settings connection tests, ROT-attach builds, headless builds, and deploy actions.
     */
    fun getXaeBridgeClient(): XaeBridgeProcessManager = xaeBridgeManager

    /**
     * Returns the exact [PlcCompilerBackend] implementation registered for [mode] without fallback.
     */
    fun getBackend(mode: CompilerBackendMode): PlcCompilerBackend = when (mode) {
        CompilerBackendMode.XAE_ROT_ATTACH -> xaeRotBackend
        CompilerBackendMode.XAE_HEADLESS -> xaeHeadlessBackend
        CompilerBackendMode.DEVENV_CLI -> devenvBackend
        CompilerBackendMode.MOCK -> mockBackend
    }

    /**
     * Resolves a [PlcCompilerBackend] starting from [preferredMode] (defaulting to the configured
     * [TcSettingsState.compilerBackendMode]).
     *
     * When [allowFallback] is `false`, returns the exact backend for [preferredMode].
     * When [allowFallback] is `true`, walks the deterministic fallback chain
     * (`XAE_ROT_ATTACH -> XAE_HEADLESS -> DEVENV_CLI -> MOCK`) and returns the first backend whose
     * [PlcCompilerBackend.isAvailable] returns `true`.
     */
    fun resolveBackend(
        preferredMode: CompilerBackendMode = settingsProvider().compilerBackendMode,
        allowFallback: Boolean = false,
    ): PlcCompilerBackend {
        if (!allowFallback) {
            return getBackend(preferredMode)
        }

        for (candidateMode in fallbackOrderFor(preferredMode)) {
            val candidate = getBackend(candidateMode)
            if (runCatching { candidate.isAvailable() }.getOrDefault(false)) {
                return candidate
            }
        }
        return getBackend(preferredMode)
    }

    /**
     * Convenience wrapper resolving the currently configured active backend from settings.
     */
    fun getActiveBackend(allowFallback: Boolean = false): PlcCompilerBackend =
        resolveBackend(
            preferredMode = settingsProvider().compilerBackendMode,
            allowFallback = allowFallback,
        )

    /**
     * Returns all registered compiler backends keyed by [CompilerBackendMode].
     */
    fun allBackends(): Map<CompilerBackendMode, PlcCompilerBackend> = linkedMapOf(
        CompilerBackendMode.XAE_ROT_ATTACH to xaeRotBackend,
        CompilerBackendMode.XAE_HEADLESS to xaeHeadlessBackend,
        CompilerBackendMode.DEVENV_CLI to devenvBackend,
        CompilerBackendMode.MOCK to mockBackend,
    )

    /**
     * Requests cancellation on the shared XAE bridge worker and all backend instances.
     */
    fun cancelCurrentBuild() {
        runCatching { xaeBridgeManager.cancelCurrentCommand() }
        runCatching { devenvBackend.cancelCurrentBuild() }
        runCatching { mockBackend.cancelCurrentBuild() }
    }

    override fun dispose() {
        runCatching { xaeBridgeManager.close() }
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): PlcCompilerBackendRegistry = project.service()

        /**
         * Returns the ordered fallback chain starting at [preferredMode].
         */
        fun fallbackOrderFor(preferredMode: CompilerBackendMode): List<CompilerBackendMode> = when (preferredMode) {
            CompilerBackendMode.XAE_ROT_ATTACH -> listOf(
                CompilerBackendMode.XAE_ROT_ATTACH,
                CompilerBackendMode.XAE_HEADLESS,
                CompilerBackendMode.DEVENV_CLI,
                CompilerBackendMode.MOCK,
            )

            CompilerBackendMode.XAE_HEADLESS -> listOf(
                CompilerBackendMode.XAE_HEADLESS,
                CompilerBackendMode.DEVENV_CLI,
                CompilerBackendMode.MOCK,
            )

            CompilerBackendMode.DEVENV_CLI -> listOf(
                CompilerBackendMode.DEVENV_CLI,
                CompilerBackendMode.MOCK,
            )

            CompilerBackendMode.MOCK -> listOf(
                CompilerBackendMode.MOCK,
            )
        }

        internal fun createForTesting(
            settingsProvider: () -> TcSettingsState = { TcSettingsState() },
            xaeBridgeManager: XaeBridgeProcessManager = XaeBridgeProcessManager(settingsProvider = settingsProvider),
            xaeRotBackend: PlcCompilerBackend? = null,
            xaeHeadlessBackend: PlcCompilerBackend? = null,
            devenvBackend: PlcCompilerBackend? = null,
            mockBackend: PlcCompilerBackend? = null,
        ): PlcCompilerBackendRegistry = PlcCompilerBackendRegistry(
            settingsProvider = settingsProvider,
            xaeBridgeManager = xaeBridgeManager,
            xaeRotBackendFactory = { manager, settings ->
                xaeRotBackend ?: TwinCatXaeBridgeBackend(
                    bridgeClient = manager,
                    settingsProvider = settings,
                    mode = CompilerBackendMode.XAE_ROT_ATTACH,
                )
            },
            xaeHeadlessBackendFactory = { manager, settings ->
                xaeHeadlessBackend ?: TwinCatXaeBridgeBackend(
                    bridgeClient = manager,
                    settingsProvider = settings,
                    mode = CompilerBackendMode.XAE_HEADLESS,
                )
            },
            devenvBackendFactory = { settings ->
                devenvBackend ?: DevenvCliFallbackBackend(settingsProvider = settings)
            },
            mockBackendFactory = { mockBackend ?: MockCompilerBackend() },
        )

        private fun readAppSettingsOrDefault(): TcSettingsState {
            val app = ApplicationManager.getApplication() ?: return TcSettingsState()
            return try {
                app.getService(TcSettingsService::class.java)?.currentState ?: TcSettingsState()
            } catch (_: Throwable) {
                TcSettingsState()
            }
        }
    }
}
