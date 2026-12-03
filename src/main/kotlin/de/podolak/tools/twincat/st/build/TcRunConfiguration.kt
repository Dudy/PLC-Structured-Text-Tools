package de.podolak.tools.twincat.st.build

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackendRegistry
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import java.awt.BorderLayout
import java.awt.Component
import java.io.OutputStream
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Deploy action choices exposed by [TcRunConfiguration] (`Build Only` plus all 5 [PlcDeployAction]s).
 */
enum class TcRunDeployOption(
    val storageValue: String,
    val displayName: String,
    val deployAction: PlcDeployAction?,
) {
    NONE(
        storageValue = TcRunConfigurationOptions.DEPLOY_ACTION_NONE,
        displayName = "Build Only",
        deployAction = null,
    ),
    ACTIVATE_CONFIGURATION(
        storageValue = PlcDeployAction.ACTIVATE_CONFIGURATION.name,
        displayName = "Activate Configuration",
        deployAction = PlcDeployAction.ACTIVATE_CONFIGURATION,
    ),
    GENERATE_BOOT_PROJECT(
        storageValue = PlcDeployAction.GENERATE_BOOT_PROJECT.name,
        displayName = "Generate Boot Project",
        deployAction = PlcDeployAction.GENERATE_BOOT_PROJECT,
    ),
    PLC_DOWNLOAD_START(
        storageValue = PlcDeployAction.PLC_DOWNLOAD_START.name,
        displayName = "PLC Download & Start",
        deployAction = PlcDeployAction.PLC_DOWNLOAD_START,
    ),
    PLC_ONLINE_CHANGE(
        storageValue = PlcDeployAction.PLC_ONLINE_CHANGE.name,
        displayName = "PLC Online Change",
        deployAction = PlcDeployAction.PLC_ONLINE_CHANGE,
    ),
    RESTART_TWINCAT(
        storageValue = PlcDeployAction.RESTART_TWINCAT.name,
        displayName = "Restart TwinCAT",
        deployAction = PlcDeployAction.RESTART_TWINCAT,
    );

    companion object {
        /**
         * Resolves a persisted [TcRunConfigurationOptions.deployActionName] string into a [TcRunDeployOption].
         *
         * `"NONE"`, blank, null, or unrecognized values resolve safely to [NONE] (Build Only).
         */
        fun fromStorageValue(value: String?): TcRunDeployOption {
            val trimmed = value?.trim()
            if (trimmed.isNullOrEmpty()) return NONE
            return entries.firstOrNull { it.storageValue.equals(trimmed, ignoreCase = true) } ?: NONE
        }

        /**
         * Resolves a persisted [TcRunConfigurationOptions.deployActionName] directly to its
         * [PlcDeployAction], or `null` for Build-only execution (`"NONE"`).
         */
        fun resolveDeployAction(value: String?): PlcDeployAction? =
            fromStorageValue(value).deployAction
    }
}

/**
 * IntelliJ Run Configuration type for building and deploying TwinCAT 3.1 Structured Text PLC projects.
 */
class TcRunConfigurationType : ConfigurationTypeBase(
    ID,
    DISPLAY_NAME,
    DESCRIPTION,
    NotNullLazyValue.lazy { TcIcons.TC_PRG },
) {
    init {
        addFactory(TcRunConfigurationFactory(this))
    }

    companion object {
        const val ID: String = "TwinCatStRunConfiguration"
        const val DISPLAY_NAME: String = "TwinCAT 3.1 PLC"
        const val DESCRIPTION: String = "Build and deploy a TwinCAT 3.1 Structured Text PLC project"
    }
}

/**
 * Factory creating [TcRunConfiguration] templates backed by [TcRunConfigurationOptions].
 */
class TcRunConfigurationFactory(
    type: ConfigurationType,
) : ConfigurationFactory(type) {

    override fun getId(): String = ID

    override fun getName(): String = TcRunConfigurationType.DISPLAY_NAME

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        TcRunConfiguration(project, this, TcRunConfigurationType.DISPLAY_NAME)

    override fun getOptionsClass(): Class<out BaseState> =
        TcRunConfigurationOptions::class.java

    companion object {
        const val ID: String = TcRunConfigurationType.ID
    }
}

/**
 * Persistent options stored per [TcRunConfiguration] instance.
 */
class TcRunConfigurationOptions : RunConfigurationOptions() {
    var solutionPath: String? by string()
    var plcProjPath: String? by string()
    var configuration: String? by string(DEFAULT_CONFIGURATION)
    var targetPlatform: String? by string(DEFAULT_TARGET_PLATFORM)
    var rebuildBeforeDeploy: Boolean by property(false)
    var deployActionName: String? by string(PlcDeployAction.PLC_DOWNLOAD_START.name)
    var focusAdsLogWindow: Boolean by property(true)

    companion object {
        const val DEFAULT_CONFIGURATION: String = "Debug"
        const val DEFAULT_TARGET_PLATFORM: String = "TwinCAT RT (x64)"
        const val DEPLOY_ACTION_NONE: String = "NONE"
    }
}

/**
 * Immutable execution snapshot passed from [TcRunConfiguration] to [TcRunExecutionPipeline].
 */
data class TcRunExecutionConfig(
    val name: String,
    val projectDir: String,
    val solutionPath: String? = null,
    val plcProjPath: String? = null,
    val configuration: String = TcRunConfigurationOptions.DEFAULT_CONFIGURATION,
    val targetPlatform: String = TcRunConfigurationOptions.DEFAULT_TARGET_PLATFORM,
    val rebuildBeforeDeploy: Boolean = false,
    val deployActionName: String? = PlcDeployAction.PLC_DOWNLOAD_START.name,
    val focusAdsLogWindow: Boolean = true,
) {
    val deployOption: TcRunDeployOption
        get() = TcRunDeployOption.fromStorageValue(deployActionName)

    val deployAction: PlcDeployAction?
        get() = deployOption.deployAction
}

/**
 * Outcome summary returned by [TcRunExecutionPipeline.execute].
 */
data class TcRunExecutionSummary(
    val exitCode: Int,
    val buildOutcome: TcBuildExecutionOutcome,
    val deployResult: PlcDeployResult? = null,
    val adsLogFocused: Boolean = false,
) {
    val isSuccess: Boolean
        get() = exitCode == 0
}

/**
 * Pure, testable execution pipeline for [TcRunConfiguration]:
 * 1. Builds/rebuilds via [TcBuildOrchestrator] (also publishing structured events to Build view).
 * 2. Skips deploy if the build fails or is aborted.
 * 3. Runs the selected [PlcDeployAction] on the active [PlcCompilerBackend] (unless `Build Only`).
 * 4. Optionally activates the `"TwinCAT ADS Log"` tool window when deploy succeeds.
 */
class TcRunExecutionPipeline(
    private val orchestrator: TcBuildOrchestrator,
    private val backendProvider: () -> PlcCompilerBackend,
    private val settingsProvider: () -> TcSettingsState = { TcSettingsState() },
    private val projectInfoProvider: () -> TcPlcProjectInfo? = { null },
    private val focusAdsLogWindow: () -> Unit = {},
) {

    fun execute(
        config: TcRunExecutionConfig,
        cancellationToken: TcBuildCancellationToken = TcBuildCancellationToken(),
        onConsoleOutput: (String, Boolean) -> Unit = { _, _ -> },
    ): TcRunExecutionSummary {
        val settings = runCatching { settingsProvider() }.getOrDefault(TcSettingsState())
        val projectInfo = runCatching { projectInfoProvider() }.getOrNull()

        val rawRequest = PlcBuildRequest(
            projectDir = config.projectDir,
            solutionPath = config.solutionPath,
            plcProjPath = config.plcProjPath,
            rebuild = config.rebuildBeforeDeploy,
            targetPlatform = config.targetPlatform,
            configuration = config.configuration,
        )
        val effectiveRequest = TcBuildOrchestrator.resolveEffectiveRequest(rawRequest, projectInfo, settings)

        val buildActionLabel = if (effectiveRequest.rebuild) "Rebuild" else "Build"
        val buildTitle = if (config.name.isNotBlank()) {
            "${config.name} ($buildActionLabel)"
        } else {
            TcBuildOrchestrator.defaultBuildTitle(effectiveRequest)
        }

        onConsoleOutput(
            "[TwinCAT Run] Starting '${config.name.ifBlank { TcRunConfigurationType.DISPLAY_NAME }}' " +
                "($buildActionLabel, deploy=${config.deployOption.displayName})...",
            false,
        )

        // Step 1: Build / Rebuild
        val buildOutcome = orchestrator.executeBuild(
            request = effectiveRequest,
            title = buildTitle,
            isCancelled = { cancellationToken.isCancelled },
            cancellationToken = cancellationToken,
            onOutputLine = { line -> onConsoleOutput(line, false) },
        )

        if (buildOutcome.isAborted || cancellationToken.isCancelled) {
            onConsoleOutput("[TwinCAT Run] Execution aborted during $buildActionLabel.", true)
            return TcRunExecutionSummary(
                exitCode = EXIT_CODE_ABORTED,
                buildOutcome = buildOutcome,
                deployResult = null,
                adsLogFocused = false,
            )
        }

        if (!buildOutcome.isSuccess) {
            val errorCount = buildOutcome.mappedDiagnostics.count {
                it.diagnostic.severity == DiagnosticSeverity.ERROR
            }
            onConsoleOutput(
                "[TwinCAT Run] $buildActionLabel failed ($errorCount error(s)); skipping deployment.",
                true,
            )
            val exitCode = buildOutcome.buildResult?.exitCode?.takeIf { it != 0 } ?: 1
            return TcRunExecutionSummary(
                exitCode = exitCode,
                buildOutcome = buildOutcome,
                deployResult = null,
                adsLogFocused = false,
            )
        }

        // Step 2: Optional Deploy
        val deployAction = config.deployAction
        if (deployAction == null) {
            onConsoleOutput("[TwinCAT Run] Build-only configuration completed successfully.", false)
            return TcRunExecutionSummary(
                exitCode = 0,
                buildOutcome = buildOutcome,
                deployResult = null,
                adsLogFocused = false,
            )
        }

        if (cancellationToken.isCancelled || Thread.currentThread().isInterrupted) {
            onConsoleOutput("[TwinCAT Run] Execution cancelled before deployment.", true)
            return TcRunExecutionSummary(
                exitCode = EXIT_CODE_ABORTED,
                buildOutcome = buildOutcome,
                deployResult = null,
                adsLogFocused = false,
            )
        }

        val backend = backendProvider()
        cancellationToken.onCancel {
            runCatching { backend.cancelCurrentBuild() }
        }

        onConsoleOutput(
            "[TwinCAT Run] Executing deploy action '${config.deployOption.displayName}' " +
                "(${deployAction.name}) via ${backend.mode.name}...",
            false,
        )

        val deployResult = backend.deploy(effectiveRequest, deployAction) { line ->
            onConsoleOutput(line, false)
        }

        if (cancellationToken.isCancelled) {
            onConsoleOutput("[TwinCAT Run] Deploy action '${deployAction.name}' was cancelled.", true)
            return TcRunExecutionSummary(
                exitCode = EXIT_CODE_ABORTED,
                buildOutcome = buildOutcome,
                deployResult = deployResult,
                adsLogFocused = false,
            )
        }

        if (!deployResult.success) {
            onConsoleOutput(
                "[TwinCAT Run] Deploy failed (${deployAction.name}): ${deployResult.message}",
                true,
            )
            return TcRunExecutionSummary(
                exitCode = 1,
                buildOutcome = buildOutcome,
                deployResult = deployResult,
                adsLogFocused = false,
            )
        }

        onConsoleOutput(
            "[TwinCAT Run] Deploy succeeded (${deployAction.name}): ${deployResult.message}",
            false,
        )

        // Step 3: Optional focus of TwinCAT ADS Log tool window
        var focused = false
        if (config.focusAdsLogWindow) {
            runCatching { focusAdsLogWindow() }
            focused = true
        }

        return TcRunExecutionSummary(
            exitCode = 0,
            buildOutcome = buildOutcome,
            deployResult = deployResult,
            adsLogFocused = focused,
        )
    }

    companion object {
        const val ADS_LOG_TOOL_WINDOW_ID: String = "TwinCAT ADS Log"
        const val EXIT_CODE_ABORTED: Int = 130

        fun forProject(project: Project): TcRunExecutionPipeline = TcRunExecutionPipeline(
            orchestrator = TcBuildOrchestrator.forProject(project),
            backendProvider = { PlcCompilerBackendRegistry.getInstance(project).getActiveBackend() },
            settingsProvider = TcBuildOrchestrator::readAppSettingsOrDefault,
            projectInfoProvider = { TcProjectService.getInstance(project).findPrimaryProject() },
            focusAdsLogWindow = { focusAdsLogToolWindow(project) },
        )

        fun focusAdsLogToolWindow(project: Project) {
            val app = ApplicationManager.getApplication() ?: return
            app.invokeLater {
                if (!project.isDisposed) {
                    ToolWindowManager.getInstance(project)
                        .getToolWindow(ADS_LOG_TOOL_WINDOW_ID)
                        ?.activate(null)
                }
            }
        }
    }
}

/**
 * Lightweight custom [ProcessHandler] streaming [TcRunExecutionPipeline] build and deploy output
 * directly into IntelliJ's Run console and forwarding Stop requests to [TcBuildCancellationToken].
 */
class TcRunProcessHandler(
    private val config: TcRunExecutionConfig,
    private val pipelineFactory: () -> TcRunExecutionPipeline,
) : ProcessHandler() {

    private val started = AtomicBoolean(false)
    private val cancellationToken = TcBuildCancellationToken()

    @Volatile
    var lastSummary: TcRunExecutionSummary? = null
        private set

    override fun startNotify() {
        super.startNotify()
        if (!started.compareAndSet(false, true)) return

        val runner = Runnable {
            var exitCode = 1
            try {
                val pipeline = pipelineFactory()
                val summary = pipeline.execute(
                    config = config,
                    cancellationToken = cancellationToken,
                    onConsoleOutput = { text, isStdErr ->
                        val line = if (text.endsWith("\n")) text else "$text\n"
                        val key = if (isStdErr) ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT
                        notifyTextAvailable(line, key)
                    },
                )
                lastSummary = summary
                exitCode = summary.exitCode
            } catch (ex: Throwable) {
                notifyTextAvailable(
                    "[TwinCAT Run] Unexpected error: ${ex.message ?: ex.javaClass.simpleName}\n",
                    ProcessOutputTypes.STDERR,
                )
                exitCode = 1
            } finally {
                if (!isProcessTerminated) {
                    notifyProcessTerminated(exitCode)
                }
            }
        }

        val app = ApplicationManager.getApplication()
        if (app != null) {
            app.executeOnPooledThread(runner)
        } else {
            val worker = Thread(runner, "twincat-run-pipeline")
            worker.isDaemon = true
            worker.start()
        }
    }

    override fun destroyProcessImpl() {
        cancellationToken.cancel()
        notifyTextAvailable("[TwinCAT Run] Stop requested; cancelling active build/deploy...\n", ProcessOutputTypes.SYSTEM)
    }

    override fun detachProcessImpl() {
        cancellationToken.cancel()
        notifyProcessDetached()
    }

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = null
}

/**
 * [RunProfileState] wiring [TcRunConfiguration] to a [ConsoleView] and [TcRunProcessHandler].
 */
class TcRunProfileState(
    private val environment: ExecutionEnvironment,
    private val config: TcRunExecutionConfig,
    private val pipelineFactory: () -> TcRunExecutionPipeline = {
        TcRunExecutionPipeline.forProject(environment.project)
    },
) : RunProfileState {

    @Throws(ExecutionException::class)
    override fun execute(executor: Executor?, runner: ProgramRunner<*>): ExecutionResult {
        val console = TextConsoleBuilderFactory.getInstance()
            .createBuilder(environment.project)
            .console
        val processHandler = TcRunProcessHandler(
            config = config,
            pipelineFactory = pipelineFactory,
        )
        console.attachToProcess(processHandler)
        return DefaultExecutionResult(console, processHandler)
    }
}

/**
 * IntelliJ Run Configuration for building, rebuilding, and deploying TwinCAT 3.1 PLC projects.
 */
class TcRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String,
) : RunConfigurationBase<TcRunConfigurationOptions>(project, factory, name) {

    public override fun getOptions(): TcRunConfigurationOptions =
        super.getOptions() as TcRunConfigurationOptions

    override fun getDefaultOptionsClass(): Class<out RunConfigurationOptions> =
        TcRunConfigurationOptions::class.java

    var solutionPath: String?
        get() = getOptions().solutionPath
        set(value) {
            getOptions().solutionPath = value?.trim()?.takeIf { it.isNotEmpty() }
        }

    var plcProjPath: String?
        get() = getOptions().plcProjPath
        set(value) {
            getOptions().plcProjPath = value?.trim()?.takeIf { it.isNotEmpty() }
        }

    var configuration: String
        get() = getOptions().configuration?.trim()?.takeIf { it.isNotEmpty() }
            ?: TcRunConfigurationOptions.DEFAULT_CONFIGURATION
        set(value) {
            getOptions().configuration = value.trim()
        }

    var targetPlatform: String
        get() = getOptions().targetPlatform?.trim()?.takeIf { it.isNotEmpty() }
            ?: TcRunConfigurationOptions.DEFAULT_TARGET_PLATFORM
        set(value) {
            getOptions().targetPlatform = value.trim()
        }

    var rebuildBeforeDeploy: Boolean
        get() = getOptions().rebuildBeforeDeploy
        set(value) {
            getOptions().rebuildBeforeDeploy = value
        }

    var deployActionName: String
        get() = getOptions().deployActionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: TcRunConfigurationOptions.DEPLOY_ACTION_NONE
        set(value) {
            getOptions().deployActionName = value.trim()
        }

    var focusAdsLogWindow: Boolean
        get() = getOptions().focusAdsLogWindow
        set(value) {
            getOptions().focusAdsLogWindow = value
        }

    /**
     * Resolves the currently configured [PlcDeployAction], or `null` when set to Build-only (`"NONE"`).
     */
    fun resolveDeployAction(): PlcDeployAction? =
        TcRunDeployOption.resolveDeployAction(getOptions().deployActionName)

    /**
     * Captures an immutable [TcRunExecutionConfig] snapshot for execution.
     */
    fun toExecutionConfig(): TcRunExecutionConfig = TcRunExecutionConfig(
        name = name,
        projectDir = project.basePath.orEmpty(),
        solutionPath = solutionPath,
        plcProjPath = plcProjPath,
        configuration = configuration,
        targetPlatform = targetPlatform,
        rebuildBeforeDeploy = rebuildBeforeDeploy,
        deployActionName = getOptions().deployActionName,
        focusAdsLogWindow = focusAdsLogWindow,
    )

    @Throws(RuntimeConfigurationException::class)
    override fun checkConfiguration() {
        if (getOptions().configuration.isNullOrBlank()) {
            throw RuntimeConfigurationError("Build configuration must not be empty (e.g. Debug or Release).")
        }
        if (getOptions().targetPlatform.isNullOrBlank()) {
            throw RuntimeConfigurationError("Target platform must not be empty (e.g. TwinCAT RT (x64)).")
        }
    }

    override fun getConfigurationEditor(): SettingsEditor<TcRunConfiguration> =
        TcRunConfigurationSettingsEditor(project)

    @Throws(ExecutionException::class)
    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        TcRunProfileState(environment = environment, config = toExecutionConfig())
}

/**
 * Swing [SettingsEditor] for configuring [TcRunConfiguration] parameters.
 */
class TcRunConfigurationSettingsEditor(
    private val project: Project?,
) : SettingsEditor<TcRunConfiguration>() {

    internal val solutionPathField = JBTextField(38).apply {
        emptyText.setText("Auto-discover TwinCAT .sln from project")
    }
    internal val plcProjPathField = JBTextField(38).apply {
        emptyText.setText("Auto-discover .plcproj from project")
    }
    internal val configurationCombo = ComboBox(arrayOf("Debug", "Release")).apply {
        isEditable = true
    }
    internal val targetPlatformCombo = ComboBox(arrayOf("TwinCAT RT (x64)", "TwinCAT RT (x86)")).apply {
        isEditable = true
    }
    internal val rebuildCheckBox = JBCheckBox("Rebuild PLC project before deploy")
    internal val deployActionCombo = ComboBox(TcRunDeployOption.entries.toTypedArray()).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                if (value is TcRunDeployOption) {
                    text = value.displayName
                }
                return this
            }
        }
    }
    internal val focusAdsLogCheckBox = JBCheckBox("Focus TwinCAT ADS Log tool window after deploy")

    override fun createEditor(): JComponent {
        val solutionRow = createFileRow(
            textField = solutionPathField,
            title = "Select TwinCAT Solution (.sln)",
            description = "Optional TwinCAT 3.1 .sln path (auto-discovered when left empty)",
            extension = "sln",
        )
        val plcProjRow = createFileRow(
            textField = plcProjPathField,
            title = "Select TwinCAT PLC Project (.plcproj)",
            description = "Optional .plcproj path (auto-discovered when left empty)",
            extension = "plcproj",
        )

        return FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Solution path (.sln):"), solutionRow, 1, false)
            .addLabeledComponent(JBLabel("PLC project (.plcproj):"), plcProjRow, 1, false)
            .addLabeledComponent(JBLabel("Configuration:"), configurationCombo, 1, false)
            .addLabeledComponent(JBLabel("Target platform:"), targetPlatformCombo, 1, false)
            .addComponent(rebuildCheckBox, 6)
            .addLabeledComponent(JBLabel("Deploy action:"), deployActionCombo, 6, false)
            .addComponent(focusAdsLogCheckBox, 6)
            .addComponentFillVertically(JPanel(), 0)
            .panel
            .apply {
                border = JBUI.Borders.empty(4, 8, 8, 8)
            }
    }

    override fun resetEditorFrom(configuration: TcRunConfiguration) {
        solutionPathField.text = configuration.solutionPath.orEmpty()
        plcProjPathField.text = configuration.plcProjPath.orEmpty()
        writeEditableComboText(configurationCombo, configuration.configuration)
        writeEditableComboText(targetPlatformCombo, configuration.targetPlatform)
        rebuildCheckBox.isSelected = configuration.rebuildBeforeDeploy
        deployActionCombo.selectedItem = TcRunDeployOption.fromStorageValue(configuration.getOptions().deployActionName)
        focusAdsLogCheckBox.isSelected = configuration.focusAdsLogWindow
    }

    override fun applyEditorTo(configuration: TcRunConfiguration) {
        configuration.solutionPath = solutionPathField.text
        configuration.plcProjPath = plcProjPathField.text
        configuration.configuration = readEditableComboText(configurationCombo)
            .ifEmpty { TcRunConfigurationOptions.DEFAULT_CONFIGURATION }
        configuration.targetPlatform = readEditableComboText(targetPlatformCombo)
            .ifEmpty { TcRunConfigurationOptions.DEFAULT_TARGET_PLATFORM }
        configuration.rebuildBeforeDeploy = rebuildCheckBox.isSelected
        val selectedDeploy = (deployActionCombo.selectedItem as? TcRunDeployOption) ?: TcRunDeployOption.NONE
        configuration.deployActionName = selectedDeploy.storageValue
        configuration.focusAdsLogWindow = focusAdsLogCheckBox.isSelected
    }

    private fun createFileRow(
        textField: JTextField,
        title: String,
        description: String,
        extension: String,
    ): JPanel {
        val browseButton = JButton("Browse...")
        browseButton.addActionListener {
            if (ApplicationManager.getApplication() == null) return@addActionListener
            val descriptor = FileChooserDescriptorFactory.singleFile()
                .withTitle(title)
                .withDescription(description)
                .withExtensionFilter(title, extension)
            val initialFile = parsePathOrNull(textField.text)
                ?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
            val selected = FileChooser.chooseFile(descriptor, textField, project, initialFile)
            if (selected != null) {
                textField.text = selected.toNioPath().toString()
            }
        }
        return JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(textField, BorderLayout.CENTER)
            add(browseButton, BorderLayout.EAST)
        }
    }

    companion object {
        private fun readEditableComboText(combo: ComboBox<String>): String {
            val editorText = (combo.editor?.editorComponent as? JTextField)?.text
            return (editorText ?: combo.selectedItem?.toString() ?: "").trim()
        }

        private fun writeEditableComboText(combo: ComboBox<String>, value: String) {
            combo.selectedItem = value
            (combo.editor?.editorComponent as? JTextField)?.text = value
        }

        private fun parsePathOrNull(raw: String?): Path? {
            val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
            if (cleaned.isEmpty()) return null
            return try {
                Path.of(cleaned).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }
        }
    }
}
