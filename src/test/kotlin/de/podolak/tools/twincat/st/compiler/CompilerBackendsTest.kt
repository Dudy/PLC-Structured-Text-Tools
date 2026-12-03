package de.podolak.tools.twincat.st.compiler

import de.podolak.tools.twincat.st.compiler.mock.MockCompilerBackend
import de.podolak.tools.twincat.st.compiler.xae.CliExecutionResult
import de.podolak.tools.twincat.st.compiler.xae.DevenvCliFallbackBackend
import de.podolak.tools.twincat.st.compiler.xae.TwinCatXaeBridgeBackend
import de.podolak.tools.twincat.st.compiler.xae.XaeBridgeProcessManager
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.settings.ToolchainAutoDetector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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

class CompilerBackendsTest {

    // =========================================================================
    // TwinCatXaeBridgeBackend tests
    // =========================================================================

    @Test
    fun `xae backend displays native TwinCAT compiler warnings with their source location`(@TempDir tempDir: Path) {
        val nativeLine = """C:\TwinCAT Project3\POUs\MAIN.TcPOU(4) : warning: C0373: XAE warning probe"""
        val client = FakeXaeBridgeClient(
            onBuild = { _, _, _, _, _, _ ->
                XaeBridgeResponse(
                    ok = true,
                    command = "build",
                    message = "Build succeeded in 100 ms.",
                    data = mapOf("buildOutput" to "$nativeLine\r\nBuild complete -- 0 errors, 1 warnings : Ready for download"),
                )
            },
        )
        val result = TwinCatXaeBridgeBackend(client, availabilityCheck = { true }).build(
            PlcBuildRequest(projectDir = tempDir.toString(), solutionPath = tempDir.resolve("App.sln").toString(), rebuild = true),
        )

        assertTrue(result.success)
        assertTrue(result.summary.contains("(1 warning(s))"))
        assertTrue(result.rawOutput.contains(nativeLine))
        val warning = result.diagnostics.single()
        assertEquals(DiagnosticSeverity.WARNING, warning.severity)
        assertEquals("C0373", warning.code)
        assertEquals("MAIN", warning.objectName)
        assertEquals(4, warning.line)
        assertTrue(warning.isProjectedLine)
        assertEquals("XAE warning probe", warning.message)
    }

    @Test
    fun `xae backend builds in ROT attach mode, streams logs, and maps XaeErrorItems to CompilerDiagnostics`() {
        val fakeClient = FakeXaeBridgeClient(
            onBuild = { sln, plcProj, rebuild, cfg, plat, onLog ->
                onLog("Attaching to running TcXaeShell via ROT...")
                onLog("Building '$sln' ($cfg|$plat, rebuild=$rebuild, plcProj=$plcProj)...")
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
                            fileName = """C:\Work\Plant\PLC\POUs\MAIN.TcPOU""",
                            line = 19,
                            column = 5,
                            project = "Plc1",
                        ),
                        XaeErrorItem(
                            level = "WARNING",
                            code = "C0195",
                            description = "Implicit conversion from DINT to INT",
                            fileName = """C:\Work\Plant\PLC\POUs\FB_Conveyor.TcPOU""",
                            line = 42,
                            column = 12,
                            project = "Plc1",
                        ),
                        XaeErrorItem(
                            level = "INFO",
                            code = null,
                            description = "Compile info generated",
                            fileName = null,
                            line = 0,
                            column = 0,
                            project = "Plc1",
                        ),
                    ),
                    data = mapOf("mode" to "ROT"),
                )
            },
        )

        val settings = TcSettingsState().apply {
            compilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH
            buildConfiguration = "Release"
            buildTargetPlatform = "TwinCAT RT (x64)"
        }

        val backend = TwinCatXaeBridgeBackend(
            bridgeClient = fakeClient,
            settingsProvider = { settings },
            mode = CompilerBackendMode.XAE_ROT_ATTACH,
            availabilityCheck = { true },
        )

        assertTrue(backend.isAvailable())
        assertEquals(CompilerBackendMode.XAE_ROT_ATTACH, backend.mode)

        val streamed = mutableListOf<String>()
        val result = backend.build(
            request = PlcBuildRequest(
                projectDir = """C:\Work\Plant""",
                solutionPath = """C:\Work\Plant\Plant.sln""",
                plcProjPath = """C:\Work\Plant\PLC\Plc1.plcproj""",
                rebuild = true,
                configuration = "Release",
                targetPlatform = "TwinCAT RT (x64)",
            ),
            onOutputLine = { streamed.add(it) },
        )

        assertFalse(result.success)
        assertEquals(1, result.exitCode)
        assertEquals(CompilerBackendMode.XAE_ROT_ATTACH, result.backendMode)
        assertTrue(result.durationMs >= 0L)
        assertEquals("Build failed with 1 error and 1 warning", result.summary)
        assertTrue(streamed.any { it.contains("Attaching to running TcXaeShell via ROT") })
        assertTrue(result.rawOutput.contains("Attaching to running TcXaeShell via ROT"))

        assertEquals(3, result.diagnostics.size)

        val err = result.diagnostics[0]
        assertEquals(DiagnosticSeverity.ERROR, err.severity)
        assertEquals("C0046", err.code)
        assertEquals("Identifier 'xUnknown' not defined", err.message)
        assertEquals("""C:\Work\Plant\PLC\POUs\MAIN.TcPOU""", err.filePath)
        assertEquals("MAIN", err.objectName)
        assertEquals(19, err.line)
        assertEquals(5, err.column)
        assertEquals("Plc1", err.projectName)

        val warn = result.diagnostics[1]
        assertEquals(DiagnosticSeverity.WARNING, warn.severity)
        assertEquals("C0195", warn.code)
        assertEquals("FB_Conveyor", warn.objectName)
        assertEquals(42, warn.line)
        assertEquals(12, warn.column)

        val info = result.diagnostics[2]
        assertEquals(DiagnosticSeverity.INFO, info.severity)
        assertNull(info.code)
        assertNull(info.line)
        assertNull(info.column)
        assertEquals("Plc1", info.projectName)

        assertEquals(1, fakeClient.buildCalls.size)
        assertTrue(fakeClient.buildCalls.single().rebuild)
        assertEquals("Release", fakeClient.buildCalls.single().configuration)
    }

    @Test
    fun `xae backend supports XAE_HEADLESS mode and rejects non-XAE modes`() {
        val fakeClient = FakeXaeBridgeClient(
            onBuild = { _, _, _, _, _, onLog ->
                onLog("Building inside headless TcXaeShell.DTE.17.0...")
                XaeBridgeResponse(
                    ok = true,
                    command = "build",
                    message = "Headless build succeeded",
                    exitCode = 0,
                    data = mapOf("mode" to "HEADLESS"),
                )
            },
        )

        val headlessBackend = TwinCatXaeBridgeBackend(
            bridgeClient = fakeClient,
            mode = CompilerBackendMode.XAE_HEADLESS,
            availabilityCheck = { true },
        )

        val result = headlessBackend.build(
            PlcBuildRequest(
                projectDir = """C:\Work\Headless""",
                solutionPath = """C:\Work\Headless\Headless.sln""",
            ),
        )

        assertTrue(result.success)
        assertEquals(0, result.exitCode)
        assertEquals(CompilerBackendMode.XAE_HEADLESS, result.backendMode)
        assertTrue(result.diagnostics.isEmpty())
        assertTrue(result.rawOutput.contains("[XAE][HEADLESS]"))

        assertThrows(IllegalArgumentException::class.java) {
            TwinCatXaeBridgeBackend(bridgeClient = fakeClient, mode = CompilerBackendMode.MOCK)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TwinCatXaeBridgeBackend(bridgeClient = fakeClient, mode = CompilerBackendMode.DEVENV_CLI)
        }
    }

    @Test
    fun `xae backend invokes reloadProject before build when reloadProjectBeforeBuild is enabled`() {
        val callSequence = mutableListOf<String>()
        val fakeClient = FakeXaeBridgeClient(
            onReload = { plcProj ->
                callSequence.add("reload:$plcProj")
                XaeBridgeResponse(
                    ok = true,
                    command = "reload_project",
                    message = "Reloaded project successfully",
                )
            },
            onBuild = { sln, _, _, _, _, _ ->
                callSequence.add("build:$sln")
                XaeBridgeResponse(ok = true, command = "build", message = "OK")
            },
        )

        val settings = TcSettingsState().apply {
            reloadProjectBeforeBuild = true
        }
        val backend = TwinCatXaeBridgeBackend(
            bridgeClient = fakeClient,
            settingsProvider = { settings },
            availabilityCheck = { true },
        )

        val logs = mutableListOf<String>()
        val result = backend.build(
            request = PlcBuildRequest(
                projectDir = """C:\Work\Line2""",
                solutionPath = """C:\Work\Line2\Line2.sln""",
                plcProjPath = """C:\Work\Line2\PLC\Plc2.plcproj""",
            ),
            onOutputLine = { logs.add(it) },
        )

        assertTrue(result.success)
        assertEquals(
            listOf(
                """reload:C:\Work\Line2\PLC\Plc2.plcproj""",
                """build:C:\Work\Line2\Line2.sln""",
            ),
            callSequence,
        )
        assertTrue(logs.any { it.contains("Reloading PLC project before build") })
        assertTrue(logs.any { it.contains("Reloaded project successfully") })
    }

    @Test
    fun `xae backend auto-discovers solution and plcproj from projectDir via TcProjectService`(
        @TempDir tempDir: Path,
    ) {
        val slnPath = tempDir.resolve("AutoLine.sln")
        val tsProjDir = tempDir.resolve("AutoLine")
        val plcDir = tsProjDir.resolve("PlcMain")
        Files.createDirectories(plcDir)

        Files.writeString(
            slnPath,
            """
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{B1E792BE-AA5F-4E3C-8C82-674BF9C0715B}") = "AutoLine", "AutoLine\AutoLine.tsproj", "{11111111-1111-1111-1111-111111111111}"
            EndProject
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            tsProjDir.resolve("AutoLine.tsproj"),
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcSmProject TcVersion="3.1.4026.0">
              <Project Name="AutoLine">
                <Plc>
                  <Project Name="PlcMain" PrjFilePath="PlcMain\PlcMain.plcproj" />
                </Plc>
              </Project>
            </TcSmProject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val plcProjPath = plcDir.resolve("PlcMain.plcproj")
        Files.writeString(
            plcProjPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>PlcMain</Name>
              </PropertyGroup>
            </Project>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val fakeClient = FakeXaeBridgeClient(
            onBuild = { _, _, _, _, _, _ ->
                XaeBridgeResponse(ok = true, command = "build", message = "Auto-discovered build OK")
            },
        )
        val backend = TwinCatXaeBridgeBackend(
            bridgeClient = fakeClient,
            availabilityCheck = { true },
        )

        val result = backend.build(PlcBuildRequest(projectDir = tempDir.toString()))

        assertTrue(result.success)
        assertEquals(1, fakeClient.buildCalls.size)
        val call = fakeClient.buildCalls.single()
        assertEquals(slnPath.toAbsolutePath().normalize().toString(), call.solutionPath)
        assertEquals(plcProjPath.toAbsolutePath().normalize().toString(), call.plcProjPath)
    }

    @Test
    fun `xae backend returns clear error diagnostic when no solution path can be resolved`(
        @TempDir emptyDir: Path,
    ) {
        val fakeClient = FakeXaeBridgeClient()
        val backend = TwinCatXaeBridgeBackend(
            bridgeClient = fakeClient,
            settingsProvider = { TcSettingsState(defaultSolutionPath = "") },
            availabilityCheck = { true },
        )

        val logs = mutableListOf<String>()
        val result = backend.build(
            request = PlcBuildRequest(projectDir = emptyDir.toString()),
            onOutputLine = { logs.add(it) },
        )

        assertFalse(result.success)
        assertEquals(TwinCatXaeBridgeBackend.EXIT_CODE_MISSING_SOLUTION, result.exitCode)
        assertEquals(0, fakeClient.buildCalls.size)
        assertEquals(1, result.diagnostics.size)
        assertEquals(DiagnosticSeverity.ERROR, result.diagnostics.single().severity)
        assertEquals(TwinCatXaeBridgeBackend.CODE_MISSING_SOLUTION, result.diagnostics.single().code)
        assertTrue(result.diagnostics.single().message.contains(".sln", ignoreCase = true))
        assertTrue(logs.any { it.contains(".sln", ignoreCase = true) })
    }

    @Test
    fun `xae backend propagates elevationWarning as WARNING on success and ERROR on UAC attach failure`() {
        val uacMsg = "Elevation mismatch: TcXaeShell (PID 4242) runs as Administrator while IntelliJ is non-elevated."

        // Case 1: Build succeeded (e.g. headless fallback), elevationWarning emitted as WARNING
        val warnClient = FakeXaeBridgeClient(
            onBuild = { _, _, _, _, _, _ ->
                XaeBridgeResponse(
                    ok = true,
                    command = "build",
                    message = "Built via headless fallback",
                    exitCode = 0,
                    data = mapOf("elevationWarning" to uacMsg),
                )
            },
        )
        val warnLogs = mutableListOf<String>()
        val warnResult = TwinCatXaeBridgeBackend(warnClient, availabilityCheck = { true }).build(
            PlcBuildRequest(projectDir = """C:\Work""", solutionPath = """C:\Work\Plant.sln"""),
            onOutputLine = { warnLogs.add(it) },
        )

        assertTrue(warnResult.success)
        assertTrue(warnLogs.any { it.contains(uacMsg) })
        val warnDiag = warnResult.diagnostics.single()
        assertEquals(DiagnosticSeverity.WARNING, warnDiag.severity)
        assertEquals(TwinCatXaeBridgeBackend.CODE_UAC_ELEVATION, warnDiag.code)
        assertEquals(uacMsg, warnDiag.message)

        // Case 2: Attach failed due to UAC mismatch -> promoted to ERROR diagnostic
        val failClient = FakeXaeBridgeClient(
            onBuild = { _, _, _, _, _, _ ->
                XaeBridgeResponse(
                    ok = false,
                    command = "build",
                    message = "Failed to attach to running ROT XAE instance due to elevation mismatch.",
                    exitCode = 1,
                    data = mapOf("elevationWarning" to uacMsg),
                )
            },
        )
        val failLogs = mutableListOf<String>()
        val failResult = TwinCatXaeBridgeBackend(failClient, availabilityCheck = { true }).build(
            PlcBuildRequest(projectDir = """C:\Work""", solutionPath = """C:\Work\Plant.sln"""),
            onOutputLine = { failLogs.add(it) },
        )

        assertFalse(failResult.success)
        assertTrue(failLogs.any { it.contains(uacMsg) })
        assertTrue(
            failResult.diagnostics.any {
                it.severity == DiagnosticSeverity.ERROR &&
                    it.code == TwinCatXaeBridgeBackend.CODE_UAC_ELEVATION &&
                    it.message == uacMsg
            },
        )
    }

    @Test
    fun `xae backend executes all five PlcDeployAction operations and streams logs`() {
        val fakeClient = FakeXaeBridgeClient(
            onDeploy = { sln, action, onLog ->
                onLog("Running ${action.name} on $sln")
                XaeBridgeResponse(
                    ok = true,
                    command = "deploy",
                    message = "Deploy ${action.name} completed",
                    data = mapOf("action" to action.name),
                )
            },
        )
        val backend = TwinCatXaeBridgeBackend(fakeClient, availabilityCheck = { true })
        val request = PlcBuildRequest(
            projectDir = """C:\Work\Plant""",
            solutionPath = """C:\Work\Plant\Plant.sln""",
        )

        for (action in PlcDeployAction.entries) {
            val logs = mutableListOf<String>()
            val deployResult = backend.deploy(request, action) { logs.add(it) }
            assertTrue(deployResult.success, "Expected deploy $action to succeed")
            assertEquals(action, deployResult.action)
            assertEquals("Deploy ${action.name} completed", deployResult.message)
            assertTrue(logs.any { it.contains("Running ${action.name}") })
            assertTrue(deployResult.rawOutput.contains(action.name))
        }

        assertEquals(PlcDeployAction.entries.toList(), fakeClient.deployCalls.map { it.second })
    }

    @Test
    fun `xae backend delegates cancelCurrentBuild to onCancel hook`() {
        val cancelInvocations = AtomicInteger(0)
        val backend = TwinCatXaeBridgeBackend(
            bridgeClient = FakeXaeBridgeClient(),
            onCancel = { cancelInvocations.incrementAndGet() },
            availabilityCheck = { true },
        )

        backend.cancelCurrentBuild()
        backend.cancelCurrentBuild()

        assertEquals(2, cancelInvocations.get())
    }

    // =========================================================================
    // DevenvCliFallbackBackend tests
    // =========================================================================

    @Test
    fun `devenv backend constructs exact Build and Rebuild command lines with configuration and platform`(
        @TempDir tempDir: Path,
    ) {
        val fakeExe = Files.writeString(tempDir.resolve("TcXaeShell.exe"), "stub", StandardCharsets.UTF_8)
        val capturedCommands = mutableListOf<List<String>>()
        val capturedWorkingDirs = mutableListOf<Path>()

        val settings = TcSettingsState().apply {
            tcXaeShellPath = fakeExe.toString()
            buildTimeoutSeconds = 120
        }

        val backend = DevenvCliFallbackBackend(
            settingsProvider = { settings },
            processExecutor = { cmd, workDir, _, onLine ->
                capturedCommands.add(cmd)
                capturedWorkingDirs.add(workDir)
                onLine("Build started...")
                CliExecutionResult(exitCode = 0, stdout = "Build succeeded.")
            },
        )

        assertTrue(backend.isAvailable())
        assertEquals(CompilerBackendMode.DEVENV_CLI, backend.mode)

        val slnPath = tempDir.resolve("Conveyor.sln").toAbsolutePath().normalize().toString()
        val buildResult = backend.build(
            PlcBuildRequest(
                projectDir = tempDir.toString(),
                solutionPath = slnPath,
                rebuild = false,
                configuration = "Debug",
                targetPlatform = "TwinCAT RT (x64)",
            ),
        )
        assertTrue(buildResult.success)
        assertEquals(0, buildResult.exitCode)

        val rebuildResult = backend.build(
            PlcBuildRequest(
                projectDir = tempDir.toString(),
                solutionPath = slnPath,
                rebuild = true,
                configuration = "Release",
                targetPlatform = "TwinCAT RT (x64)",
            ),
        )
        assertTrue(rebuildResult.success)

        assertEquals(2, capturedCommands.size)

        val buildCmd = capturedCommands[0]
        assertEquals(6, buildCmd.size)
        assertEquals(fakeExe.toAbsolutePath().normalize().toString(), buildCmd[0])
        assertEquals(slnPath, buildCmd[1])
        assertEquals("/Build", buildCmd[2])
        assertEquals("Debug|TwinCAT RT (x64)", buildCmd[3])
        assertEquals("/Out", buildCmd[4])
        assertTrue(buildCmd[5].endsWith(".log"))
        assertFalse(Files.exists(Path.of(buildCmd[5])), "Temp /Out log file should be cleaned up after build")

        val rebuildCmd = capturedCommands[1]
        assertEquals("/Rebuild", rebuildCmd[2])
        assertEquals("Release|TwinCAT RT (x64)", rebuildCmd[3])
        assertEquals(tempDir.toAbsolutePath().normalize(), capturedWorkingDirs[0])
    }

    @Test
    fun `devenv backend captures Out log file, streams lines, and parses CLI errors and warnings`(
        @TempDir tempDir: Path,
    ) {
        val fakeExe = Files.writeString(tempDir.resolve("devenv.exe"), "stub", StandardCharsets.UTF_8)
        val settings = TcSettingsState().apply { devenvPath = fakeExe.toString() }

        val backend = DevenvCliFallbackBackend(
            settingsProvider = { settings },
            processExecutor = { cmd, _, _, _ ->
                val outIndex = cmd.indexOf("/Out")
                assertTrue(outIndex >= 0 && outIndex + 1 < cmd.size)
                val outLogPath = Path.of(cmd[outIndex + 1])
                Files.writeString(
                    outLogPath,
                    """
                    1>------ Build started: Project: Plc1, Configuration: Debug TwinCAT RT (x64) ------
                    1>C:\Work\Plant\PLC\POUs\MAIN.TcPOU(25,9): error C0046: Identifier 'bMissing' not defined [C:\Work\Plant\PLC\Plc1.plcproj]
                    1>C:\Work\Plant\PLC\POUs\FB_Conveyor.TcPOU(14,3): warning C0195: Implicit conversion from LREAL to REAL
                    error : TwinCAT PLC compilation aborted
                    ========== Build: 0 succeeded, 1 failed ==========
                    """.trimIndent(),
                    StandardCharsets.UTF_8,
                )
                CliExecutionResult(exitCode = 1)
            },
        )

        val streamed = mutableListOf<String>()
        val result = backend.build(
            PlcBuildRequest(
                projectDir = tempDir.toString(),
                solutionPath = tempDir.resolve("Plant.sln").toString(),
            ),
            onOutputLine = { streamed.add(it) },
        )

        assertFalse(result.success)
        assertEquals(1, result.exitCode)
        assertEquals(CompilerBackendMode.DEVENV_CLI, result.backendMode)
        assertTrue(streamed.any { it.contains("C0046") }, "Expected /Out log lines streamed to onOutputLine")
        assertTrue(result.rawOutput.contains("TwinCAT PLC compilation aborted"))

        assertEquals(3, result.diagnostics.size)

        val err1 = result.diagnostics[0]
        assertEquals(DiagnosticSeverity.ERROR, err1.severity)
        assertEquals("C0046", err1.code)
        assertEquals("Identifier 'bMissing' not defined", err1.message)
        assertEquals("""C:\Work\Plant\PLC\POUs\MAIN.TcPOU""", err1.filePath)
        assertEquals("MAIN", err1.objectName)
        assertEquals(25, err1.line)
        assertEquals(9, err1.column)
        assertEquals("""C:\Work\Plant\PLC\Plc1.plcproj""", err1.projectName)

        val warn1 = result.diagnostics[1]
        assertEquals(DiagnosticSeverity.WARNING, warn1.severity)
        assertEquals("C0195", warn1.code)
        assertEquals("FB_Conveyor", warn1.objectName)
        assertEquals(14, warn1.line)
        assertEquals(3, warn1.column)

        val genericErr = result.diagnostics[2]
        assertEquals(DiagnosticSeverity.ERROR, genericErr.severity)
        assertNull(genericErr.code)
        assertEquals("TwinCAT PLC compilation aborted", genericErr.message)
    }

    @Test
    fun `devenv backend resolves executable precedence tcXaeShellPath over devenvPath over ToolchainAutoDetector`(
        @TempDir tempDir: Path,
    ) {
        val xaeExe = Files.writeString(tempDir.resolve("TcXaeShell.exe"), "xae", StandardCharsets.UTF_8)
        val devenvExe = Files.writeString(tempDir.resolve("devenv.exe"), "vs", StandardCharsets.UTF_8)
        val autoDetectedPath = Path.of(ToolchainAutoDetector.DEFAULT_PROGRAM_FILES)
            .resolve("""Beckhoff\TcXaeShell\Common7\IDE\TcXaeShell.exe""")
            .normalize()

        val fakeDetector = ToolchainAutoDetector(
            fileExists = { it == autoDetectedPath },
            directoryExists = { false },
            envProvider = { null },
            registryKeyExists = { _, _ -> false },
            registryStringReader = { _, _, _ -> null },
        )

        val settings = TcSettingsState().apply {
            tcXaeShellPath = xaeExe.toString()
            devenvPath = devenvExe.toString()
        }
        val backend = DevenvCliFallbackBackend(
            settingsProvider = { settings },
            toolchainDetector = fakeDetector,
        )

        // 1. tcXaeShellPath wins over devenvPath and auto-detected path
        assertEquals(xaeExe.toAbsolutePath().normalize(), backend.resolveExecutable())

        // 2. When tcXaeShellPath is empty/missing, devenvPath wins over auto-detected path
        settings.tcXaeShellPath = tempDir.resolve("missing.exe").toString()
        assertEquals(devenvExe.toAbsolutePath().normalize(), backend.resolveExecutable())

        // 3. When both are blank, falls back to ToolchainAutoDetector.resolveDevenv
        settings.tcXaeShellPath = ""
        settings.devenvPath = ""
        assertEquals(autoDetectedPath, backend.resolveExecutable())
    }

    @Test
    fun `devenv backend reports unavailable and fails cleanly when no executable exists`(
        @TempDir tempDir: Path,
    ) {
        val emptyDetector = ToolchainAutoDetector(
            fileExists = { false },
            directoryExists = { false },
            envProvider = { null },
            registryKeyExists = { _, _ -> false },
            registryStringReader = { _, _, _ -> null },
        )

        val backend = DevenvCliFallbackBackend(
            settingsProvider = { TcSettingsState(tcXaeShellPath = "", devenvPath = "") },
            toolchainDetector = emptyDetector,
        )

        assertFalse(backend.isAvailable())

        val result = backend.build(
            PlcBuildRequest(
                projectDir = tempDir.toString(),
                solutionPath = tempDir.resolve("Plant.sln").toString(),
            ),
        )

        assertFalse(result.success)
        assertEquals(DevenvCliFallbackBackend.EXIT_CODE_EXECUTABLE_NOT_FOUND, result.exitCode)
        assertEquals(1, result.diagnostics.size)
        assertEquals(DevenvCliFallbackBackend.CODE_EXECUTABLE_NOT_FOUND, result.diagnostics.single().code)
        assertTrue(result.diagnostics.single().message.contains("TcXaeShell.exe"))
        assertTrue(result.diagnostics.single().message.contains("devenv.exe"))
    }

    @Test
    fun `devenv backend reports deploy as unsupported and recommends XAE_ROT_ATTACH or XAE_HEADLESS`() {
        val backend = DevenvCliFallbackBackend()
        val request = PlcBuildRequest(projectDir = """C:\Work""", solutionPath = """C:\Work\Plant.sln""")

        for (action in PlcDeployAction.entries) {
            val logs = mutableListOf<String>()
            val result = backend.deploy(request, action) { logs.add(it) }

            assertFalse(result.success)
            assertEquals(action, result.action)
            assertTrue(result.message.contains("devenv.exe", ignoreCase = true))
            assertTrue(result.message.contains("XAE_ROT_ATTACH"))
            assertTrue(result.message.contains("XAE_HEADLESS"))
            assertEquals(1, logs.size)
        }
    }

    @Test
    fun `devenv backend cancels in-flight build via cancelCurrentBuild`(
        @TempDir tempDir: Path,
    ) {
        val fakeExe = Files.writeString(tempDir.resolve("TcXaeShell.exe"), "stub", StandardCharsets.UTF_8)
        val startedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val cancelHookCalled = AtomicBoolean(false)

        val backend = DevenvCliFallbackBackend(
            settingsProvider = { TcSettingsState(tcXaeShellPath = fakeExe.toString()) },
            processExecutor = { _, _, _, onLine ->
                onLine("Starting long devenv build...")
                startedLatch.countDown()
                releaseLatch.await(3, TimeUnit.SECONDS)
                CliExecutionResult(
                    exitCode = DevenvCliFallbackBackend.EXIT_CODE_CANCELLED,
                    cancelled = true,
                )
            },
            onCancel = {
                cancelHookCalled.set(true)
                releaseLatch.countDown()
            },
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                backend.build(
                    PlcBuildRequest(
                        projectDir = tempDir.toString(),
                        solutionPath = tempDir.resolve("Plant.sln").toString(),
                    ),
                )
            })

            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            backend.cancelCurrentBuild()

            val result = future.get(3, TimeUnit.SECONDS)
            assertTrue(cancelHookCalled.get())
            assertFalse(result.success)
            assertEquals(DevenvCliFallbackBackend.EXIT_CODE_CANCELLED, result.exitCode)
            assertTrue(result.diagnostics.any { it.code == DevenvCliFallbackBackend.CODE_CANCELLED })
        } finally {
            executor.shutdownNow()
        }
    }

    // =========================================================================
    // MockCompilerBackend tests
    // =========================================================================

    @Test
    fun `mock backend builds cleanly with zero errors across all valid TwinCAT XML fixtures`(
        @TempDir tempDir: Path,
    ) {
        val fixtures = listOf(
            "MAIN.TcPOU",
            "FB_Conveyor.TcPOU",
            "FC_ScaleValue.TcPOU",
            "ST_DriveState.TcDUT",
            "E_MachineMode.TcDUT",
            "U_RawBytes.TcDUT",
            "GVL_Plant.TcGVL",
        )
        for (fixture in fixtures) {
            copyFixtureTo(fixture, tempDir.resolve(fixture))
        }

        val backend = MockCompilerBackend()
        assertTrue(backend.isAvailable())
        assertEquals(CompilerBackendMode.MOCK, backend.mode)

        val logs = mutableListOf<String>()
        val result = backend.build(
            request = PlcBuildRequest(projectDir = tempDir.toString()),
            onOutputLine = { logs.add(it) },
        )

        assertTrue(result.success, "Expected clean build on valid fixtures, got diagnostics: ${result.diagnostics}")
        assertEquals(0, result.exitCode)
        assertEquals(CompilerBackendMode.MOCK, result.backendMode)
        assertTrue(result.diagnostics.isEmpty())
        assertTrue(logs.any { it.contains("Discovered ${fixtures.size} PLC source file(s)") })
        assertTrue(result.summary.contains("succeeded", ignoreCase = true))
    }

    @Test
    fun `mock backend detects malformed TwinCAT XML and reports C0001 error`(
        @TempDir tempDir: Path,
    ) {
        val badXmlFile = tempDir.resolve("POU_Malformed.TcPOU")
        Files.writeString(
            badXmlFile,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="POU_Malformed" Id="{11111111-1111-1111-1111-111111111111}">
                <Declaration><![CDATA[PROGRAM POU_Malformed]]></Declaration>
              <!-- missing closing POU and TcPlcObject tags -->
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val result = MockCompilerBackend().build(PlcBuildRequest(projectDir = tempDir.toString()))

        assertFalse(result.success)
        assertEquals(1, result.exitCode)
        assertEquals(1, result.diagnostics.size)
        val diag = result.diagnostics.single()
        assertEquals(DiagnosticSeverity.ERROR, diag.severity)
        assertEquals(MockCompilerBackend.CODE_XML_PARSE_ERROR, diag.code)
        assertEquals(badXmlFile.toAbsolutePath().normalize().toString(), diag.filePath)
        assertEquals("POU_Malformed", diag.objectName)
    }

    @Test
    fun `mock backend detects unclosed block comments and bad characters as C0004`(
        @TempDir tempDir: Path,
    ) {
        val file = tempDir.resolve("POU_Lexical.TcPOU")
        Files.writeString(
            file,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="POU_Lexical" Id="{99999999-8888-7777-6666-555555555555}" SpecialFunc="None">
                <Declaration><![CDATA[PROGRAM POU_Lexical
            VAR
                nVal : INT; @
            END_VAR]]></Declaration>
                <Implementation>
                  <ST><![CDATA[nVal := 1;
            (* unclosed block comment starts here
            nVal := 2;]]></ST>
                </Implementation>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val result = MockCompilerBackend().build(PlcBuildRequest(projectDir = tempDir.toString()))

        assertFalse(result.success)
        val lexicalErrors = result.diagnostics.filter { it.code == MockCompilerBackend.CODE_LEXICAL_ERROR }
        assertEquals(2, lexicalErrors.size, "Expected bad char + unclosed block comment, got: ${result.diagnostics}")

        val badCharErr = lexicalErrors[0]
        assertEquals(DiagnosticSeverity.ERROR, badCharErr.severity)
        assertEquals(XmlSectionKind.POU_DECLARATION, badCharErr.section)
        assertEquals(3, badCharErr.line)
        assertEquals(17, badCharErr.column)
        assertTrue(badCharErr.message.contains("@"))

        val unclosedCommentErr = lexicalErrors[1]
        assertEquals(DiagnosticSeverity.ERROR, unclosedCommentErr.severity)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, unclosedCommentErr.section)
        assertEquals(2, unclosedCommentErr.line)
        assertEquals(1, unclosedCommentErr.column)
        assertTrue(unclosedCommentErr.message.contains("Unclosed block comment"))
    }

    @Test
    fun `mock backend detects unbalanced IF-END_IF and VAR-END_VAR with accurate line numbers and XmlSectionKind`(
        @TempDir tempDir: Path,
    ) {
        val file = tempDir.resolve("POU_Unbalanced.TcPOU")
        Files.writeString(
            file,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="POU_Unbalanced" Id="{11111111-2222-3333-4444-555555555555}" SpecialFunc="None">
                <Declaration><![CDATA[PROGRAM POU_Unbalanced
            VAR
                nCounter : DINT;
                bFlag : BOOL;]]></Declaration>
                <Implementation>
                  <ST><![CDATA[nCounter := nCounter + 1;
            IF bFlag THEN
                nCounter := 0;]]></ST>
                </Implementation>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val result = MockCompilerBackend().build(PlcBuildRequest(projectDir = tempDir.toString()))

        assertFalse(result.success)
        assertEquals(2, result.diagnostics.size, "Expected 2 unbalanced block errors, got: ${result.diagnostics}")

        val varErr = result.diagnostics[0]
        assertEquals(DiagnosticSeverity.ERROR, varErr.severity)
        assertEquals(MockCompilerBackend.CODE_UNBALANCED_BLOCK, varErr.code)
        assertEquals(XmlSectionKind.POU_DECLARATION, varErr.section)
        assertEquals(2, varErr.line)
        assertEquals(1, varErr.column)
        assertEquals("POU_Unbalanced", varErr.objectName)
        assertTrue(varErr.message.contains("END_VAR"))

        val ifErr = result.diagnostics[1]
        assertEquals(DiagnosticSeverity.ERROR, ifErr.severity)
        assertEquals(MockCompilerBackend.CODE_UNBALANCED_BLOCK, ifErr.code)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, ifErr.section)
        assertEquals(2, ifErr.line)
        assertEquals(1, ifErr.column)
        assertEquals("POU_Unbalanced", ifErr.objectName)
        assertTrue(ifErr.message.contains("END_IF"))
    }

    @Test
    fun `mock backend detects MOCK_ERROR and MOCK_WARNING comment markers at exact lines plus injectedDiagnostics`(
        @TempDir tempDir: Path,
    ) {
        val file = tempDir.resolve("POU_Markers.TcPOU")
        Files.writeString(
            file,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="POU_Markers" Id="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}" SpecialFunc="None">
                <Declaration><![CDATA[PROGRAM POU_Markers
            VAR
                nTemp : INT; // MOCK_WARNING C0195: Implicit conversion from DINT to INT
            END_VAR]]></Declaration>
                <Implementation>
                  <ST><![CDATA[nTemp := 1;
            // MOCK_ERROR C0046: Identifier 'xMissing' not defined
            nTemp := nTemp + 1;]]></ST>
                </Implementation>
              </POU>
            </TcPlcObject>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val injected = CompilerDiagnostic(
            severity = DiagnosticSeverity.INFO,
            code = "MOCK_HOOK",
            message = "Injected scenario hook note",
        )
        val backend = MockCompilerBackend(injectedDiagnostics = listOf(injected))
        val result = backend.build(PlcBuildRequest(projectDir = tempDir.toString()))

        assertFalse(result.success)
        assertEquals(3, result.diagnostics.size)

        val warn = result.diagnostics[0]
        assertEquals(DiagnosticSeverity.WARNING, warn.severity)
        assertEquals("C0195", warn.code)
        assertEquals("Implicit conversion from DINT to INT", warn.message)
        assertEquals(XmlSectionKind.POU_DECLARATION, warn.section)
        assertEquals(3, warn.line)

        val err = result.diagnostics[1]
        assertEquals(DiagnosticSeverity.ERROR, err.severity)
        assertEquals("C0046", err.code)
        assertEquals("Identifier 'xMissing' not defined", err.message)
        assertEquals(XmlSectionKind.POU_IMPLEMENTATION, err.section)
        assertEquals(2, err.line)
        assertEquals(1, err.column)

        assertEquals(injected, result.diagnostics[2])
    }

    @Test
    fun `mock backend simulates all five PlcDeployAction operations cleanly and supports build cancellation`(
        @TempDir tempDir: Path,
    ) {
        val backend = MockCompilerBackend()
        val request = PlcBuildRequest(projectDir = tempDir.toString())

        for (action in PlcDeployAction.entries) {
            val logs = mutableListOf<String>()
            val res = backend.deploy(request, action) { logs.add(it) }
            assertTrue(res.success, "Mock deploy should succeed for $action")
            assertEquals(action, res.action)
            assertTrue(res.message.isNotBlank())
            assertTrue(logs.size >= 2, "Expected informative log lines for $action")
            assertTrue(res.rawOutput.contains(action.name))
        }

        // Cancellation during simulated delay
        val slowBackend = MockCompilerBackend(simulatedDelayMs = 2_000L)
        val startedLatch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                slowBackend.build(
                    request = PlcBuildRequest(projectDir = tempDir.toString()),
                    onOutputLine = { startedLatch.countDown() },
                )
            })
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS), "Mock build should have started")
            slowBackend.cancelCurrentBuild()

            val cancelledResult = future.get(3, TimeUnit.SECONDS)
            assertFalse(cancelledResult.success)
            assertEquals(MockCompilerBackend.EXIT_CODE_CANCELLED, cancelledResult.exitCode)
            assertTrue(cancelledResult.diagnostics.any { it.code == MockCompilerBackend.CODE_CANCELLED })
        } finally {
            executor.shutdownNow()
        }
    }

    // =========================================================================
    // PlcCompilerBackendRegistry tests
    // =========================================================================

    @Test
    fun `registry resolves exact backend for all four CompilerBackendModes and shares one XaeBridgeProcessManager`(
        @TempDir tempDir: Path,
    ) {
        val settings = TcSettingsState(compilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH)
        val sharedManager = XaeBridgeProcessManager(
            settingsProvider = { settings },
            scriptDirectory = tempDir,
        )
        val registry = PlcCompilerBackendRegistry.createForTesting(
            settingsProvider = { settings },
            xaeBridgeManager = sharedManager,
        )

        try {
            assertSame(sharedManager, registry.getXaeBridgeClient())

            for (mode in CompilerBackendMode.entries) {
                settings.compilerBackendMode = mode
                val resolved = registry.resolveBackend(allowFallback = false)
                assertEquals(mode, resolved.mode)
                assertSame(registry.getBackend(mode), resolved)
                assertSame(resolved, registry.getActiveBackend(allowFallback = false))
            }

            assertEquals(CompilerBackendMode.entries.toSet(), registry.allBackends().keys)
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun `registry fallback chain falls back from unavailable XAE to devenv CLI and finally to Mock`(
        @TempDir tempDir: Path,
    ) {
        val rotAvailable = AtomicBoolean(false)
        val headlessAvailable = AtomicBoolean(false)
        val devenvAvailable = AtomicBoolean(true)

        val settings = TcSettingsState(compilerBackendMode = CompilerBackendMode.XAE_ROT_ATTACH)
        val sharedManager = XaeBridgeProcessManager(scriptDirectory = tempDir)

        val registry = PlcCompilerBackendRegistry.createForTesting(
            settingsProvider = { settings },
            xaeBridgeManager = sharedManager,
            xaeRotBackend = StubBackend(CompilerBackendMode.XAE_ROT_ATTACH) { rotAvailable.get() },
            xaeHeadlessBackend = StubBackend(CompilerBackendMode.XAE_HEADLESS) { headlessAvailable.get() },
            devenvBackend = StubBackend(CompilerBackendMode.DEVENV_CLI) { devenvAvailable.get() },
            mockBackend = MockCompilerBackend(),
        )

        try {
            // Without fallback: always returns exact configured mode even if unavailable
            assertEquals(
                CompilerBackendMode.XAE_ROT_ATTACH,
                registry.resolveBackend(CompilerBackendMode.XAE_ROT_ATTACH, allowFallback = false).mode,
            )

            // With fallback: ROT & HEADLESS unavailable -> falls back to DEVENV_CLI
            assertEquals(
                CompilerBackendMode.DEVENV_CLI,
                registry.resolveBackend(CompilerBackendMode.XAE_ROT_ATTACH, allowFallback = true).mode,
            )

            // If HEADLESS becomes available -> ROT falls back to HEADLESS
            headlessAvailable.set(true)
            assertEquals(
                CompilerBackendMode.XAE_HEADLESS,
                registry.resolveBackend(CompilerBackendMode.XAE_ROT_ATTACH, allowFallback = true).mode,
            )

            // If all native backends are unavailable -> falls back to MOCK
            headlessAvailable.set(false)
            devenvAvailable.set(false)
            assertEquals(
                CompilerBackendMode.MOCK,
                registry.resolveBackend(CompilerBackendMode.XAE_ROT_ATTACH, allowFallback = true).mode,
            )
            assertEquals(
                CompilerBackendMode.MOCK,
                registry.resolveBackend(CompilerBackendMode.DEVENV_CLI, allowFallback = true).mode,
            )
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun `registry dispose closes shared XaeBridgeProcessManager cleanly`(
        @TempDir tempDir: Path,
    ) {
        val manager = XaeBridgeProcessManager(scriptDirectory = tempDir)
        val registry = PlcCompilerBackendRegistry.createForTesting(xaeBridgeManager = manager)

        registry.dispose()

        val statusAfterDispose = registry.getXaeBridgeClient().status()
        assertFalse(statusAfterDispose.connected)
        assertEquals("CLOSED", statusAfterDispose.mode)
        assertEquals(XaeBridgeProcessManager.EXIT_CODE_CLOSED, registry.getXaeBridgeClient().ping().exitCode)
    }

    // =========================================================================
    // Test helpers
    // =========================================================================

    private fun copyFixtureTo(fixtureName: String, destination: Path) {
        val stream = javaClass.getResourceAsStream("/fixtures/$fixtureName")
        assertNotNull(stream, "Expected test fixture /fixtures/$fixtureName on classpath")
        val bytes = stream!!.use { it.readBytes() }
        destination.parent?.let { Files.createDirectories(it) }
        Files.write(destination, bytes)
    }

    private data class RecordedBuildCall(
        val solutionPath: String,
        val plcProjPath: String?,
        val rebuild: Boolean,
        val configuration: String,
        val platform: String,
    )

    private class FakeXaeBridgeClient(
        private val onBuild: (String, String?, Boolean, String, String, (String) -> Unit) -> XaeBridgeResponse =
            { _, _, _, _, _, _ -> XaeBridgeResponse(ok = true, command = "build", message = "OK") },
        private val onDeploy: (String, PlcDeployAction, (String) -> Unit) -> XaeBridgeResponse =
            { _, action, _ -> XaeBridgeResponse(ok = true, command = "deploy", message = "Deployed ${action.name}") },
        private val onReload: (String) -> XaeBridgeResponse =
            { XaeBridgeResponse(ok = true, command = "reload_project", message = "Reloaded") },
    ) : XaeBridgeClient {

        val buildCalls = CopyOnWriteArrayList<RecordedBuildCall>()
        val deployCalls = CopyOnWriteArrayList<Pair<String, PlcDeployAction>>()
        val reloadCalls = CopyOnWriteArrayList<String>()

        override fun status(): XaeBridgeStatus = XaeBridgeStatus(connected = true, mode = "ROT")

        override fun attachOrOpen(solutionPath: String, preferRot: Boolean): XaeBridgeResponse =
            XaeBridgeResponse(ok = true, command = "attach_or_open", message = "Attached")

        override fun build(
            solutionPath: String,
            plcProjPath: String?,
            rebuild: Boolean,
            configuration: String,
            platform: String,
            onLog: (String) -> Unit,
        ): XaeBridgeResponse {
            buildCalls.add(RecordedBuildCall(solutionPath, plcProjPath, rebuild, configuration, platform))
            return onBuild(solutionPath, plcProjPath, rebuild, configuration, platform, onLog)
        }

        override fun deploy(
            solutionPath: String,
            action: PlcDeployAction,
            onLog: (String) -> Unit,
        ): XaeBridgeResponse {
            deployCalls.add(solutionPath to action)
            return onDeploy(solutionPath, action, onLog)
        }

        override fun reloadProject(plcProjPath: String): XaeBridgeResponse {
            reloadCalls.add(plcProjPath)
            return onReload(plcProjPath)
        }

        override fun close() {
            // No-op in fake client.
        }
    }

    private class StubBackend(
        override val mode: CompilerBackendMode,
        private val availableProvider: () -> Boolean,
    ) : PlcCompilerBackend {

        override fun isAvailable(): Boolean = availableProvider()

        override fun build(request: PlcBuildRequest, onOutputLine: (String) -> Unit): PlcBuildResult =
            PlcBuildResult(success = true, exitCode = 0, durationMs = 0L, backendMode = mode)

        override fun deploy(
            request: PlcBuildRequest,
            action: PlcDeployAction,
            onOutputLine: (String) -> Unit,
        ): PlcDeployResult = PlcDeployResult(success = true, action = action, message = "OK")

        override fun cancelCurrentBuild() {
            // No-op in stub backend.
        }
    }
}
