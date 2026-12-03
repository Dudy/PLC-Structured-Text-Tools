package de.podolak.tools.twincat.st.compiler.xae

import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.XaeBridgeResponse
import de.podolak.tools.twincat.st.compiler.XaeBridgeStatus
import de.podolak.tools.twincat.st.compiler.XaeErrorItem
import de.podolak.tools.twincat.st.settings.TcSettingsState
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class XaeBridgeProtocolTest {

    @Test
    fun `round-trips JSON request with Windows paths, umlauts, control chars, nested objects, arrays, and primitives`() {
        val solutionPath = """C:\TwinCAT\Projekte\Förderband_Übergabe\Anlage "Nord"\Anlage.sln"""
        val plcProjPath = """C:\TwinCAT\Projekte\Förderband_Übergabe\PLC\Störung.plcproj"""
        val request = XaeBridgeRequest(
            command = "build",
            params = linkedMapOf(
                "solutionPath" to solutionPath,
                "plcProjPath" to plcProjPath,
                "rebuild" to true,
                "retries" to 3,
                "negativeOffset" to -42,
                "ratio" to 1.75,
                "optionalNote" to null,
                "multiline" to "Zeile 1\nZeile 2\r\nTab:\t\"ÄÖÜäöüß\"\\\u0007",
                "action" to PlcDeployAction.PLC_ONLINE_CHANGE,
                "tags" to listOf("4026", "x64", null, false),
                "nested" to mapOf("enabled" to true, "depth" to 2),
            ),
        )

        val encoded = XaeBridgeProtocol.encodeRequest(request)
        assertFalse(encoded.contains('\n'), "JSON-Lines request must not contain raw LF")
        assertFalse(encoded.contains('\r'), "JSON-Lines request must not contain raw CR")
        assertTrue(encoded.contains("""\\TwinCAT\\Projekte"""), "Windows backslashes must be escaped")

        val decoded = asStringKeyedMap(XaeBridgeProtocol.decodeJsonValue(encoded))
        assertEquals("build", decoded["command"])

        val params = asStringKeyedMap(decoded["params"])
        assertEquals(solutionPath, params["solutionPath"])
        assertEquals(plcProjPath, params["plcProjPath"])
        assertEquals(true, params["rebuild"])
        assertEquals(3L, params["retries"])
        assertEquals(-42L, params["negativeOffset"])
        assertEquals(1.75, params["ratio"])
        assertNull(params["optionalNote"])
        assertEquals("Zeile 1\nZeile 2\r\nTab:\t\"ÄÖÜäöüß\"\\\u0007", params["multiline"])
        assertEquals("PLC_ONLINE_CHANGE", params["action"])
        assertEquals(listOf("4026", "x64", null, false), params["tags"])
        assertEquals(mapOf("enabled" to true, "depth" to 2L), params["nested"])
    }

    @Test
    fun `decodes PowerShell unicode escapes, surrogate pairs, and leading UTF-8 BOM`() {
        val psJson = "\uFEFF" +
            """{"type":"response","ok":false,"command":"build","message":"Fehler \u0027C0046\u0027: a \u003c b \u0026 c \u003e 0 (Pr\u00fcfung \uD83D\uDE80)","exitCode":1,"errors":[],"data":{"mode":"ROT"}}"""

        val wireMessage = XaeBridgeProtocol.decodeWireMessage(psJson)
        val event = assertInstanceOf(XaeBridgeWireMessage.ResponseEvent::class.java, wireMessage)

        assertFalse(event.response.ok)
        assertEquals("build", event.response.command)
        assertEquals("Fehler 'C0046': a < b & c > 0 (Prüfung 🚀)", event.response.message)
        assertEquals(1, event.response.exitCode)
        assertEquals(mapOf("mode" to "ROT"), event.response.data)
    }

    @Test
    fun `round-trips LogEvent and ResponseEvent with empty and populated ErrorItems`() {
        val logText = "Kompiliere \"FB_Förderband\" in C:\\TwinCAT\\PLC\\POUs\\FB_Förderband.TcPOU\t[OK]"
        val encodedLog = XaeBridgeProtocol.encodeLogEvent(logText)
        val decodedLog = XaeBridgeProtocol.decodeWireMessage(encodedLog)
        assertEquals(XaeBridgeWireMessage.LogEvent(logText), decodedLog)

        val emptyResponse = XaeBridgeResponse(
            ok = true,
            command = "ping",
            message = "pong",
            exitCode = 0,
            errors = emptyList(),
            data = emptyMap(),
        )
        val decodedEmpty = XaeBridgeProtocol.decodeWireMessage(XaeBridgeProtocol.encodeResponse(emptyResponse))
        assertEquals(XaeBridgeWireMessage.ResponseEvent(emptyResponse), decodedEmpty)

        val richResponse = XaeBridgeResponse(
            ok = false,
            command = "build",
            message = "Build failed with 1 error and 1 warning",
            exitCode = 1,
            errors = listOf(
                XaeErrorItem(
                    level = "ERROR",
                    code = "C0046",
                    description = "Identifier 'bStörung' not defined",
                    fileName = """C:\TwinCAT\Demo\PLC\POUs\MAIN.TcPOU""",
                    line = 24,
                    column = 9,
                    project = "Plc1",
                ),
                XaeErrorItem(
                    level = "WARNING",
                    code = null,
                    description = "Unused local variable 'nTemp'",
                    fileName = null,
                    line = null,
                    column = null,
                    project = null,
                ),
            ),
            data = linkedMapOf(
                "mode" to "HEADLESS",
                "dteProgId" to "TcXaeShell.DTE.17.0",
                "solutionOpen" to """C:\TwinCAT\Demo\Demo.sln""",
            ),
        )
        val decodedRich = XaeBridgeProtocol.decodeWireMessage(XaeBridgeProtocol.encodeResponse(richResponse))
        assertEquals(XaeBridgeWireMessage.ResponseEvent(richResponse), decodedRich)

        // Also tolerate minimal responses without explicit "type" field.
        val minimalPing = XaeBridgeProtocol.decodeWireMessage("""{"ok":true,"command":"ping","message":"pong"}""")
        val pingResp = assertInstanceOf(XaeBridgeWireMessage.ResponseEvent::class.java, minimalPing).response
        assertTrue(pingResp.ok)
        assertEquals("ping", pingResp.command)
        assertEquals("pong", pingResp.message)
        assertEquals(0, pingResp.exitCode)
    }

    @Test
    fun `rejects malformed JSON and invalid wire messages with XaeBridgeProtocolException`() {
        val invalidPayloads = listOf(
            "",
            "   ",
            "{",
            """{"type":"log","message":"unterminated}""",
            """{"type":"log","message":"\x20"}""",
            """{"type":"response","ok":true,"exitCode":01}""",
            """{"type":"log","message":"ok"} trailing""",
            """[1, 2, 3]""",
            """{"foo":"bar"}""",
            """{"type":"heartbeat","message":"unsupported"}""",
            """{"type":"response","ok":true,"command":"build","errors":"not-an-array"}""",
        )

        for (payload in invalidPayloads) {
            assertThrows(XaeBridgeProtocolException::class.java, {
                XaeBridgeProtocol.decodeWireMessage(payload)
            }, "Expected XaeBridgeProtocolException for payload: $payload")
        }
    }

    @Test
    fun `converts XaeBridgeResponse to XaeBridgeStatus across connected, warning, and failure states`() {
        val connectedResp = XaeBridgeResponse(
            ok = true,
            command = "status",
            message = "Connected",
            data = mapOf(
                "connected" to "true",
                "mode" to "ROT",
                "dteProgId" to "TcXaeShell.DTE.17.0",
                "solutionOpen" to """C:\Work\Plant\Plant.sln""",
            ),
        )
        assertEquals(
            XaeBridgeStatus(
                connected = true,
                mode = "ROT",
                dteProgId = "TcXaeShell.DTE.17.0",
                solutionOpen = """C:\Work\Plant\Plant.sln""",
                elevationWarning = null,
                lastError = null,
            ),
            XaeBridgeProtocol.toBridgeStatus(connectedResp),
        )

        val elevationWarningResp = XaeBridgeResponse(
            ok = true,
            command = "status",
            message = "Disconnected",
            data = mapOf(
                "connected" to "false",
                "mode" to "DISCONNECTED",
                "elevationWarning" to "Elevation mismatch: TcXaeShell (PID 4242) runs as Administrator.",
            ),
        )
        val statusWithWarning = XaeBridgeProtocol.toBridgeStatus(elevationWarningResp)
        assertFalse(statusWithWarning.connected)
        assertEquals("DISCONNECTED", statusWithWarning.mode)
        assertEquals("Elevation mismatch: TcXaeShell (PID 4242) runs as Administrator.", statusWithWarning.elevationWarning)
        assertNull(statusWithWarning.lastError)

        val failedResp = XaeBridgeResponse(
            ok = false,
            command = "status",
            message = "Worker crashed unexpectedly",
            exitCode = XaeBridgeProcessManager.EXIT_CODE_WORKER_CRASHED,
        )
        val failedStatus = XaeBridgeProtocol.toBridgeStatus(failedResp)
        assertFalse(failedStatus.connected)
        assertEquals("ERROR", failedStatus.mode)
        assertEquals("Worker crashed unexpectedly", failedStatus.lastError)
    }

    @Test
    fun `extracts bridge script deterministically by content hash and builds PowerShell CLI invocation`(
        @TempDir tempDir: Path,
    ) {
        val manager = XaeBridgeProcessManager(scriptDirectory = tempDir)
        manager.use {
            val firstPath = it.extractBridgeScript()
            val secondPath = it.extractBridgeScript()

            assertEquals(firstPath, secondPath)
            assertTrue(Files.isRegularFile(firstPath))
            assertTrue(
                firstPath.fileName.toString().matches(Regex("twincat_xae_bridge-[0-9a-f]{16}\\.ps1")),
                "Expected content-hashed script filename, got: ${firstPath.fileName}",
            )

            val expectedBytes = XaeBridgeProcessManager.loadBridgeScriptBytes()
            assertArrayEquals(expectedBytes, Files.readAllBytes(firstPath))

            val cli = XaeBridgeProcessManager.buildPowerShellCommand("powershell.exe", firstPath)
            assertEquals(
                listOf(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File",
                    firstPath.toAbsolutePath().toString(),
                ),
                cli,
            )
        }
    }

    @Test
    fun `lazy-starts worker once and reuses it across ping, status, attachOrOpen, build, deploy, reloadProject, and close`(
        @TempDir tempDir: Path,
    ) {
        val startCount = AtomicInteger(0)
        val workers = CopyOnWriteArrayList<MockXaeWorkerProcess>()
        val extractedPaths = CopyOnWriteArrayList<Path>()

        val settings = TcSettingsState().apply {
            compilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH
            preferRunningXaeRot = true
            xaeDteProgId = "TcXaeShell.DTE.17.0"
        }

        val manager = XaeBridgeProcessManager(
            settingsProvider = { settings },
            scriptDirectory = tempDir,
            commandTimeoutMs = 5_000L,
            processStarter = { scriptPath ->
                extractedPaths.add(scriptPath)
                startCount.incrementAndGet()
                createStandardMockWorker().also(workers::add)
            },
        )

        // Lazy startup: nothing spawned until the first command.
        assertEquals(0, startCount.get())
        assertFalse(manager.isWorkerRunning)

        val pingResp = manager.ping()
        assertTrue(pingResp.ok)
        assertEquals("ping", pingResp.command)
        assertEquals("pong", pingResp.message)
        assertEquals(1, startCount.get())
        assertTrue(manager.isWorkerRunning)
        assertEquals(1, extractedPaths.size)
        assertTrue(Files.isRegularFile(extractedPaths.first()))

        val initialStatus = manager.status()
        assertFalse(initialStatus.connected)
        assertEquals("DISCONNECTED", initialStatus.mode)
        assertEquals(1, startCount.get())

        val solutionPath = """C:\TwinCAT\Line1\Line1.sln"""
        val plcProjPath = """C:\TwinCAT\Line1\PLC\Plc1.plcproj"""

        val attachResp = manager.attachOrOpen(solutionPath = solutionPath, preferRot = true)
        assertTrue(attachResp.ok)
        assertEquals("ROT", attachResp.data["mode"])
        assertEquals(solutionPath, attachResp.data["solutionOpen"])
        assertEquals(1, startCount.get())

        val connectedStatus = manager.status()
        assertTrue(connectedStatus.connected)
        assertEquals("ROT", connectedStatus.mode)
        assertEquals("TcXaeShell.DTE.17.0", connectedStatus.dteProgId)
        assertEquals(solutionPath, connectedStatus.solutionOpen)

        val buildLogs = CopyOnWriteArrayList<String>()
        val buildResp = manager.build(
            solutionPath = solutionPath,
            plcProjPath = plcProjPath,
            rebuild = true,
            configuration = "Release",
            platform = "TwinCAT RT (x64)",
            onLog = { buildLogs.add(it) },
        )
        assertFalse(buildResp.ok)
        assertEquals("build", buildResp.command)
        assertEquals(1, buildResp.exitCode)
        assertEquals(
            listOf(
                "Cleaning TwinCAT solution before rebuild...",
                "Building PLC 'Plc1' (Release|TwinCAT RT (x64))...",
                "Stray non-JSON diagnostic line from COM",
                "Collected 2 ErrorList items.",
            ),
            buildLogs,
        )
        assertEquals(2, buildResp.errors.size)
        assertEquals("C0046", buildResp.errors[0].code)
        assertEquals("ERROR", buildResp.errors[0].level)
        assertEquals(17, buildResp.errors[0].line)
        assertEquals(5, buildResp.errors[0].column)
        assertEquals("WARNING", buildResp.errors[1].level)
        assertEquals(1, startCount.get())

        val deployLogs = CopyOnWriteArrayList<String>()
        val deployResp = manager.deploy(
            solutionPath = solutionPath,
            action = PlcDeployAction.ACTIVATE_CONFIGURATION,
            onLog = { deployLogs.add(it) },
        )
        assertTrue(deployResp.ok)
        assertEquals("deploy", deployResp.command)
        assertEquals("ACTIVATE_CONFIGURATION", deployResp.data["action"])
        assertEquals(listOf("Activating TwinCAT target configuration..."), deployLogs)
        assertEquals(1, startCount.get())

        val reloadResp = manager.reloadProject(plcProjPath)
        assertTrue(reloadResp.ok)
        assertEquals("reload_project", reloadResp.command)
        assertEquals(plcProjPath, reloadResp.data["plcProjPath"])
        assertEquals(1, startCount.get())

        // Graceful shutdown sends quit and does not forcibly kill a cooperative worker.
        manager.close()
        manager.close() // idempotent

        val worker = workers.single()
        assertTrue(worker.quitReceived.get(), "close() must send 'quit' command to worker")
        assertFalse(worker.destroyedForcibly.get(), "Cooperative worker exiting on 'quit' should not be killed forcibly")
        assertEquals(
            listOf("ping", "status", "attach_or_open", "status", "build", "deploy", "reload_project", "quit"),
            worker.receivedCommands,
        )
        assertEquals(1, startCount.get())

        // Calls after close() fail cleanly without starting a new worker.
        val afterClose = manager.ping()
        assertFalse(afterClose.ok)
        assertEquals(XaeBridgeProcessManager.EXIT_CODE_CLOSED, afterClose.exitCode)
        assertEquals("CLOSED", manager.status().mode)
        assertEquals(1, startCount.get())
    }

    @Test
    fun `does not spawn a worker when close is called before first use`(
        @TempDir tempDir: Path,
    ) {
        val startCount = AtomicInteger(0)
        val manager = XaeBridgeProcessManager(
            scriptDirectory = tempDir,
            processStarter = {
                startCount.incrementAndGet()
                createStandardMockWorker()
            },
        )

        manager.close()
        assertEquals(0, startCount.get())
        assertFalse(manager.isWorkerRunning)
    }

    @Test
    fun `recovers automatically after idle worker exit and after mid-command worker crash`(
        @TempDir tempDir: Path,
    ) {
        val startCount = AtomicInteger(0)
        val workers = CopyOnWriteArrayList<MockXaeWorkerProcess>()

        val manager = XaeBridgeProcessManager(
            scriptDirectory = tempDir,
            commandTimeoutMs = 5_000L,
            processStarter = {
                val workerIndex = startCount.incrementAndGet()
                val worker = when (workerIndex) {
                    2 -> MockXaeWorkerProcess { req, ctx ->
                        if (req.command == "build") {
                            ctx.emitLog("Starting build on worker #2 before crash...")
                            ctx.crashNow(stderrLine = "Unhandled COMException 0x800706BA")
                        } else {
                            ctx.emitResponse(XaeBridgeResponse(ok = true, command = req.command, message = "pong-$workerIndex"))
                        }
                    }

                    else -> createStandardMockWorker(pongMessage = "pong-$workerIndex")
                }
                workers.add(worker)
                worker
            },
        )

        manager.use {
            // 1. Worker #1 handles ping, then dies unexpectedly while idle.
            val firstPing = it.ping()
            assertTrue(firstPing.ok)
            assertEquals("pong-1", firstPing.message)
            assertEquals(1, startCount.get())

            workers[0].killSilentlyWhileIdle()
            assertFalse(it.isWorkerRunning)

            // 2. Next ping transparently starts Worker #2 and succeeds.
            val secondPing = it.ping()
            assertTrue(secondPing.ok)
            assertEquals("pong-2", secondPing.message)
            assertEquals(2, startCount.get())

            // 3. Worker #2 crashes mid-build (emits log + stderr + EOF without response).
            val crashLogs = CopyOnWriteArrayList<String>()
            val crashedBuild = it.build(
                solutionPath = """C:\TwinCAT\Crash\Crash.sln""",
                onLog = { line -> crashLogs.add(line) },
            )
            assertFalse(crashedBuild.ok)
            assertEquals(XaeBridgeProcessManager.EXIT_CODE_WORKER_CRASHED, crashedBuild.exitCode)
            assertTrue(
                crashedBuild.message.contains("0x800706BA"),
                "Expected stderr crash details in error message, got: ${crashedBuild.message}",
            )
            assertEquals(listOf("Starting build on worker #2 before crash..."), crashLogs)

            // 4. Subsequent call transparently spawns Worker #3 and succeeds.
            val recoveryPing = it.ping()
            assertTrue(recoveryPing.ok)
            assertEquals("pong-3", recoveryPing.message)
            assertEquals(3, startCount.get())
        }
    }

    @Test
    fun `enforces command timeout, destroys hung worker, and recovers on next call`(
        @TempDir tempDir: Path,
    ) {
        val startCount = AtomicInteger(0)
        val workers = CopyOnWriteArrayList<MockXaeWorkerProcess>()

        val manager = XaeBridgeProcessManager(
            scriptDirectory = tempDir,
            commandTimeoutMs = 150L,
            processStarter = {
                val workerIndex = startCount.incrementAndGet()
                val worker = if (workerIndex == 1) {
                    MockXaeWorkerProcess { req, ctx ->
                        if (req.command == "build") {
                            ctx.emitLog("Hung build started...")
                            ctx.hangUntilDestroyed()
                        } else {
                            ctx.emitResponse(XaeBridgeResponse(ok = true, command = req.command, message = "ok"))
                        }
                    }
                } else {
                    createStandardMockWorker(pongMessage = "recovered-pong")
                }
                workers.add(worker)
                worker
            },
        )

        manager.use {
            val logs = CopyOnWriteArrayList<String>()
            val timedOut = it.build(
                solutionPath = """C:\TwinCAT\Hung\Hung.sln""",
                onLog = { line -> logs.add(line) },
            )

            assertFalse(timedOut.ok)
            assertEquals("build", timedOut.command)
            assertEquals(XaeBridgeProcessManager.EXIT_CODE_TIMEOUT, timedOut.exitCode)
            assertTrue(timedOut.message.contains("timed out", ignoreCase = true))
            assertEquals(listOf("Hung build started..."), logs)
            assertTrue(workers[0].destroyedForcibly.get(), "Timed-out worker must be forcibly destroyed")

            val recovered = it.ping()
            assertTrue(recovered.ok)
            assertEquals("recovered-pong", recovered.message)
            assertEquals(2, startCount.get())
        }
    }

    @Test
    fun `cancels an in-flight command from another thread and spawns fresh worker afterwards`(
        @TempDir tempDir: Path,
    ) {
        val startCount = AtomicInteger(0)
        val buildStarted = CountDownLatch(1)
        val workers = CopyOnWriteArrayList<MockXaeWorkerProcess>()

        val manager = XaeBridgeProcessManager(
            scriptDirectory = tempDir,
            commandTimeoutMs = 10_000L,
            processStarter = {
                val workerIndex = startCount.incrementAndGet()
                val worker = if (workerIndex == 1) {
                    MockXaeWorkerProcess { req, ctx ->
                        if (req.command == "build") {
                            ctx.emitLog("Long build running...")
                            buildStarted.countDown()
                            ctx.hangUntilDestroyed()
                        } else {
                            ctx.emitResponse(XaeBridgeResponse(ok = true, command = req.command, message = "ok"))
                        }
                    }
                } else {
                    createStandardMockWorker(pongMessage = "post-cancel-pong")
                }
                workers.add(worker)
                worker
            },
        )

        val callerExecutor = Executors.newSingleThreadExecutor()
        try {
            manager.use { mgr ->
                val buildFuture = callerExecutor.submit(Callable {
                    mgr.build(solutionPath = """C:\TwinCAT\Cancel\Cancel.sln""")
                })

                assertTrue(buildStarted.await(3, TimeUnit.SECONDS), "Build should have started on worker #1")
                mgr.cancelCurrentCommand()

                val cancelledResult = buildFuture.get(3, TimeUnit.SECONDS)
                assertFalse(cancelledResult.ok)
                assertEquals(XaeBridgeProcessManager.EXIT_CODE_CANCELLED, cancelledResult.exitCode)
                assertTrue(workers[0].destroyedForcibly.get(), "Cancelled worker must be destroyed")

                val nextPing = mgr.ping()
                assertTrue(nextPing.ok)
                assertEquals("post-cancel-pong", nextPing.message)
                assertEquals(2, startCount.get())
            }
        } finally {
            callerExecutor.shutdownNow()
        }
    }

    @Test
    fun `bundled twincat_xae_bridge PowerShell script is loadable from classpath and contains required automation hooks`() {
        val resourceStream = javaClass.getResourceAsStream(XaeBridgeProcessManager.SCRIPT_RESOURCE_PATH)
        assertNotNull(
            resourceStream,
            "Expected classpath resource ${XaeBridgeProcessManager.SCRIPT_RESOURCE_PATH} to be present",
        )

        val scriptContent = resourceStream!!.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertTrue(scriptContent.isNotBlank(), "Bundled PowerShell bridge script must not be empty")

        val expectedTokens = listOf(
            "GetRunningObjectTable",
            "CreateBindCtx",
            "CLSIDFromProgID",
            "GetActiveObject",
            "IOleMessageFilter",
            "CoRegisterMessageFilter",
            "WindowsPrincipal",
            "WindowsBuiltInRole",
            "OutputWindowPanes",
            "attach_or_open",
            "reload_project",
            "ACTIVATE_CONFIGURATION",
            "GENERATE_BOOT_PROJECT",
            "PLC_DOWNLOAD_START",
            "PLC_ONLINE_CHANGE",
            "RESTART_TWINCAT",
            "quit",
        )
        for (token in expectedTokens) {
            assertTrue(
                scriptContent.contains(token),
                "Expected bundled twincat_xae_bridge.ps1 to contain '$token'",
            )
        }
    }

    private fun createStandardMockWorker(pongMessage: String = "pong"): MockXaeWorkerProcess {
        var connected = false
        var mode = "DISCONNECTED"
        var dteProgId: String? = null
        var solutionOpen: String? = null

        return MockXaeWorkerProcess { req, ctx ->
            when (req.command) {
                "ping" -> ctx.emitResponse(
                    XaeBridgeResponse(
                        ok = true,
                        command = "ping",
                        message = pongMessage,
                        data = mapOf("mode" to mode),
                    ),
                )

                "status" -> ctx.emitResponse(
                    XaeBridgeResponse(
                        ok = true,
                        command = "status",
                        message = if (connected) "Connected" else "Disconnected",
                        data = buildMap {
                            put("connected", connected.toString())
                            put("mode", mode)
                            dteProgId?.let { put("dteProgId", it) }
                            solutionOpen?.let { put("solutionOpen", it) }
                        },
                    ),
                )

                "attach_or_open" -> {
                    val sln = req.params["solutionPath"]?.toString().orEmpty()
                    val preferRot = req.params["preferRot"] == true
                    val progId = req.params["dteProgId"]?.toString() ?: "TcXaeShell.DTE.17.0"
                    connected = true
                    mode = if (preferRot) "ROT" else "HEADLESS"
                    dteProgId = progId
                    solutionOpen = sln
                    ctx.emitResponse(
                        XaeBridgeResponse(
                            ok = true,
                            command = "attach_or_open",
                            message = "Attached ($mode)",
                            data = mapOf(
                                "connected" to "true",
                                "mode" to mode,
                                "dteProgId" to progId,
                                "solutionOpen" to sln,
                            ),
                        ),
                    )
                }

                "build" -> {
                    val cfg = req.params["configuration"]?.toString() ?: "Debug"
                    val plat = req.params["platform"]?.toString() ?: "TwinCAT RT (x64)"
                    if (req.params["rebuild"] == true) {
                        ctx.emitLog("Cleaning TwinCAT solution before rebuild...")
                    }
                    ctx.emitLog("Building PLC 'Plc1' ($cfg|$plat)...")
                    ctx.emitRawStdoutLine("Stray non-JSON diagnostic line from COM")
                    ctx.emitLog("Collected 2 ErrorList items.")
                    ctx.emitResponse(
                        XaeBridgeResponse(
                            ok = false,
                            command = "build",
                            message = "Build failed with 1 error and 1 warning",
                            exitCode = 1,
                            errors = listOf(
                                XaeErrorItem(
                                    level = "ERROR",
                                    code = "C0046",
                                    description = "Identifier 'xUnknown' not defined",
                                    fileName = """C:\TwinCAT\Line1\PLC\POUs\MAIN.TcPOU""",
                                    line = 17,
                                    column = 5,
                                    project = "Plc1",
                                ),
                                XaeErrorItem(
                                    level = "WARNING",
                                    code = null,
                                    description = "Implicit conversion from DINT to INT",
                                    fileName = """C:\TwinCAT\Line1\PLC\POUs\MAIN.TcPOU""",
                                    line = 22,
                                    column = 1,
                                    project = "Plc1",
                                ),
                            ),
                            data = mapOf("mode" to mode, "lastBuildInfo" to "1"),
                        ),
                    )
                }

                "deploy" -> {
                    val action = req.params["action"]?.toString().orEmpty()
                    ctx.emitLog("Activating TwinCAT target configuration...")
                    ctx.emitResponse(
                        XaeBridgeResponse(
                            ok = true,
                            command = "deploy",
                            message = "Deploy $action succeeded",
                            data = mapOf("action" to action, "mode" to mode),
                        ),
                    )
                }

                "reload_project" -> {
                    val plcProj = req.params["plcProjPath"]?.toString().orEmpty()
                    ctx.emitResponse(
                        XaeBridgeResponse(
                            ok = true,
                            command = "reload_project",
                            message = "Reloaded project",
                            data = mapOf("plcProjPath" to plcProj, "mode" to mode),
                        ),
                    )
                }

                "quit" -> {
                    ctx.emitResponse(
                        XaeBridgeResponse(
                            ok = true,
                            command = "quit",
                            message = "Shutting down",
                            data = mapOf("mode" to "DISCONNECTED"),
                        ),
                    )
                    ctx.exitCleanly()
                }

                else -> ctx.emitResponse(
                    XaeBridgeResponse(
                        ok = false,
                        command = req.command,
                        message = "Unsupported command: ${req.command}",
                        exitCode = 2,
                    ),
                )
            }
        }
    }

    private data class ParsedMockRequest(
        val command: String,
        val params: Map<String, Any?>,
    )

    private class MockWorkerContext(
        private val outWriter: BufferedWriter,
        private val errWriter: BufferedWriter,
        private val aliveFlag: AtomicBoolean,
        private val shouldStopLoop: AtomicBoolean,
        private val closeAllPipes: () -> Unit,
    ) {
        fun emitLog(message: String) {
            outWriter.write(XaeBridgeProtocol.encodeLogEvent(message))
            outWriter.newLine()
            outWriter.flush()
        }

        fun emitRawStdoutLine(line: String) {
            outWriter.write(line)
            outWriter.newLine()
            outWriter.flush()
        }

        fun emitResponse(response: XaeBridgeResponse) {
            outWriter.write(XaeBridgeProtocol.encodeResponse(response))
            outWriter.newLine()
            outWriter.flush()
        }

        fun exitCleanly() {
            shouldStopLoop.set(true)
            aliveFlag.set(false)
            closeAllPipes()
        }

        fun crashNow(stderrLine: String? = null) {
            if (!stderrLine.isNullOrEmpty()) {
                runCatching {
                    errWriter.write(stderrLine)
                    errWriter.newLine()
                    errWriter.flush()
                }
            }
            shouldStopLoop.set(true)
            aliveFlag.set(false)
            closeAllPipes()
        }

        fun hangUntilDestroyed() {
            while (aliveFlag.get() && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            shouldStopLoop.set(true)
        }
    }

    private class MockXaeWorkerProcess(
        private val handler: (ParsedMockRequest, MockWorkerContext) -> Unit,
    ) : XaeWorkerProcess {
        private val stdinPipeIn = PipedInputStream(65_536)
        private val stdinPipeOut = PipedOutputStream(stdinPipeIn)

        private val stdoutPipeIn = PipedInputStream(65_536)
        private val stdoutPipeOut = PipedOutputStream(stdoutPipeIn)

        private val stderrPipeIn = PipedInputStream(65_536)
        private val stderrPipeOut = PipedOutputStream(stderrPipeIn)

        private val aliveFlag = AtomicBoolean(true)
        private val shouldStopLoop = AtomicBoolean(false)

        val receivedCommands: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val quitReceived: AtomicBoolean = AtomicBoolean(false)
        val destroyedForcibly: AtomicBoolean = AtomicBoolean(false)

        private val workerThread: Thread = Thread(::runLoop, "mock-xae-worker").apply {
            isDaemon = true
            start()
        }

        override val stdin: OutputStream
            get() = stdinPipeOut

        override val stdout: InputStream
            get() = stdoutPipeIn

        override val stderr: InputStream
            get() = stderrPipeIn

        override val isAlive: Boolean
            get() = aliveFlag.get()

        override fun destroyForcibly() {
            destroyedForcibly.set(true)
            shouldStopLoop.set(true)
            aliveFlag.set(false)
            closeWorkerSidePipes()
            workerThread.interrupt()
        }

        fun killSilentlyWhileIdle() {
            shouldStopLoop.set(true)
            aliveFlag.set(false)
            closeWorkerSidePipes()
            workerThread.interrupt()
        }

        private fun closeWorkerSidePipes() {
            runCatching { stderrPipeOut.close() }
            runCatching { stdoutPipeOut.close() }
            runCatching { stdinPipeIn.close() }
        }

        private fun runLoop() {
            val reader = BufferedReader(InputStreamReader(stdinPipeIn, StandardCharsets.UTF_8))
            val outWriter = BufferedWriter(OutputStreamWriter(stdoutPipeOut, StandardCharsets.UTF_8))
            val errWriter = BufferedWriter(OutputStreamWriter(stderrPipeOut, StandardCharsets.UTF_8))
            val ctx = MockWorkerContext(
                outWriter = outWriter,
                errWriter = errWriter,
                aliveFlag = aliveFlag,
                shouldStopLoop = shouldStopLoop,
                closeAllPipes = ::closeWorkerSidePipes,
            )

            try {
                while (!shouldStopLoop.get() && aliveFlag.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) {
                        continue
                    }
                    val parsed = parseMockRequest(line)
                    receivedCommands.add(parsed.command)
                    if (parsed.command == "quit") {
                        quitReceived.set(true)
                    }
                    handler(parsed, ctx)
                }
            } catch (_: Exception) {
                // Expected when pipes are closed on destroy/crash/EOF.
            } finally {
                aliveFlag.set(false)
                closeWorkerSidePipes()
            }
        }

        private fun parseMockRequest(jsonLine: String): ParsedMockRequest {
            val decoded = XaeBridgeProtocol.decodeJsonValue(jsonLine)
            val root = toStringKeyedMap(decoded)
            val command = root["command"]?.toString().orEmpty()
            val params = toStringKeyedMap(root["params"])
            return ParsedMockRequest(command = command, params = params)
        }
    }

    private companion object {
        fun asStringKeyedMap(value: Any?): Map<String, Any?> {
            val raw = assertInstanceOf(Map::class.java, value)
            val result = LinkedHashMap<String, Any?>(raw.size)
            for ((k, v) in raw) {
                result[k.toString()] = v
            }
            return result
        }

        fun toStringKeyedMap(value: Any?): Map<String, Any?> {
            val raw = value as? Map<*, *> ?: return emptyMap()
            val result = LinkedHashMap<String, Any?>(raw.size)
            for ((k, v) in raw) {
                if (k != null) {
                    result[k.toString()] = v
                }
            }
            return result
        }
    }
}
