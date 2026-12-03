package de.podolak.tools.twincat.st.ui

import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.wm.StatusBar
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.ads.AdsConnectionConfig
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsLogSeverity
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorEngine
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorService
import de.podolak.tools.twincat.st.ads.AdsRuntimeStatus
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.ads.AdsTransport
import de.podolak.tools.twincat.st.ads.AdsTransportMode
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.index.TcSymbolLocation
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdsLogToolWindowTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val project: Project
        get() = fixture.project

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "AdsLogToolWindowTest",
        )
        val created = factory.createCodeInsightFixture(builder.fixture)
        created.setUp()
        fixture = created
    }

    @AfterAll
    fun tearDownFixture() {
        if (::fixture.isInitialized) {
            fixture.tearDown()
        }
    }

    private fun <T> onEdt(block: () -> T): T =
        EdtTestUtil.runInEdtAndGet(ThrowableComputable { block() })

    private fun runOnEdt(block: () -> Unit) {
        EdtTestUtil.runInEdtAndWait(ThrowableRunnable { block() })
    }

    private fun readFixtureString(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/$name")
            ?: error("Missing fixture resource: /fixtures/$name")
        return stream.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
    }

    private fun createTestMonitorService(
        transportFactory: () -> AdsTransport = { FakeConnectedAdsTransport() },
    ): Pair<AdsRuntimeMonitorEngine, AdsRuntimeMonitorService> {
        val engine = AdsRuntimeMonitorEngine(
            jnaTransportFactory = transportFactory,
            tcpTransportFactory = transportFactory,
            tcAdsDllResolver = { null },
            isWindowsProvider = { false },
            pollIntervalMs = 5_000L,
            initialBackoffMs = 5_000L,
            maxBackoffMs = 10_000L,
            autoReconnectEnabledProvider = { false },
            threadName = "ads-ui-test-monitor",
        )
        val service = AdsRuntimeMonitorService.createForTesting(
            engine = engine,
            settingsProvider = {
                TcSettingsState(
                    adsTransportMode = AdsTransportMode.AMS_TCP,
                    adsAutoConnectOnStartup = false,
                )
            },
        )
        return engine to service
    }

    private class FakeConnectedAdsTransport(
        override val name: String = "FakeADS",
        private val plcState: AdsState = AdsState.RUN,
        private val systemState: AdsState = AdsState.RUN,
    ) : AdsTransport {
        @Volatile
        private var connectedFlag = false

        override fun isConnected(): Boolean = connectedFlag

        override fun connect(config: AdsConnectionConfig) {
            connectedFlag = true
        }

        override fun readState(amsNetId: String, port: Int): AdsState =
            if (port == AdsConstants.AMSPORT_SYSTEM_SERVICE) systemState else plcState

        override fun subscribeLogger(onMessage: (AdsLogMessage) -> Unit): AutoCloseable =
            AutoCloseable {}

        override fun disconnect() {
            connectedFlag = false
        }
    }

    // =========================================================================
    // 1. AdsLogFilterEngine Tests
    // =========================================================================

    @Test
    fun `AdsLogFilterEngine filters by severity, port, regex and handles invalid regex safely`() {
        val t0 = Instant.parse("2026-12-02T10:15:30.125Z")
        val hintMsg = AdsLogMessage(
            timestamp = t0,
            severity = AdsLogSeverity.HINT,
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_HINT,
            senderPort = 851,
            senderName = "PlcTask",
            message = "MAIN initialized",
        )
        val warnMsg = AdsLogMessage(
            timestamp = t0.plusMillis(100),
            severity = AdsLogSeverity.WARN,
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_WARN,
            senderPort = 851,
            senderName = "PlcTask",
            message = "FB_Conveyor:42 torque warning",
        )
        val errMsg = AdsLogMessage(
            timestamp = t0.plusMillis(200),
            severity = AdsLogSeverity.ERROR,
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_ERROR,
            senderPort = 852,
            senderName = "AuxTask",
            message = "GVL_Plant.bEmergencyStopOpen [fault]",
        )
        val logMsg = AdsLogMessage(
            timestamp = t0.plusMillis(300),
            severity = AdsLogSeverity.LOG,
            msgCtrlMask = AdsConstants.ADSLOG_MSGTYPE_LOG,
            senderPort = 100,
            senderName = "TcSysSrv",
            message = "Router ready",
        )
        val all = listOf(hintMsg, warnMsg, errMsg, logMsg)

        // Formatting checks
        assertEquals("10:15:30.125", AdsLogFilterEngine.formatTimestamp(t0, ZoneOffset.UTC))
        assertEquals(
            "[10:15:30.125] [HINT] [851/PlcTask] MAIN initialized",
            AdsLogFilterEngine.formatLine(hintMsg, ZoneOffset.UTC),
        )
        assertEquals(ConsoleViewContentType.ERROR_OUTPUT, AdsLogFilterEngine.contentTypeFor(AdsLogSeverity.ERROR))
        assertEquals(ConsoleViewContentType.LOG_WARNING_OUTPUT, AdsLogFilterEngine.contentTypeFor(AdsLogSeverity.WARN))
        assertEquals(ConsoleViewContentType.NORMAL_OUTPUT, AdsLogFilterEngine.contentTypeFor(AdsLogSeverity.HINT))
        assertEquals(ConsoleViewContentType.SYSTEM_OUTPUT, AdsLogFilterEngine.contentTypeFor(AdsLogSeverity.LOG))

        // Severity filtering
        assertEquals(all, AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(severity = AdsLogSeverityFilter.ALL)))
        assertEquals(listOf(hintMsg), AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(severity = AdsLogSeverityFilter.HINT)))
        assertEquals(listOf(warnMsg), AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(severity = AdsLogSeverityFilter.WARN)))
        assertEquals(listOf(errMsg), AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(severity = AdsLogSeverityFilter.ERROR)))
        assertEquals(listOf(logMsg), AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(severity = AdsLogSeverityFilter.LOG)))

        // Port filtering & parsing
        assertNull(AdsLogFilterEngine.parsePortFilter("All"))
        assertNull(AdsLogFilterEngine.parsePortFilter("  "))
        assertEquals(851, AdsLogFilterEngine.parsePortFilter("851"))
        assertEquals(10000, AdsLogFilterEngine.parsePortFilter("10000 (System)"))
        assertEquals(
            listOf(hintMsg, warnMsg),
            AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(portFilter = 851)),
        )
        assertEquals(
            listOf(logMsg),
            AdsLogFilterEngine.filter(all, AdsLogFilterCriteria(portFilter = 100)),
        )

        // Valid case-insensitive regex matching
        val regexMatches = AdsLogFilterEngine.filter(
            all,
            AdsLogFilterCriteria(searchPattern = "fb_conveyor:\\d+|router"),
        )
        assertEquals(listOf(warnMsg, logMsg), regexMatches)
        assertNull(AdsLogFilterEngine.validateRegex("fb_conveyor:\\d+"))

        // Invalid regex safety: must NOT throw PatternSyntaxException and falls back to literal match
        val invalidPattern = "[fault"
        assertNotNull(AdsLogFilterEngine.validateRegex(invalidPattern))
        val safeResult = AdsLogFilterEngine.filter(
            all,
            AdsLogFilterCriteria(searchPattern = invalidPattern),
        )
        assertEquals(listOf(errMsg), safeResult)

        // Export formatting
        val exported = AdsLogFilterEngine.formatForExport(
            all,
            AdsLogFilterCriteria(severity = AdsLogSeverityFilter.WARN),
            ZoneOffset.UTC,
        )
        assertEquals("[10:15:30.225] [WARN] [851/PlcTask] FB_Conveyor:42 torque warning\n", exported)
    }

    // =========================================================================
    // 2. AdsLogPouLinkFilter Tests
    // =========================================================================

    @Test
    fun `AdsLogPouLinkFilter resolves POU, DUT, GVL member and colon-line suffixes while ignoring non-symbol words`() {
        val navigated = CopyOnWriteArrayList<TcSymbolLocation>()
        val symbolMap = mapOf(
            "FB_Conveyor" to TcSymbolLocation("C:/plc/POUs/FB_Conveyor.TcPOU", stLine = 1, stColumn = 1),
            "MAIN" to TcSymbolLocation("C:/plc/POUs/MAIN.TcPOU", stLine = 3, stColumn = 1),
            "ST_DriveState" to TcSymbolLocation("C:/plc/DUTs/ST_DriveState.TcDUT", stLine = 1, stColumn = 1),
            "GVL_Plant.bEmergencyStop" to TcSymbolLocation("C:/plc/GVLs/GVL_Plant.TcGVL", stLine = 5, stColumn = 5),
        )
        val filter = AdsLogPouLinkFilter(
            project = project,
            symbolLookup = { symbolMap[it] },
            navigator = { _, loc -> navigated.add(loc) },
        )

        val prefix = "[10:15:30.125] [ERROR] [851/PlcTask] "
        val line = "${prefix}Fault in FB_Conveyor:42 from GVL_Plant.bEmergencyStop via ST_DriveState (caller MAIN) 0x1A"
        val baseOffset = 500
        val result = filter.applyFilter(line, baseOffset + line.length)
        assertNotNull(result)
        val items = result!!.resultItems
        assertEquals(4, items.size)

        // Verify exact highlighted text spans and hyperlink targets
        val matchedTexts = items.map { item ->
            val relStart = item.highlightStartOffset - baseOffset
            val relEnd = item.highlightEndOffset - baseOffset
            line.substring(relStart, relEnd)
        }
        assertEquals(
            listOf("FB_Conveyor:42", "GVL_Plant.bEmergencyStop", "ST_DriveState", "MAIN"),
            matchedTexts,
        )

        items.forEach { item ->
            val link = item.hyperlinkInfo
            assertNotNull(link)
            link!!.navigate(project)
        }

        assertEquals(
            listOf(
                TcSymbolLocation("C:/plc/POUs/FB_Conveyor.TcPOU", stLine = 42, stColumn = 1),
                TcSymbolLocation("C:/plc/GVLs/GVL_Plant.TcGVL", stLine = 5, stColumn = 5),
                TcSymbolLocation("C:/plc/DUTs/ST_DriveState.TcDUT", stLine = 1, stColumn = 1),
                TcSymbolLocation("C:/plc/POUs/MAIN.TcPOU", stLine = 3, stColumn = 1),
            ),
            navigated.toList(),
        )

        // Non-symbol words and numbers must return null
        assertNull(filter.applyFilter("[10:15:30.125] [WARN] [851/PlcTask] Drive fault code 0xFF", 120))
    }

    @Test
    fun `AdsLogPouLinkFilter integrates with TcSymbolService and navigates into TcStFileEditor`(@TempDir tempDir: Path) {
        val pousDir = Files.createDirectories(tempDir.resolve("POUs"))
        val gvlsDir = Files.createDirectories(tempDir.resolve("GVLs"))
        val fbPath = pousDir.resolve("FB_Conveyor.TcPOU")
        val gvlPath = gvlsDir.resolve("GVL_Plant.TcGVL")
        Files.writeString(fbPath, readFixtureString("FB_Conveyor.TcPOU"), StandardCharsets.UTF_8)
        Files.writeString(gvlPath, readFixtureString("GVL_Plant.TcGVL"), StandardCharsets.UTF_8)

        val symbolService = TcSymbolService.getInstance(project)
        symbolService.indexProjectFiles(listOf(fbPath, gvlPath))

        val filter = AdsLogPouLinkFilter(project)
        val line = "Stopped at FB_Conveyor:12 due to GVL_Plant.bEmergencyStopOk and BOOL timeout"
        val result = filter.applyFilter(line, line.length)
        assertNotNull(result)

        val matched = result!!.resultItems.map { item ->
            line.substring(item.highlightStartOffset, item.highlightEndOffset)
        }
        // Built-in types like BOOL must NOT be linked
        assertEquals(listOf("FB_Conveyor:12", "GVL_Plant.bEmergencyStopOk"), matched)

        // Click the FB_Conveyor:12 hyperlink on EDT: verify FileEditorManager navigation runs cleanly
        // and verify TcStFileEditor.navigateToStLine moves caret to line 12 on the projected ST tab
        val fbLink = result.resultItems.first().hyperlinkInfo!!
        runOnEdt {
            fbLink.navigate(project)
        }

        val fbVirtualFile = onEdt {
            com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(fbPath)
        }
        assertNotNull(fbVirtualFile)
        val tcEditor = onEdt {
            de.podolak.tools.twincat.st.editor.TcStFileEditorProvider().createEditor(project, fbVirtualFile!!)
        } as TcStFileEditor
        try {
            runOnEdt { tcEditor.navigateToStLine(12, 1) }
            val caretLine1Based = onEdt { tcEditor.editor.caretModel.logicalPosition.line + 1 }
            assertEquals(12, caretLine1Based)
        } finally {
            runOnEdt {
                FileEditorManager.getInstance(project).closeFile(fbVirtualFile!!)
                Disposer.dispose(tcEditor)
            }
        }
    }

    // =========================================================================
    // 3. AdsLogConsolePanel & AdsLogToolWindowFactory Tests
    // =========================================================================

    @Test
    fun `AdsLogConsolePanel supports demo injection, pause and resume, regex filter, clear, and export`(@TempDir tempDir: Path) {
        val (engine, service) = createTestMonitorService()
        val panelParent: Disposable = Disposer.newDisposable("AdsLogPanelTest")
        try {
            val panel = onEdt {
                AdsLogConsolePanel(
                    project = project,
                    parentDisposable = panelParent,
                    monitorServiceProvider = { service },
                    settingsProvider = {
                        TcSettingsState(
                            adsTransportMode = AdsTransportMode.AMS_TCP,
                            adsAutoConnectOnStartup = false,
                        )
                    },
                    consoleViewFactory = { proj ->
                        com.intellij.execution.filters.TextConsoleBuilderFactory.getInstance()
                            .createBuilder(proj)
                            .apply { setViewer(true) }
                            .console
                            .apply { addMessageFilter(AdsLogPouLinkFilter(proj)) }
                    },
                )
            }

            // Inject demo logs
            val injected = onEdt { panel.injectDemoLogs() }
            assertEquals(4, injected.size)
            runOnEdt { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
            assertEquals(4, panel.renderedMessagesSnapshot().size)
            assertEquals(4, service.getRecentLogs().size)

            // Pause stream -> new logs accumulate in service ring buffer but are deferred in UI
            onEdt { panel.setPaused(true) }
            assertTrue(panel.isPaused)
            service.emitSyntheticLog(
                severity = AdsLogSeverity.ERROR,
                senderName = "PlcTask",
                message = "WhilePaused fault in MAIN",
                senderPort = 851,
            )
            runOnEdt { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
            assertEquals(5, service.getRecentLogs().size)
            assertEquals(4, panel.renderedMessagesSnapshot().size)
            assertTrue(panel.pauseToggleButton.text.contains("Resume"))

            // Resume stream -> catches up to all 5 buffered messages
            onEdt { panel.setPaused(false) }
            assertFalse(panel.isPaused)
            assertEquals(5, panel.renderedMessagesSnapshot().size)
            assertEquals("Pause", panel.pauseToggleButton.text)

            // Filter by severity + regex and export filtered logs
            onEdt {
                panel.severityComboBox.selectedItem = AdsLogSeverityFilter.ERROR
                panel.searchField.text = "WhilePaused"
            }
            assertEquals(1, panel.renderedMessagesSnapshot().size)

            val exportFile = tempDir.resolve("filtered-ads.log")
            val exportedCount = onEdt { panel.exportLogs(exportFile, applyFilters = true) }
            assertEquals(1, exportedCount)
            val exportContent = Files.readString(exportFile, StandardCharsets.UTF_8)
            assertTrue(exportContent.contains("WhilePaused fault in MAIN"))
            assertFalse(exportContent.contains("Motor torque near limit"))

            // Connect / Disconnect toggle updates button & status label
            val connectedLatch = CountDownLatch(1)
            val disconnectedLatch = CountDownLatch(1)
            val unsubStatus = service.addStatusListener { status ->
                if (status.connected) connectedLatch.countDown()
                if (!status.connected && status.plcState == AdsState.OFFLINE) disconnectedLatch.countDown()
            }
            try {
                onEdt { panel.toggleConnection() }
                assertTrue(connectedLatch.await(5, TimeUnit.SECONDS))
                runOnEdt { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
                assertEquals("Disconnect", panel.connectToggleButton.text)
                assertTrue(panel.connectionStatusLabel.text.contains("PLC:RUN"))

                onEdt { panel.toggleConnection() }
                assertTrue(disconnectedLatch.await(5, TimeUnit.SECONDS))
                runOnEdt { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
                assertEquals("Connect", panel.connectToggleButton.text)
                assertTrue(panel.connectionStatusLabel.text.contains("OFFLINE"))
            } finally {
                unsubStatus()
            }

            // Clear Log empties both ring buffer and rendered snapshot
            onEdt { panel.clearLog() }
            assertTrue(service.getRecentLogs().isEmpty())
            assertTrue(panel.renderedMessagesSnapshot().isEmpty())
        } finally {
            runOnEdt { Disposer.dispose(panelParent) }
            engine.close()
        }
    }

    @Test
    fun `AdsLogToolWindowFactory exposes expected tool window ID and availability`() {
        assertEquals("TwinCAT ADS Log", AdsLogToolWindowFactory.TOOL_WINDOW_ID)
        val factory = AdsLogToolWindowFactory()
        assertTrue(factory.shouldBeAvailable(project))
    }

    // =========================================================================
    // 4. TcRuntimeStatusWidget & Factory Tests
    // =========================================================================

    @Test
    fun `TcRuntimeStatusWidget formats RUN, CONFIG, STOP, OFFLINE, and RECONNECTING states and tooltips`() {
        val runStatus = AdsRuntimeStatus(
            connected = true,
            transportName = "TcAdsDll.dll (JNA)",
            amsNetId = "5.80.201.232.1.1",
            plcPort = 851,
            plcState = AdsState.RUN,
            systemState = AdsState.RUN,
        )
        assertEquals("TwinCAT: RUN (851)", TcRuntimeStatusWidget.formatStatusText(runStatus))
        val runTooltip = TcRuntimeStatusWidget.formatTooltipText(runStatus)
        assertTrue(runTooltip.contains("TcAdsDll.dll (JNA)"))
        assertTrue(runTooltip.contains("5.80.201.232.1.1"))
        assertTrue(runTooltip.contains("851"))

        val configStatus = runStatus.copy(
            transportName = "AMS/TCP",
            plcState = AdsState.OFFLINE,
            systemState = AdsState.CONFIG,
        )
        assertEquals("TwinCAT: CONFIG", TcRuntimeStatusWidget.formatStatusText(configStatus))

        val stopStatus = runStatus.copy(plcState = AdsState.STOP, systemState = AdsState.RUN)
        assertEquals("TwinCAT: STOP", TcRuntimeStatusWidget.formatStatusText(stopStatus))

        val offlineStatus = AdsRuntimeStatus(
            connected = false,
            transportName = AdsRuntimeMonitorEngine.TRANSPORT_NONE,
            amsNetId = "127.0.0.1.1.1",
            plcPort = 851,
            plcState = AdsState.OFFLINE,
            systemState = AdsState.OFFLINE,
            lastError = "Connection refused",
        )
        assertEquals("TwinCAT: OFFLINE", TcRuntimeStatusWidget.formatStatusText(offlineStatus, isReconnecting = false))
        assertEquals("TwinCAT: CONNECTING...", TcRuntimeStatusWidget.formatStatusText(offlineStatus, isReconnecting = true))
        assertTrue(TcRuntimeStatusWidget.formatTooltipText(offlineStatus).contains("Connection refused"))
    }

    @Test
    fun `TcRuntimeStatusWidgetFactory metadata and widget popup actions work cleanly`() {
        val factory = TcRuntimeStatusWidgetFactory()
        assertEquals(TcRuntimeStatusWidget.WIDGET_ID, factory.getId())
        assertEquals("TwinCAT Runtime Status", factory.getDisplayName())
        assertTrue(factory.isAvailable(project))
        assertTrue(factory.isEnabledByDefault())

        val statusBarUpdates = CopyOnWriteArrayList<String>()
        val fakeStatusBar = Proxy.newProxyInstance(
            StatusBar::class.java.classLoader,
            arrayOf(StatusBar::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "updateWidget" -> {
                    statusBarUpdates.add(args?.firstOrNull()?.toString().orEmpty())
                    null
                }
                "getProject" -> project
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakeStatusBar"
                else -> null
            }
        } as StatusBar

        assertTrue(factory.canBeEnabledOn(fakeStatusBar))
        val defaultWidget = factory.createWidget(project)
        assertInstanceOf(TcRuntimeStatusWidget::class.java, defaultWidget)
        factory.disposeWidget(defaultWidget)

        val (engine, service) = createTestMonitorService()
        val openedLog = AtomicBoolean(false)
        val restartedXar = AtomicBoolean(false)
        val openedSettings = AtomicBoolean(false)
        val widget = TcRuntimeStatusWidget(
            project = project,
            monitorServiceProvider = { service },
            focusLogWindowAction = { openedLog.set(true) },
            restartTwinCatAction = { restartedXar.set(true) },
            openSettingsAction = { openedSettings.set(true) },
        )

        try {
            runOnEdt { widget.install(fakeStatusBar) }
            assertEquals("TwinCAT: OFFLINE", widget.getText())
            assertTrue(statusBarUpdates.contains(TcRuntimeStatusWidget.WIDGET_ID))

            // Trigger popup actions and verify each delegation
            runOnEdt { widget.triggerPopupAction(TcRuntimeStatusWidget.PopupAction.OPEN_ADS_LOG) }
            assertTrue(openedLog.get())

            runOnEdt { widget.triggerPopupAction(TcRuntimeStatusWidget.PopupAction.RESTART_TWINCAT) }
            assertTrue(restartedXar.get())

            runOnEdt { widget.triggerPopupAction(TcRuntimeStatusWidget.PopupAction.OPEN_SETTINGS) }
            assertTrue(openedSettings.get())

            val connectedLatch = CountDownLatch(1)
            val unsub = service.addStatusListener { status ->
                if (status.connected) connectedLatch.countDown()
            }
            try {
                runOnEdt { widget.triggerPopupAction(TcRuntimeStatusWidget.PopupAction.RECONNECT_ADS) }
                assertEquals("TwinCAT: CONNECTING...", widget.getText())
                assertTrue(connectedLatch.await(5, TimeUnit.SECONDS))
                runOnEdt { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
                assertEquals("TwinCAT: RUN (851)", widget.getText())

                assertTrue(widget.availablePopupActions().contains(TcRuntimeStatusWidget.PopupAction.DISCONNECT_ADS))
                runOnEdt { widget.triggerPopupAction(TcRuntimeStatusWidget.PopupAction.DISCONNECT_ADS) }
                assertEquals("TwinCAT: OFFLINE", widget.getText())
            } finally {
                unsub()
            }
        } finally {
            runOnEdt { Disposer.dispose(widget) }
            engine.close()
        }
    }
}
