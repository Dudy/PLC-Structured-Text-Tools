package de.podolak.tools.twincat.st.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.xmlb.XmlSerializerUtil
import de.podolak.tools.twincat.st.ads.AdsTransportMode
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.text.ParseException
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.text.DefaultFormatter

/**
 * IntelliJ Settings UI registered under *Tools → TwinCAT 3.1 Structured Text*.
 *
 * Uses classic Swing + [FormBuilder] components for maximum stability across IntelliJ 2026.3+
 * and binds all properties cleanly against [TcSettingsService.getInstance]`.state`.
 */
class TcSettingsConfigurable internal constructor(
    private val settingsProvider: () -> TcSettingsState,
    private val toolchainDetector: ToolchainAutoDetector,
) : SearchableConfigurable {

    @Suppress("unused")
    constructor() : this(
        settingsProvider = { TcSettingsService.getInstance().state },
        toolchainDetector = ToolchainAutoDetector(),
    )

    private var ui: SettingsUi? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun getPreferredFocusedComponent(): JComponent? = ui?.compilerBackendModeCombo

    override fun createComponent(): JComponent {
        val createdUi = SettingsUi()
        createdUi.autoDetectButton.addActionListener { triggerAutoDetect(createdUi) }
        ui = createdUi
        reset()
        return createdUi.rootPanel
    }

    override fun isModified(): Boolean {
        val currentUi = ui ?: return false
        return captureStateFromUi(currentUi) != settingsProvider()
    }

    @Throws(ConfigurationException::class)
    override fun apply() {
        val currentUi = ui ?: return
        val captured = captureStateFromUi(currentUi)
        validate(captured)
        XmlSerializerUtil.copyBean(captured, settingsProvider())
    }

    override fun reset() {
        val currentUi = ui ?: return
        applyStateToUi(currentUi, settingsProvider())
        currentUi.detectionStatusLabel.text = ""
    }

    override fun disposeUIResources() {
        ui = null
    }

    internal fun triggerAutoDetectSync(): DetectedToolchain {
        val detected = toolchainDetector.detect()
        ui?.let { applyDetectedToolchain(it, detected) }
        return detected
    }

    private fun triggerAutoDetect(targetUi: SettingsUi) {
        val app = ApplicationManager.getApplication()
        if (app == null || app.isUnitTestMode) {
            applyDetectedToolchain(targetUi, toolchainDetector.detect())
            return
        }

        targetUi.autoDetectButton.isEnabled = false
        targetUi.detectionStatusLabel.text = "Detecting TwinCAT 3.1 (4026 / 4024) toolchain..."
        val modality = ModalityState.stateForComponent(targetUi.rootPanel)
        app.executeOnPooledThread {
            val detected = toolchainDetector.detect()
            app.invokeLater({
                if (ui !== targetUi) return@invokeLater
                targetUi.autoDetectButton.isEnabled = true
                applyDetectedToolchain(targetUi, detected)
            }, modality)
        }
    }

    private fun applyDetectedToolchain(targetUi: SettingsUi, detected: DetectedToolchain) {
        detected.preferredDteProgId?.let { writeEditableComboText(targetUi.xaeDteProgIdCombo, it) }
        detected.preferredTcXaeShellPath?.let { targetUi.tcXaeShellPathField.text = it }
        (detected.preferredVisualStudioDevenvPath ?: detected.preferredDevenvPath)?.let {
            targetUi.devenvPathField.text = it
        }
        detected.preferredTcAdsDllPath?.let { targetUi.tcAdsDllPathField.text = it }

        targetUi.detectionStatusLabel.text = formatDetectionSummary(detected)
    }

    private fun captureStateFromUi(currentUi: SettingsUi): TcSettingsState = TcSettingsState(
        compilerBackendMode = (currentUi.compilerBackendModeCombo.selectedItem as? CompilerBackendMode)
            ?: CompilerBackendMode.XAE_ROT_ATTACH,
        preferRunningXaeRot = currentUi.preferRunningXaeRotCheckBox.isSelected,
        keepHeadlessXaeWarm = currentUi.keepHeadlessXaeWarmCheckBox.isSelected,
        xaeDteProgId = readEditableComboText(currentUi.xaeDteProgIdCombo),
        tcXaeShellPath = currentUi.tcXaeShellPathField.text.trim(),
        devenvPath = currentUi.devenvPathField.text.trim(),
        powerShellPath = currentUi.powerShellPathField.text.trim(),
        defaultSolutionPath = currentUi.defaultSolutionPathField.text.trim(),
        defaultPlcProjPath = currentUi.defaultPlcProjPathField.text.trim(),
        buildConfiguration = readEditableComboText(currentUi.buildConfigurationCombo),
        buildTargetPlatform = readEditableComboText(currentUi.buildTargetPlatformCombo),
        buildTimeoutSeconds = readSpinnerInt(currentUi.buildTimeoutSpinner),
        reloadProjectBeforeBuild = currentUi.reloadProjectBeforeBuildCheckBox.isSelected,
        autoFocusAdsLogOnDeploy = currentUi.autoFocusAdsLogOnDeployCheckBox.isSelected,
        adsTransportMode = (currentUi.adsTransportModeCombo.selectedItem as? AdsTransportMode)
            ?: AdsTransportMode.AUTO,
        adsAmsNetId = currentUi.adsAmsNetIdField.text.trim(),
        adsHost = currentUi.adsHostField.text.trim(),
        adsTcpPort = readSpinnerInt(currentUi.adsTcpPortSpinner),
        adsPlcPort = readSpinnerInt(currentUi.adsPlcPortSpinner),
        adsLoggerPort = readSpinnerInt(currentUi.adsLoggerPortSpinner),
        tcAdsDllPath = currentUi.tcAdsDllPathField.text.trim(),
        adsAutoConnectOnStartup = currentUi.adsAutoConnectOnStartupCheckBox.isSelected,
        adsAutoReconnect = currentUi.adsAutoReconnectCheckBox.isSelected,
        adsPollIntervalMs = readSpinnerInt(currentUi.adsPollIntervalMsSpinner),
        adsLogMaxLines = readSpinnerInt(currentUi.adsLogMaxLinesSpinner),
        openXmlAsStTextByDefault = currentUi.openXmlAsStTextByDefaultCheckBox.isSelected,
        showRawXmlEditorTab = currentUi.showRawXmlEditorTabCheckBox.isSelected,
        flushStToXmlOnSave = currentUi.flushStToXmlOnSaveCheckBox.isSelected,
        flushStToXmlBeforeBuild = currentUi.flushStToXmlBeforeBuildCheckBox.isSelected,
        autoReloadOnExternalXmlChange = currentUi.autoReloadOnExternalXmlChangeCheckBox.isSelected,
        enforceVarBlockTopConvention = currentUi.enforceVarBlockTopConventionCheckBox.isSelected,
        defaultProductVersion = currentUi.defaultProductVersionField.text.trim(),
    )

    private fun applyStateToUi(currentUi: SettingsUi, state: TcSettingsState) {
        currentUi.compilerBackendModeCombo.selectedItem = state.compilerBackendMode
        currentUi.preferRunningXaeRotCheckBox.isSelected = state.preferRunningXaeRot
        currentUi.keepHeadlessXaeWarmCheckBox.isSelected = state.keepHeadlessXaeWarm
        writeEditableComboText(currentUi.xaeDteProgIdCombo, state.xaeDteProgId)
        currentUi.tcXaeShellPathField.text = state.tcXaeShellPath
        currentUi.devenvPathField.text = state.devenvPath
        currentUi.powerShellPathField.text = state.powerShellPath
        currentUi.defaultSolutionPathField.text = state.defaultSolutionPath
        currentUi.defaultPlcProjPathField.text = state.defaultPlcProjPath
        writeEditableComboText(currentUi.buildConfigurationCombo, state.buildConfiguration)
        writeEditableComboText(currentUi.buildTargetPlatformCombo, state.buildTargetPlatform)
        writeSpinnerInt(currentUi.buildTimeoutSpinner, state.buildTimeoutSeconds)
        currentUi.reloadProjectBeforeBuildCheckBox.isSelected = state.reloadProjectBeforeBuild
        currentUi.autoFocusAdsLogOnDeployCheckBox.isSelected = state.autoFocusAdsLogOnDeploy

        currentUi.adsTransportModeCombo.selectedItem = state.adsTransportMode
        currentUi.adsAmsNetIdField.text = state.adsAmsNetId
        currentUi.adsHostField.text = state.adsHost
        writeSpinnerInt(currentUi.adsTcpPortSpinner, state.adsTcpPort)
        writeSpinnerInt(currentUi.adsPlcPortSpinner, state.adsPlcPort)
        writeSpinnerInt(currentUi.adsLoggerPortSpinner, state.adsLoggerPort)
        currentUi.tcAdsDllPathField.text = state.tcAdsDllPath
        currentUi.adsAutoConnectOnStartupCheckBox.isSelected = state.adsAutoConnectOnStartup
        currentUi.adsAutoReconnectCheckBox.isSelected = state.adsAutoReconnect
        writeSpinnerInt(currentUi.adsPollIntervalMsSpinner, state.adsPollIntervalMs)
        writeSpinnerInt(currentUi.adsLogMaxLinesSpinner, state.adsLogMaxLines)

        currentUi.openXmlAsStTextByDefaultCheckBox.isSelected = state.openXmlAsStTextByDefault
        currentUi.showRawXmlEditorTabCheckBox.isSelected = state.showRawXmlEditorTab
        currentUi.flushStToXmlOnSaveCheckBox.isSelected = state.flushStToXmlOnSave
        currentUi.flushStToXmlBeforeBuildCheckBox.isSelected = state.flushStToXmlBeforeBuild
        currentUi.autoReloadOnExternalXmlChangeCheckBox.isSelected = state.autoReloadOnExternalXmlChange
        currentUi.enforceVarBlockTopConventionCheckBox.isSelected = state.enforceVarBlockTopConvention
        currentUi.defaultProductVersionField.text = state.defaultProductVersion
    }

    @Throws(ConfigurationException::class)
    private fun validate(state: TcSettingsState) {
        if ((state.compilerBackendMode == CompilerBackendMode.XAE_ROT_ATTACH ||
                state.compilerBackendMode == CompilerBackendMode.XAE_HEADLESS) &&
            state.xaeDteProgId.isBlank()
        ) {
            throw ConfigurationException("XAE DTE ProgID must not be empty for XAE DTE backend modes.")
        }

        if (state.buildConfiguration.isBlank()) {
            throw ConfigurationException("Build Configuration must not be empty (e.g., Debug or Release).")
        }

        if (state.buildTargetPlatform.isBlank()) {
            throw ConfigurationException("Target Platform must not be empty (e.g., TwinCAT RT (x64)).")
        }

        if (state.adsTransportMode != AdsTransportMode.DISABLED && !isValidAmsNetId(state.adsAmsNetId)) {
            throw ConfigurationException(
                "Invalid AMS NetID '${state.adsAmsNetId}'. Expected 6 dot-separated octets (0..255), e.g. 127.0.0.1.1.1.",
            )
        }

        if (state.adsTransportMode == AdsTransportMode.AMS_TCP && state.adsHost.isBlank()) {
            throw ConfigurationException("ADS Host must not be empty when AMS/TCP transport mode is selected.")
        }
    }

    private inner class SettingsUi {
        // --- Group 1: TwinCAT 3.1.4026 Build / XAE Bridge ---
        val compilerBackendModeCombo = JComboBox(CompilerBackendMode.entries.toTypedArray()).apply {
            renderer = createEnumRenderer(CompilerBackendMode::class.java) { mode ->
                when (mode) {
                    CompilerBackendMode.XAE_ROT_ATTACH -> "XAE ROT Attach (Running TwinCAT XAE)"
                    CompilerBackendMode.XAE_HEADLESS -> "XAE Headless DTE (Background Shell)"
                    CompilerBackendMode.DEVENV_CLI -> "devenv.exe / TcXaeShell.exe CLI"
                    CompilerBackendMode.MOCK -> "Mock Backend (Offline / Testing)"
                }
            }
        }
        val xaeDteProgIdCombo = JComboBox(ToolchainAutoDetector.PREFERRED_DTE_PROG_IDS.toTypedArray()).apply {
            isEditable = true
        }
        val tcXaeShellPathField = JTextField(38)
        val devenvPathField = JTextField(38)
        val powerShellPathField = JTextField(38)
        val defaultSolutionPathField = JTextField(38)
        val defaultPlcProjPathField = JTextField(38)
        val buildConfigurationCombo = JComboBox(arrayOf("Debug", "Release")).apply {
            isEditable = true
        }
        val buildTargetPlatformCombo = JComboBox(arrayOf("TwinCAT RT (x64)", "TwinCAT RT (x86)")).apply {
            isEditable = true
        }
        val buildTimeoutSpinner = createIntSpinner(initial = 300, min = 10, max = 3600, step = 10)
        val preferRunningXaeRotCheckBox = JCheckBox("Prefer attaching to running TwinCAT XAE via Windows ROT")
        val keepHeadlessXaeWarmCheckBox = JCheckBox("Keep headless TwinCAT XAE DTE bridge warm across builds")
        val reloadProjectBeforeBuildCheckBox =
            JCheckBox("Auto-reload XAE project before build (picks up newly added files)")
        val autoFocusAdsLogOnDeployCheckBox = JCheckBox("Auto-focus ADSLOG tool window on deploy")
        val autoDetectButton = JButton("Auto-Detect 4026 Toolchain")
        val detectionStatusLabel = JBLabel("", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)

        // --- Group 2: Local TwinCAT XAR Runtime & ADSLOG ---
        val adsTransportModeCombo = JComboBox(AdsTransportMode.entries.toTypedArray()).apply {
            renderer = createEnumRenderer(AdsTransportMode::class.java) { mode ->
                when (mode) {
                    AdsTransportMode.AUTO -> "Auto (TcAdsDll.dll JNA, fallback AMS/TCP)"
                    AdsTransportMode.TC_ADS_DLL_JNA -> "Native TcAdsDll.dll (JNA)"
                    AdsTransportMode.AMS_TCP -> "AMS/TCP Socket (Port 48898)"
                    AdsTransportMode.DISABLED -> "Disabled"
                }
            }
        }
        val tcAdsDllPathField = JTextField(38)
        val adsAmsNetIdField = JTextField(20)
        val adsHostField = JTextField(20)
        val adsTcpPortSpinner = createIntSpinner(initial = 48898, min = 1, max = 65535, step = 1)
        val adsPlcPortSpinner = createIntSpinner(initial = 851, min = 1, max = 65535, step = 1)
        val adsLoggerPortSpinner = createIntSpinner(initial = 100, min = 1, max = 65535, step = 1)
        val adsPollIntervalMsSpinner = createIntSpinner(initial = 2000, min = 250, max = 60_000, step = 250)
        val adsLogMaxLinesSpinner = createIntSpinner(initial = 10_000, min = 100, max = 500_000, step = 1_000)
        val adsAutoConnectOnStartupCheckBox =
            JCheckBox("Auto-connect to local TwinCAT XAR runtime on project open")
        val adsAutoReconnectCheckBox =
            JCheckBox("Automatically reconnect ADS transport when connection drops")

        // --- Group 3: Structured Text Editor ---
        val openXmlAsStTextByDefaultCheckBox =
            JCheckBox("Open TwinCAT XML files (.TcPOU/.TcDUT/.TcGVL) as Structured Text by default")
        val showRawXmlEditorTabCheckBox = JCheckBox("Show Raw XML editor tab alongside Structured Text editor")
        val flushStToXmlOnSaveCheckBox = JCheckBox("Flush Structured Text projection to TwinCAT XML on Save")
        val flushStToXmlBeforeBuildCheckBox =
            JCheckBox("Flush Structured Text projection to TwinCAT XML before Build")
        val autoReloadOnExternalXmlChangeCheckBox =
            JCheckBox("Auto-reload editor when TwinCAT XML changes externally")
        val enforceVarBlockTopConventionCheckBox =
            JCheckBox("Enforce VAR declaration block at top convention")
        val defaultProductVersionField = JTextField(16)

        val rootPanel: JPanel

        init {
            val autoDetectRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                isOpaque = false
                add(autoDetectButton)
                add(detectionStatusLabel)
            }

            val codeStyleNote = JBLabel(
                "Indentation (Spaces / Tab Size) is configured under Settings | Editor | Code Style | Structured Text.",
                UIUtil.ComponentStyle.SMALL,
                UIUtil.FontColor.BRIGHTER,
            )

            rootPanel = FormBuilder.createFormBuilder()
                // Section 1: Build / XAE Bridge
                .addComponent(TitledSeparator("TwinCAT 3.1.4026 Build / XAE Bridge"))
                .addLabeledComponent(JLabel("Backend mode:"), compilerBackendModeCombo, 1, false)
                .addLabeledComponent(JLabel("XAE DTE ProgID:"), xaeDteProgIdCombo, 1, false)
                .addLabeledComponent(
                    JLabel("TcXaeShell.exe path:"),
                    createFileRow(
                        tcXaeShellPathField,
                        title = "Select TcXaeShell.exe",
                        description = "Path to Beckhoff TcXaeShell.exe (TwinCAT 3.1.4026 / 4024)",
                        extension = "exe",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(
                    JLabel("devenv.exe path:"),
                    createFileRow(
                        devenvPathField,
                        title = "Select devenv.exe",
                        description = "Path to Visual Studio devenv.exe or TcXaeShell.exe",
                        extension = "exe",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(
                    JLabel("PowerShell executable:"),
                    createFileRow(
                        powerShellPathField,
                        title = "Select PowerShell Executable",
                        description = "Path to powershell.exe or pwsh.exe for XAE COM automation bridge",
                        extension = "exe",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(
                    JLabel("Default solution (.sln):"),
                    createFileRow(
                        defaultSolutionPathField,
                        title = "Select TwinCAT Solution",
                        description = "Optional default TwinCAT .sln path (auto-discovered when empty)",
                        extension = "sln",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(
                    JLabel("Default PLC project (.plcproj):"),
                    createFileRow(
                        defaultPlcProjPathField,
                        title = "Select TwinCAT PLC Project",
                        description = "Optional default .plcproj path (auto-discovered when empty)",
                        extension = "plcproj",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(JLabel("Build configuration:"), buildConfigurationCombo, 1, false)
                .addLabeledComponent(JLabel("Target platform:"), buildTargetPlatformCombo, 1, false)
                .addLabeledComponent(JLabel("Build timeout (seconds):"), buildTimeoutSpinner, 1, false)
                .addComponent(preferRunningXaeRotCheckBox)
                .addComponent(keepHeadlessXaeWarmCheckBox)
                .addComponent(reloadProjectBeforeBuildCheckBox)
                .addComponent(autoFocusAdsLogOnDeployCheckBox)
                .addComponent(autoDetectRow, 4)
                .addVerticalGap(8)
                // Section 2: Local XAR Runtime & ADSLOG
                .addComponent(TitledSeparator("Local TwinCAT XAR Runtime & ADSLOG"))
                .addLabeledComponent(JLabel("ADS transport mode:"), adsTransportModeCombo, 1, false)
                .addLabeledComponent(
                    JLabel("TcAdsDll.dll path (x64):"),
                    createFileRow(
                        tcAdsDllPathField,
                        title = "Select TcAdsDll.dll",
                        description = "Optional explicit path to 64-bit Beckhoff TcAdsDll.dll",
                        extension = "dll",
                    ),
                    1,
                    false,
                )
                .addLabeledComponent(JLabel("AMS NetID:"), adsAmsNetIdField, 1, false)
                .addLabeledComponent(JLabel("ADS host:"), adsHostField, 1, false)
                .addLabeledComponent(JLabel("AMS/TCP port:"), adsTcpPortSpinner, 1, false)
                .addLabeledComponent(JLabel("PLC runtime port:"), adsPlcPortSpinner, 1, false)
                .addLabeledComponent(JLabel("ADS logger port:"), adsLoggerPortSpinner, 1, false)
                .addLabeledComponent(JLabel("Status poll interval (ms):"), adsPollIntervalMsSpinner, 1, false)
                .addLabeledComponent(JLabel("ADSLOG max buffered lines:"), adsLogMaxLinesSpinner, 1, false)
                .addComponent(adsAutoConnectOnStartupCheckBox)
                .addComponent(adsAutoReconnectCheckBox)
                .addVerticalGap(8)
                // Section 3: Structured Text Editor
                .addComponent(TitledSeparator("Structured Text Editor"))
                .addComponent(openXmlAsStTextByDefaultCheckBox)
                .addComponent(showRawXmlEditorTabCheckBox)
                .addComponent(flushStToXmlOnSaveCheckBox)
                .addComponent(flushStToXmlBeforeBuildCheckBox)
                .addComponent(autoReloadOnExternalXmlChangeCheckBox)
                .addComponent(enforceVarBlockTopConventionCheckBox)
                .addLabeledComponent(JLabel("Default TwinCAT ProductVersion:"), defaultProductVersionField, 1, false)
                .addComponent(codeStyleNote, 4)
                .addComponentFillVertically(JPanel(), 0)
                .panel
                .apply {
                    border = JBUI.Borders.empty(4, 8, 8, 8)
                }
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
                val initialFile = ToolchainAutoDetector.parsePathOrNull(textField.text)
                    ?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
                val selected = FileChooser.chooseFile(descriptor, textField, null, initialFile)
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
    }

    companion object {
        const val CONFIGURABLE_ID: String = "de.twincat.st.settings"
        const val DISPLAY_NAME: String = "TwinCAT 3.1 Structured Text"

        internal fun isValidAmsNetId(value: String): Boolean {
            val trimmed = value.trim()
            val parts = trimmed.split('.')
            if (parts.size != 6) return false
            return parts.all { part ->
                val octet = part.toIntOrNull()
                octet != null && octet in 0..255
            }
        }

        internal fun formatDetectionSummary(detected: DetectedToolchain): String {
            if (!detected.hasDetectedAny) {
                return "No TwinCAT 3.1 (4026 / 4024) installation detected in standard paths."
            }
            val foundParts = buildList {
                detected.preferredDteProgId?.let { add("DTE: $it") }
                if (detected.devenvPaths.isNotEmpty()) add("IDE: ${detected.devenvPaths.size} found")
                if (detected.tcAdsDllPaths.isNotEmpty()) add("TcAdsDll: ${detected.tcAdsDllPaths.size} found")
                detected.twinCatInstallRoot?.let { add("Root: $it") }
            }
            return "Detected — ${foundParts.joinToString(" | ")}"
        }

        private fun createIntSpinner(initial: Int, min: Int, max: Int, step: Int): JSpinner {
            val spinner = JSpinner(SpinnerNumberModel(initial, min, max, step))
            val editor = spinner.editor as? JSpinner.NumberEditor
            val formatter = editor?.textField?.formatter as? DefaultFormatter
            formatter?.commitsOnValidEdit = true
            return spinner
        }

        private fun readSpinnerInt(spinner: JSpinner): Int {
            try {
                spinner.commitEdit()
            } catch (_: ParseException) {
                // Keep last valid committed model value.
            }
            return (spinner.value as Number).toInt()
        }

        private fun writeSpinnerInt(spinner: JSpinner, value: Int) {
            val model = spinner.model as? SpinnerNumberModel
            val min = (model?.minimum as? Number)?.toInt() ?: Int.MIN_VALUE
            val max = (model?.maximum as? Number)?.toInt() ?: Int.MAX_VALUE
            spinner.value = value.coerceIn(min, max)
        }

        private fun readEditableComboText(combo: JComboBox<String>): String {
            val editorText = (combo.editor?.editorComponent as? JTextField)?.text
            return (editorText ?: combo.selectedItem?.toString() ?: "").trim()
        }

        private fun writeEditableComboText(combo: JComboBox<String>, value: String) {
            combo.selectedItem = value
            (combo.editor?.editorComponent as? JTextField)?.text = value
        }

        private fun <T : Enum<T>> createEnumRenderer(
            enumClass: Class<T>,
            labelProvider: (T) -> String,
        ): DefaultListCellRenderer =
            object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                    if (enumClass.isInstance(value)) {
                        text = labelProvider(enumClass.cast(value))
                    }
                    return this
                }
            }
    }
}
