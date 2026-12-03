package de.podolak.tools.twincat.st.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import de.podolak.tools.twincat.st.ads.AdsLogSeverity
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorEngine
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorService
import de.podolak.tools.twincat.st.ads.AdsRuntimeStatus
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.build.TcBuildOrchestrator
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackendRegistry
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsConfigurable
import java.awt.Component
import java.awt.Point
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon

/**
 * [StatusBarWidgetFactory] registering the TwinCAT runtime status widget on the IntelliJ status bar.
 */
class TcRuntimeStatusWidgetFactory : StatusBarWidgetFactory, DumbAware {

    override fun getId(): String = TcRuntimeStatusWidget.WIDGET_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun isAvailable(project: Project): Boolean = true

    override fun isEnabledByDefault(): Boolean = true

    override fun createWidget(project: Project): StatusBarWidget = TcRuntimeStatusWidget(project)

    override fun disposeWidget(widget: StatusBarWidget) {
        Disposer.dispose(widget)
    }

    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true

    companion object {
        const val DISPLAY_NAME: String = "TwinCAT Runtime Status"
    }
}

/**
 * Status bar widget displaying live TwinCAT PLC/XAR state (e.g. `TwinCAT: RUN (851)`,
 * `TwinCAT: CONFIG`, `TwinCAT: STOP`, `TwinCAT: OFFLINE`, `TwinCAT: CONNECTING...`) and
 * offering a quick-action popup menu on click.
 */
class TcRuntimeStatusWidget internal constructor(
    private val project: Project,
    private val monitorServiceProvider: () -> AdsRuntimeMonitorService,
    private val focusLogWindowAction: (Project) -> Unit,
    private val restartTwinCatAction: (Project) -> Unit,
    private val openSettingsAction: (Project) -> Unit,
) : StatusBarWidget, StatusBarWidget.TextPresentation {

    constructor(project: Project) : this(
        project = project,
        monitorServiceProvider = { AdsRuntimeMonitorService.getInstance(project) },
        focusLogWindowAction = { proj -> AdsLogToolWindowFactory.focusToolWindow(proj) },
        restartTwinCatAction = ::restartTwinCatXarInBackground,
        openSettingsAction = { proj ->
            ShowSettingsUtil.getInstance().showSettingsDialog(proj, TcSettingsConfigurable::class.java)
        },
    )

    internal enum class PopupAction(val label: String, val icon: Icon?) {
        OPEN_ADS_LOG("Open \"TwinCAT ADS Log\" Tool Window", TcIcons.TC_ADS_LOG),
        RECONNECT_ADS("Reconnect ADS Monitor", AllIcons.Actions.Refresh),
        DISCONNECT_ADS("Disconnect ADS Monitor", AllIcons.Actions.Suspend),
        RESTART_TWINCAT("Restart TwinCAT XAR", AllIcons.Actions.Restart),
        OPEN_SETTINGS("TwinCAT 3.1 ST Settings...", AllIcons.General.Settings),
    }

    private val disposed = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)

    @Volatile
    private var statusBar: StatusBar? = null

    override fun ID(): String = WIDGET_ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        if (disposed.get()) return

        runCatching {
            monitorServiceProvider().addStatusListener(this) { _ ->
                reconnecting.set(false)
                updateWidgetOnEdt()
            }
        }
        updateWidgetOnEdt()
    }

    override fun dispose() {
        disposed.compareAndSet(false, true)
        statusBar = null
    }

    override fun getText(): String {
        val status = currentStatusOrOffline()
        return formatStatusText(status, isReconnecting = reconnecting.get())
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getTooltipText(): String {
        val status = currentStatusOrOffline()
        return formatTooltipText(status, isReconnecting = reconnecting.get())
    }

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { event ->
        if (disposed.get() || project.isDisposed) return@Consumer
        val popup = createActionsPopup()
        val component = event.component
        if (component != null && component.isShowing) {
            val preferred = runCatching { popup.content.preferredSize }.getOrNull()
            val yOffset = -(preferred?.height ?: 140) - 4
            popup.show(RelativePoint(component, Point(0, yOffset)))
        } else {
            popup.showInFocusCenter()
        }
    }

    internal fun triggerPopupAction(action: PopupAction) {
        if (disposed.get() || project.isDisposed) return
        when (action) {
            PopupAction.OPEN_ADS_LOG -> focusLogWindowAction(project)
            PopupAction.RECONNECT_ADS -> {
                reconnecting.set(true)
                updateWidgetOnEdt()
                runCatching { monitorServiceProvider().reconnectNow() }
            }
            PopupAction.DISCONNECT_ADS -> {
                reconnecting.set(false)
                runCatching { monitorServiceProvider().disconnect() }
                updateWidgetOnEdt()
            }
            PopupAction.RESTART_TWINCAT -> restartTwinCatAction(project)
            PopupAction.OPEN_SETTINGS -> openSettingsAction(project)
        }
    }

    internal fun availablePopupActions(status: AdsRuntimeStatus = currentStatusOrOffline()): List<PopupAction> =
        if (status.connected) {
            listOf(
                PopupAction.OPEN_ADS_LOG,
                PopupAction.RECONNECT_ADS,
                PopupAction.DISCONNECT_ADS,
                PopupAction.RESTART_TWINCAT,
                PopupAction.OPEN_SETTINGS,
            )
        } else {
            listOf(
                PopupAction.OPEN_ADS_LOG,
                PopupAction.RECONNECT_ADS,
                PopupAction.RESTART_TWINCAT,
                PopupAction.OPEN_SETTINGS,
            )
        }

    private fun createActionsPopup(): ListPopup {
        val actions = availablePopupActions()
        val step = object : BaseListPopupStep<PopupAction>("TwinCAT Runtime", actions) {
            override fun getTextFor(value: PopupAction): String = value.label

            override fun getIconFor(value: PopupAction): Icon? = value.icon

            override fun onChosen(selectedValue: PopupAction, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    triggerPopupAction(selectedValue)
                }
            }
        }
        return JBPopupFactory.getInstance().createListPopup(step)
    }

    private fun currentStatusOrOffline(): AdsRuntimeStatus =
        runCatching { monitorServiceProvider().currentStatus() }.getOrElse { DEFAULT_OFFLINE_STATUS }

    private fun updateWidgetOnEdt() {
        val bar = statusBar ?: return
        if (disposed.get() || project.isDisposed) return
        val app = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) {
            bar.updateWidget(ID())
        } else {
            app.invokeLater({
                if (!disposed.get() && !project.isDisposed) {
                    bar.updateWidget(ID())
                }
            }, ModalityState.any())
        }
    }

    companion object {
        const val WIDGET_ID: String = "TwinCatRuntimeStatusWidget"

        private val LOG: Logger = Logger.getInstance(TcRuntimeStatusWidget::class.java)

        private val DEFAULT_OFFLINE_STATUS = AdsRuntimeStatus(
            connected = false,
            transportName = AdsRuntimeMonitorEngine.TRANSPORT_NONE,
            amsNetId = "127.0.0.1.1.1",
            plcPort = 851,
            plcState = AdsState.OFFLINE,
            systemState = AdsState.OFFLINE,
            lastError = null,
        )

        /**
         * Formats the compact status bar presentation text for [status] and [isReconnecting].
         */
        @JvmStatic
        @JvmOverloads
        fun formatStatusText(status: AdsRuntimeStatus, isReconnecting: Boolean = false): String {
            if (status.transportName == AdsRuntimeMonitorEngine.TRANSPORT_DISABLED) {
                return "TwinCAT: DISABLED"
            }
            if (!status.connected) {
                return if (isReconnecting) {
                    "TwinCAT: CONNECTING..."
                } else {
                    "TwinCAT: OFFLINE"
                }
            }
            return when {
                status.plcState == AdsState.RUN -> "TwinCAT: RUN (${status.plcPort})"
                status.plcState == AdsState.START -> "TwinCAT: START (${status.plcPort})"
                status.plcState == AdsState.STOP -> "TwinCAT: STOP"
                status.plcState == AdsState.CONFIG || status.systemState == AdsState.CONFIG -> "TwinCAT: CONFIG"
                status.plcState == AdsState.RECONFIG || status.systemState == AdsState.RECONFIG -> "TwinCAT: RECONFIG"
                status.plcState == AdsState.ERROR || status.systemState == AdsState.ERROR -> "TwinCAT: ERROR"
                status.plcState != AdsState.OFFLINE && status.plcState != AdsState.INVALID ->
                    "TwinCAT: ${status.plcState.name}"
                status.systemState != AdsState.OFFLINE && status.systemState != AdsState.INVALID ->
                    "TwinCAT: ${status.systemState.name}"
                else -> "TwinCAT: OFFLINE"
            }
        }

        /**
         * Formats the detailed status bar tooltip describing transport, AMS NetID, PLC port,
         * PLC/System states, and any recent ADS error.
         */
        @JvmStatic
        @JvmOverloads
        fun formatTooltipText(status: AdsRuntimeStatus, isReconnecting: Boolean = false): String =
            buildString {
                append(formatStatusText(status, isReconnecting))
                append(" | Transport: ").append(status.transportName)
                append(" | AMS NetID: ").append(status.amsNetId)
                append(" | PLC Port: ").append(status.plcPort)
                if (status.connected) {
                    append(" | System: ").append(status.systemState.name)
                }
                status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    append(" | Error: ").append(err)
                }
            }

        internal fun restartTwinCatXarInBackground(project: Project) {
            if (project.isDisposed) return
            val executeRestart: () -> Unit = {
                try {
                    val settings = AdsLogConsolePanel.readAppSettingsOrDefault()
                    val projectInfo = TcProjectService.getInstance(project).findPrimaryProject()
                    val request = TcBuildOrchestrator.resolveEffectiveRequest(
                        request = PlcBuildRequest(projectDir = project.basePath.orEmpty()),
                        projectInfo = projectInfo,
                        settings = settings,
                    )
                    val backend = PlcCompilerBackendRegistry.getInstance(project).getActiveBackend()
                    val monitor = runCatching { AdsRuntimeMonitorService.getInstance(project) }.getOrNull()
                    monitor?.emitSyntheticLog(
                        severity = AdsLogSeverity.LOG,
                        senderName = "TcXaeBridge",
                        message = "Restarting TwinCAT XAR (${backend.mode.name})...",
                    )
                    val result = backend.deploy(request, PlcDeployAction.RESTART_TWINCAT)
                    if (result.success) {
                        monitor?.emitSyntheticLog(
                            severity = AdsLogSeverity.HINT,
                            senderName = "TcXaeBridge",
                            message = "TwinCAT XAR restart succeeded: ${result.message}",
                        )
                        monitor?.reconnectNow()
                    } else {
                        monitor?.emitSyntheticLog(
                            severity = AdsLogSeverity.ERROR,
                            senderName = "TcXaeBridge",
                            message = "TwinCAT XAR restart failed: ${result.message}",
                        )
                    }
                } catch (ex: Throwable) {
                    LOG.warn("Failed to restart TwinCAT XAR", ex)
                    runCatching {
                        AdsRuntimeMonitorService.getInstance(project).emitSyntheticLog(
                            severity = AdsLogSeverity.ERROR,
                            senderName = "TcXaeBridge",
                            message = "TwinCAT XAR restart error: ${ex.message ?: ex::class.simpleName}",
                        )
                    }
                }
            }

            val app = ApplicationManager.getApplication()
            if (app == null || app.isUnitTestMode) {
                if (app != null) {
                    app.executeOnPooledThread(executeRestart)
                } else {
                    Thread(executeRestart, "twincat-xar-restart").apply { isDaemon = true }.start()
                }
                return
            }

            ProgressManager.getInstance().run(
                object : Task.Backgroundable(project, "Restarting TwinCAT XAR...", true) {
                    override fun run(indicator: ProgressIndicator) {
                        indicator.isIndeterminate = true
                        executeRestart()
                    }
                },
            )
        }
    }
}
