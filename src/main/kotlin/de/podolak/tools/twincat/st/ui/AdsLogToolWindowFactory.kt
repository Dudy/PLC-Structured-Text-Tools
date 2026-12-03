package de.podolak.tools.twincat.st.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorService
import de.podolak.tools.twincat.st.ads.AdsTransportMode

/**
 * IntelliJ [ToolWindowFactory] registering the `"TwinCAT ADS Log"` tool window,
 * hosting [AdsLogConsolePanel] and wiring auto-connect and clean [com.intellij.openapi.util.Disposer] lifecycle.
 */
class AdsLogToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = AdsLogConsolePanel(project, toolWindow.disposable)
        val content = ContentFactory.getInstance().createContent(panel, "", false).apply {
            isCloseable = false
            setDisposer(panel)
        }
        toolWindow.contentManager.addContent(content)

        val app = ApplicationManager.getApplication()
        if (app != null && !app.isUnitTestMode) {
            val settings = AdsLogConsolePanel.readAppSettingsOrDefault()
            if (settings.adsAutoConnectOnStartup && settings.adsTransportMode != AdsTransportMode.DISABLED) {
                runCatching {
                    val monitorService = AdsRuntimeMonitorService.getInstance(project)
                    if (!monitorService.engine.isConfigured && !monitorService.currentStatus().connected) {
                        monitorService.connect(settings.toAdsConnectionConfig())
                    }
                }
            }
        }
    }

    companion object {
        const val TOOL_WINDOW_ID: String = "TwinCAT ADS Log"

        /**
         * Activates and focuses the `"TwinCAT ADS Log"` tool window for [project] on the EDT.
         */
        @JvmStatic
        @JvmOverloads
        fun focusToolWindow(project: Project, onReady: (() -> Unit)? = null) {
            if (project.isDisposed) return
            val app = ApplicationManager.getApplication() ?: return
            val activateTask = Runnable {
                if (project.isDisposed) return@Runnable
                val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)
                if (toolWindow != null) {
                    toolWindow.activate(onReady)
                } else {
                    onReady?.invoke()
                }
            }
            if (app.isDispatchThread) {
                activateTask.run()
            } else {
                app.invokeLater(activateTask, ModalityState.any())
            }
        }
    }
}
