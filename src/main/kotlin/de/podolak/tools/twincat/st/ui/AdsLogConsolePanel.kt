package de.podolak.tools.twincat.st.ui

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsLogSeverity
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorEngine
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorService
import de.podolak.tools.twincat.st.ads.AdsRuntimeStatus
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.settings.TcSettingsService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.PatternSyntaxException
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Severity filter choices for the TwinCAT ADS Log console toolbar.
 */
enum class AdsLogSeverityFilter(val displayName: String) {
    ALL("All Severities"),
    HINT("Hint"),
    WARN("Warning"),
    ERROR("Error"),
    LOG("Log");

    fun matches(severity: AdsLogSeverity): Boolean = when (this) {
        ALL -> true
        HINT -> severity == AdsLogSeverity.HINT
        WARN -> severity == AdsLogSeverity.WARN
        ERROR -> severity == AdsLogSeverity.ERROR
        LOG -> severity == AdsLogSeverity.LOG
    }

    override fun toString(): String = displayName
}

/**
 * Immutable filter criteria applied by [AdsLogFilterEngine].
 */
data class AdsLogFilterCriteria(
    val severity: AdsLogSeverityFilter = AdsLogSeverityFilter.ALL,
    val portFilter: Int? = null,
    val searchPattern: String = "",
    val useRegex: Boolean = true,
)

/**
 * Pure, testable filtering and formatting engine for TwinCAT ADS Port-100 logger messages.
 */
object AdsLogFilterEngine {

    private val TIMESTAMP_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val EXPORT_FILENAME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    data class CompiledSearch(
        val regex: Regex?,
        val literalFallback: String?,
        val regexError: String?,
    ) {
        val isEmpty: Boolean
            get() = regex == null && literalFallback == null

        val isValidRegex: Boolean
            get() = regexError == null
    }

    /**
     * Compiles [pattern] into a case-insensitive [Regex] when [useRegex] is `true`.
     * Never throws [PatternSyntaxException]; invalid patterns fall back safely to literal
     * case-insensitive substring matching and expose the syntax error in [CompiledSearch.regexError].
     */
    fun compileSearch(pattern: String, useRegex: Boolean = true): CompiledSearch {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) {
            return CompiledSearch(regex = null, literalFallback = null, regexError = null)
        }
        if (!useRegex) {
            return CompiledSearch(regex = null, literalFallback = trimmed, regexError = null)
        }
        return try {
            CompiledSearch(
                regex = Regex(trimmed, RegexOption.IGNORE_CASE),
                literalFallback = null,
                regexError = null,
            )
        } catch (ex: PatternSyntaxException) {
            CompiledSearch(
                regex = null,
                literalFallback = trimmed,
                regexError = ex.description ?: ex.message ?: "Invalid regular expression",
            )
        }
    }

    /**
     * Validates [pattern] as a regular expression, returning `null` if empty or valid,
     * or an error description string if invalid.
     */
    fun validateRegex(pattern: String): String? = compileSearch(pattern, useRegex = true).regexError

    /**
     * Parses a port filter string (e.g. `"All"`, `""`, `"851"`, `"100"`, `"10000"`, `"851 (PLC)"`).
     * Returns `null` when all ports should be matched.
     */
    fun parsePortFilter(rawText: String?): Int? {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("All", ignoreCase = true)) {
            return null
        }
        trimmed.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        val leadingToken = trimmed.substringBefore(' ').trim()
        return leadingToken.toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * Formats [instant] as `HH:mm:ss.SSS` in [zoneId].
     */
    fun formatTimestamp(instant: Instant, zoneId: ZoneId = ZoneId.systemDefault()): String =
        TIMESTAMP_FORMATTER.withZone(zoneId).format(instant)

    /**
     * Formats an [AdsLogMessage] into a single console line (without trailing newline).
     */
    fun formatLine(
        message: AdsLogMessage,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val timestamp = formatTimestamp(message.timestamp, zoneId)
        val severityLabel = message.severity.name
        val sender = if (message.senderName.isBlank()) {
            "${message.senderPort}"
        } else {
            "${message.senderPort}/${message.senderName}"
        }
        return "[$timestamp] [$severityLabel] [$sender] ${message.message}"
    }

    /**
     * Maps [AdsLogSeverity] to the corresponding IntelliJ [ConsoleViewContentType].
     */
    fun contentTypeFor(severity: AdsLogSeverity): ConsoleViewContentType = when (severity) {
        AdsLogSeverity.ERROR -> ConsoleViewContentType.ERROR_OUTPUT
        AdsLogSeverity.WARN -> ConsoleViewContentType.LOG_WARNING_OUTPUT
        AdsLogSeverity.HINT -> ConsoleViewContentType.NORMAL_OUTPUT
        AdsLogSeverity.LOG -> ConsoleViewContentType.SYSTEM_OUTPUT
        AdsLogSeverity.UNKNOWN -> ConsoleViewContentType.NORMAL_OUTPUT
    }

    /**
     * Evaluates whether [message] matches [criteria].
     */
    fun matches(
        message: AdsLogMessage,
        criteria: AdsLogFilterCriteria,
        compiledSearch: CompiledSearch = compileSearch(criteria.searchPattern, criteria.useRegex),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!criteria.severity.matches(message.severity)) {
            return false
        }
        val targetPort = criteria.portFilter
        if (targetPort != null && message.senderPort != targetPort) {
            return false
        }
        if (compiledSearch.isEmpty) {
            return true
        }
        val formattedLine = formatLine(message, zoneId)
        val regex = compiledSearch.regex
        if (regex != null) {
            return regex.containsMatchIn(formattedLine)
        }
        val literal = compiledSearch.literalFallback ?: return true
        return formattedLine.contains(literal, ignoreCase = true)
    }

    /**
     * Filters [messages] chronologically according to [criteria].
     */
    fun filter(
        messages: List<AdsLogMessage>,
        criteria: AdsLogFilterCriteria,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<AdsLogMessage> {
        if (messages.isEmpty()) return emptyList()
        val compiledSearch = compileSearch(criteria.searchPattern, criteria.useRegex)
        return messages.filter { matches(it, criteria, compiledSearch, zoneId) }
    }

    /**
     * Formats [messages] (optionally filtered by [criteria]) into exportable UTF-8 log text.
     */
    fun formatForExport(
        messages: List<AdsLogMessage>,
        criteria: AdsLogFilterCriteria? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val targetMessages = if (criteria != null) filter(messages, criteria, zoneId) else messages
        if (targetMessages.isEmpty()) return ""
        return buildString(targetMessages.size * 96) {
            for (msg in targetMessages) {
                append(formatLine(msg, zoneId))
                append('\n')
            }
        }
    }

    internal fun defaultExportFileName(now: Instant = Instant.now(), zoneId: ZoneId = ZoneId.systemDefault()): String =
        "twincat-ads-${EXPORT_FILENAME_FORMATTER.withZone(zoneId).format(now)}.log"
}

/**
 * Interactive IntelliJ panel displaying live TwinCAT ADS Port-100 logger output inside a
 * read-only [ConsoleView] with POU source-link navigation, severity/port/regex filtering,
 * pause/resume, clear, export, connect/disconnect, and synthetic demo log injection.
 */
class AdsLogConsolePanel internal constructor(
    private val project: Project,
    parentDisposable: Disposable,
    private val monitorServiceProvider: () -> AdsRuntimeMonitorService,
    private val settingsProvider: () -> TcSettingsState,
    private val consoleViewFactory: (Project) -> ConsoleView,
) : JPanel(BorderLayout()), Disposable {

    constructor(project: Project, parentDisposable: Disposable) : this(
        project = project,
        parentDisposable = parentDisposable,
        monitorServiceProvider = { AdsRuntimeMonitorService.getInstance(project) },
        settingsProvider = ::readAppSettingsOrDefault,
        consoleViewFactory = { proj ->
            TextConsoleBuilderFactory.getInstance().createBuilder(proj).apply {
                setViewer(true)
            }.console.apply {
                addMessageFilter(AdsLogPouLinkFilter(proj))
            }
        },
    )

    private val disposed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)

    @Volatile
    private var pausedMissedCount: Int = 0

    @Volatile
    private var lastDisplayedSnapshot: List<AdsLogMessage> = emptyList()

    val consoleView: ConsoleView = consoleViewFactory(project)

    internal val connectToggleButton = JButton("Connect").apply {
        icon = AllIcons.Actions.Execute
        toolTipText = "Connect or disconnect TwinCAT ADS runtime monitor"
    }
    internal val pauseToggleButton = JToggleButton("Pause").apply {
        icon = AllIcons.Actions.Pause
        toolTipText = "Pause or resume live ADS log streaming (messages remain buffered)"
    }
    internal val clearButton = JButton("Clear").apply {
        icon = AllIcons.Actions.GC
        toolTipText = "Clear buffered ADS logs and console output"
    }
    internal val exportButton = JButton("Export").apply {
        icon = AllIcons.ToolbarDecorator.Export
        toolTipText = "Export ADS log entries to a .log or .txt file"
    }
    internal val demoLogButton = JButton("Simulate Log").apply {
        icon = AllIcons.Actions.Lightning
        toolTipText = "Inject sample ADSLOGSTR Hint/Warning/Error entries for offline testing"
    }

    internal val severityComboBox = ComboBox(AdsLogSeverityFilter.entries.toTypedArray()).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                if (value is AdsLogSeverityFilter) {
                    text = value.displayName
                }
                return this
            }
        }
        toolTipText = "Filter ADS log messages by severity"
    }

    internal val portComboBox = ComboBox(
        arrayOf(
            "All",
            AdsConstants.AMSPORT_PLC_RUNTIME_1.toString(),
            AdsConstants.AMSPORT_LOGGER.toString(),
            AdsConstants.AMSPORT_SYSTEM_SERVICE.toString(),
        ),
    ).apply {
        isEditable = true
        preferredSize = Dimension(96, preferredSize.height)
        toolTipText = "Filter by ADS sender port (e.g. All, 851, 100, 10000, or custom)"
    }

    internal val searchField = JBTextField(22).apply {
        emptyText.setText("Regex search (e.g. FB_Conveyor|fault)")
        toolTipText = "Case-insensitive regular expression filter"
    }

    internal val connectionStatusLabel = JBLabel("", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER)
    internal val regexStatusLabel = JBLabel("", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.NORMAL).apply {
        foreground = JBColor.RED
        isVisible = false
    }

    init {
        Disposer.register(parentDisposable, this)
        Disposer.register(this, consoleView)

        border = JBUI.Borders.empty()
        add(buildToolbarPanel(), BorderLayout.NORTH)
        add(consoleView.component, BorderLayout.CENTER)

        wireControls()
        subscribeToMonitorService()
        syncInitialState()
    }

    val isPaused: Boolean
        get() = paused.get()

    fun currentCriteria(): AdsLogFilterCriteria {
        val selectedSeverity = (severityComboBox.selectedItem as? AdsLogSeverityFilter)
            ?: AdsLogSeverityFilter.ALL
        val portText = (portComboBox.editor?.editorComponent as? JTextField)?.text
            ?: portComboBox.selectedItem?.toString()
        return AdsLogFilterCriteria(
            severity = selectedSeverity,
            portFilter = AdsLogFilterEngine.parsePortFilter(portText),
            searchPattern = searchField.text.orEmpty(),
            useRegex = true,
        )
    }

    fun toggleConnection() {
        val service = monitorServiceProvider()
        if (service.currentStatus().connected) {
            service.disconnect()
        } else {
            service.connect(settingsProvider().toAdsConnectionConfig())
        }
    }

    fun setPaused(shouldPause: Boolean) {
        val changed = paused.getAndSet(shouldPause) != shouldPause
        pauseToggleButton.isSelected = shouldPause
        if (shouldPause) {
            pauseToggleButton.icon = AllIcons.Actions.Resume
            updatePauseButtonLabel()
        } else {
            pausedMissedCount = 0
            pauseToggleButton.icon = AllIcons.Actions.Pause
            pauseToggleButton.text = "Pause"
            if (changed) {
                rerenderFromBuffer()
            }
        }
    }

    fun togglePause() {
        setPaused(!isPaused)
    }

    fun clearLog() {
        pausedMissedCount = 0
        lastDisplayedSnapshot = emptyList()
        monitorServiceProvider().clearLogs()
        consoleView.clear()
        updatePauseButtonLabel()
    }

    /**
     * Injects sample `ADSLOGSTR` Hint/Warning/Error/Log messages into [AdsRuntimeMonitorService]
     * so users can test filtering, severity coloring, and POU links without a live XAR runtime.
     */
    fun injectDemoLogs(): List<AdsLogMessage> {
        val service = monitorServiceProvider()
        return listOf(
            service.emitSyntheticLog(
                severity = AdsLogSeverity.HINT,
                senderName = "PlcTask",
                message = "MAIN: Conveyor state machine initialized (Mode=AUTO)",
                senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            ),
            service.emitSyntheticLog(
                severity = AdsLogSeverity.WARN,
                senderName = "PlcTask",
                message = "FB_Conveyor:42 Motor torque near limit (87.5%)",
                senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            ),
            service.emitSyntheticLog(
                severity = AdsLogSeverity.ERROR,
                senderName = "PlcTask",
                message = "GVL_Plant.bEmergencyStop triggered in FB_Conveyor.Reset:18 (ST_DriveState)",
                senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
            ),
            service.emitSyntheticLog(
                severity = AdsLogSeverity.LOG,
                senderName = "TcSysSrv",
                message = "Port 100 ADS logger stream active on ${service.currentStatus().amsNetId}",
                senderPort = AdsConstants.AMSPORT_LOGGER,
            ),
        )
    }

    /**
     * Exports buffered (and optionally filtered) ADS log entries to [targetPath], returning the
     * number of exported lines.
     */
    fun exportLogs(targetPath: Path, applyFilters: Boolean = true): Int {
        val messages = monitorServiceProvider().getRecentLogs()
        val criteria = if (applyFilters) currentCriteria() else null
        val filtered = if (criteria != null) AdsLogFilterEngine.filter(messages, criteria) else messages
        val content = AdsLogFilterEngine.formatForExport(filtered, criteria = null)
        targetPath.parent?.let { Files.createDirectories(it) }
        Files.writeString(targetPath, content, StandardCharsets.UTF_8)
        return filtered.size
    }

    fun rerenderFromBuffer() {
        if (disposed.get()) return
        val criteria = currentCriteria()
        updateRegexValidationIndicator(criteria.searchPattern)

        val sourceMessages = if (isPaused) {
            lastDisplayedSnapshot
        } else {
            monitorServiceProvider().getRecentLogs().also {
                lastDisplayedSnapshot = it
            }
        }

        val matching = AdsLogFilterEngine.filter(sourceMessages, criteria)
        consoleView.clear()
        for (msg in matching) {
            printMessage(msg)
        }
    }

    internal fun renderedMessagesSnapshot(): List<AdsLogMessage> =
        AdsLogFilterEngine.filter(lastDisplayedSnapshot, currentCriteria())

    override fun dispose() {
        disposed.compareAndSet(false, true)
    }

    private fun buildToolbarPanel(): JPanel {
        val actionsRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            isOpaque = false
            add(connectToggleButton)
            add(pauseToggleButton)
            add(clearButton)
            add(exportButton)
            add(demoLogButton)
            add(JBLabel("  "))
            add(connectionStatusLabel)
        }

        val filtersRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            isOpaque = false
            add(JBLabel("Severity:"))
            add(severityComboBox)
            add(JBLabel("Port:"))
            add(portComboBox)
            add(JBLabel("Search:"))
            add(searchField)
            add(regexStatusLabel)
        }

        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(2, 4),
            )
            add(actionsRow, BorderLayout.NORTH)
            add(filtersRow, BorderLayout.SOUTH)
        }
    }

    private fun wireControls() {
        connectToggleButton.addActionListener { toggleConnection() }
        pauseToggleButton.addActionListener { setPaused(pauseToggleButton.isSelected) }
        clearButton.addActionListener { clearLog() }
        exportButton.addActionListener { promptAndExportLogs() }
        demoLogButton.addActionListener { injectDemoLogs() }

        severityComboBox.addActionListener { rerenderFromBuffer() }
        portComboBox.addActionListener { rerenderFromBuffer() }
        (portComboBox.editor?.editorComponent as? JTextField)?.document?.addDocumentListener(
            simpleDocumentListener { rerenderFromBuffer() },
        )
        searchField.document.addDocumentListener(
            simpleDocumentListener { rerenderFromBuffer() },
        )
    }

    private fun subscribeToMonitorService() {
        val service = monitorServiceProvider()
        service.addLogListener(this) { message ->
            runOnEdt {
                handleIncomingLogOnEdt(message)
            }
        }
        service.addStatusListener(this) { status ->
            runOnEdt {
                updateConnectionStatusUi(status)
            }
        }
    }

    private fun syncInitialState() {
        val service = monitorServiceProvider()
        updateConnectionStatusUi(service.currentStatus())
        rerenderFromBuffer()
    }

    private fun handleIncomingLogOnEdt(message: AdsLogMessage) {
        if (disposed.get()) return
        if (isPaused) {
            pausedMissedCount++
            updatePauseButtonLabel()
            return
        }

        val snapshot = monitorServiceProvider().getRecentLogs()
        lastDisplayedSnapshot = snapshot

        val criteria = currentCriteria()
        if (AdsLogFilterEngine.matches(message, criteria)) {
            printMessage(message)
        }
    }

    private fun printMessage(message: AdsLogMessage) {
        val line = AdsLogFilterEngine.formatLine(message) + "\n"
        val contentType = AdsLogFilterEngine.contentTypeFor(message.severity)
        consoleView.print(line, contentType)
    }

    private fun updateConnectionStatusUi(status: AdsRuntimeStatus) {
        if (disposed.get()) return
        if (status.connected) {
            connectToggleButton.text = "Disconnect"
            connectToggleButton.icon = AllIcons.Actions.Suspend
        } else {
            connectToggleButton.text = "Connect"
            connectToggleButton.icon = AllIcons.Actions.Execute
        }

        val stateSummary = when {
            status.transportName == AdsRuntimeMonitorEngine.TRANSPORT_DISABLED -> "Disabled"
            status.connected -> "PLC:${status.plcState.name} | SYS:${status.systemState.name}"
            else -> AdsState.OFFLINE.name
        }
        val targetInfo = "${status.amsNetId}:${status.plcPort} (${status.transportName})"
        val errorSuffix = status.lastError?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
        connectionStatusLabel.text = "$stateSummary | $targetInfo$errorSuffix"
        connectionStatusLabel.toolTipText = connectionStatusLabel.text
    }

    private fun updatePauseButtonLabel() {
        if (isPaused) {
            pauseToggleButton.text = if (pausedMissedCount > 0) {
                "Resume ($pausedMissedCount new)"
            } else {
                "Resume"
            }
        } else {
            pauseToggleButton.text = "Pause"
        }
    }

    private fun updateRegexValidationIndicator(pattern: String) {
        val error = AdsLogFilterEngine.validateRegex(pattern)
        if (error != null) {
            regexStatusLabel.text = "Invalid regex"
            regexStatusLabel.toolTipText = error
            regexStatusLabel.isVisible = true
            searchField.toolTipText = "Invalid regex: $error (falling back to literal search)"
        } else {
            regexStatusLabel.text = ""
            regexStatusLabel.isVisible = false
            searchField.toolTipText = "Case-insensitive regular expression filter"
        }
    }

    private fun promptAndExportLogs() {
        val descriptor = FileSaverDescriptor(
            "Export TwinCAT ADS Log",
            "Save ADS log entries to a .log or .txt file",
            "log",
            "txt",
        )
        val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, this)
        val wrapper = dialog.save(AdsLogFilterEngine.defaultExportFileName()) ?: return
        val targetPath = wrapper.file.toPath()
        try {
            val exportedCount = exportLogs(targetPath, applyFilters = true)
            LOG.info("Exported $exportedCount TwinCAT ADS log line(s) to $targetPath")
        } catch (ex: Throwable) {
            LOG.warn("Failed to export TwinCAT ADS log to $targetPath", ex)
            Messages.showErrorDialog(
                project,
                "Failed to export ADS log to '${targetPath}': ${ex.message ?: ex::class.simpleName}",
                "Export TwinCAT ADS Log",
            )
        }
    }

    private fun runOnEdt(action: () -> Unit) {
        if (disposed.get()) return
        val app = ApplicationManager.getApplication()
        if (app != null) {
            if (app.isDispatchThread) {
                action()
            } else {
                app.invokeLater({
                    if (!disposed.get() && !project.isDisposed) {
                        action()
                    }
                }, ModalityState.any())
            }
        } else if (SwingUtilities.isEventDispatchThread()) {
            action()
        } else {
            SwingUtilities.invokeLater {
                if (!disposed.get()) {
                    action()
                }
            }
        }
    }

    companion object {
        private val LOG: Logger = Logger.getInstance(AdsLogConsolePanel::class.java)

        internal fun readAppSettingsOrDefault(): TcSettingsState {
            val app = ApplicationManager.getApplication() ?: return TcSettingsState()
            return try {
                app.getService(TcSettingsService::class.java)?.currentState ?: TcSettingsState()
            } catch (_: Throwable) {
                TcSettingsState()
            }
        }

        private fun simpleDocumentListener(onChange: () -> Unit): DocumentListener =
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent?) = onChange()
                override fun removeUpdate(e: DocumentEvent?) = onChange()
                override fun changedUpdate(e: DocumentEvent?) = onChange()
            }
    }
}
