package de.podolak.tools.twincat.st.build

import com.intellij.build.events.FailureResult
import com.intellij.build.events.FileMessageEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.SkippedResult
import com.intellij.build.events.SuccessResult
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.task.BuildTask
import com.intellij.task.ModuleBuildTask
import com.intellij.task.ProjectModelBuildTask
import com.intellij.task.ProjectTask
import com.intellij.testFramework.TestApplicationManager
import com.intellij.task.TaskRunnerResults
import com.intellij.util.xmlb.XmlSerializer
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.CompilerDiagnostic
import de.podolak.tools.twincat.st.compiler.DiagnosticSeverity
import de.podolak.tools.twincat.st.compiler.MappedDiagnosticLocation
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcBuildResult
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackend
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackendRegistry
import de.podolak.tools.twincat.st.compiler.PlcDeployAction
import de.podolak.tools.twincat.st.compiler.PlcDeployResult
import de.podolak.tools.twincat.st.compiler.mock.MockCompilerBackend
import de.podolak.tools.twincat.st.editor.TcDocumentSyncApi
import de.podolak.tools.twincat.st.editor.TcSyncResult
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.lang.TcIcons
import de.podolak.tools.twincat.st.model.SourceMapSegment
import de.podolak.tools.twincat.st.model.StXmlSourceMap
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcPlcFileRef
import de.podolak.tools.twincat.st.model.TcPlcProjectInfo
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TcBuildSystemTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun initializeApplication() {
            TestApplicationManager.getInstance()
        }
    }

    // =========================================================================
    // Test Fixtures & Fakes
    // =========================================================================

    private data class TempTwinCatWorkspace(
        val rootDir: Path,
        val plcProjPath: Path,
        val solutionPath: Path,
        val fbConveyorPath: Path,
        val mainPath: Path,
        val driveStatePath: Path,
        val gvlPlantPath: Path,
        val projectInfo: TcPlcProjectInfo,
    )

    private fun readFixtureString(name: String): String {
        val resourcePath = "/fixtures/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture resource: $resourcePath")
        return stream.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }
    }

    private fun createTempTwinCatWorkspace(tempDir: Path): TempTwinCatWorkspace {
        val rootDir = tempDir.toAbsolutePath().normalize()
        val pousDir = Files.createDirectories(rootDir.resolve("POUs"))
        val dutsDir = Files.createDirectories(rootDir.resolve("DUTs"))
        val gvlsDir = Files.createDirectories(rootDir.resolve("GVLs"))

        val fbConveyorPath = pousDir.resolve("FB_Conveyor.TcPOU")
        val mainPath = pousDir.resolve("MAIN.TcPOU")
        val driveStatePath = dutsDir.resolve("ST_DriveState.TcDUT")
        val gvlPlantPath = gvlsDir.resolve("GVL_Plant.TcGVL")
        val plcProjPath = rootDir.resolve("SamplePlc.plcproj")
        val solutionPath = rootDir.resolve("SamplePlant.sln")

        Files.writeString(fbConveyorPath, readFixtureString("FB_Conveyor.TcPOU"), StandardCharsets.UTF_8)
        Files.writeString(mainPath, readFixtureString("MAIN.TcPOU"), StandardCharsets.UTF_8)
        Files.writeString(driveStatePath, readFixtureString("ST_DriveState.TcDUT"), StandardCharsets.UTF_8)
        Files.writeString(gvlPlantPath, readFixtureString("GVL_Plant.TcGVL"), StandardCharsets.UTF_8)
        Files.writeString(solutionPath, "Microsoft Visual Studio Solution File, Format Version 12.00\n", StandardCharsets.UTF_8)
        Files.writeString(
            plcProjPath,
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <Name>SamplePlc</Name>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="POUs\FB_Conveyor.TcPOU" />
                <Compile Include="POUs\MAIN.TcPOU" />
                <Compile Include="DUTs\ST_DriveState.TcDUT" />
                <Compile Include="GVLs\GVL_Plant.TcGVL" />
              </ItemGroup>
            </Project>
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val projectInfo = TcPlcProjectInfo(
            name = "SamplePlc",
            plcProjPath = plcProjPath.toString(),
            rootDir = rootDir.toString(),
            solutionPath = solutionPath.toString(),
            files = listOf(
                TcPlcFileRef("POUs/FB_Conveyor.TcPOU", fbConveyorPath.toString(), TcFileKind.POU, "POUs"),
                TcPlcFileRef("POUs/MAIN.TcPOU", mainPath.toString(), TcFileKind.POU, "POUs"),
                TcPlcFileRef("DUTs/ST_DriveState.TcDUT", driveStatePath.toString(), TcFileKind.DUT, "DUTs"),
                TcPlcFileRef("GVLs/GVL_Plant.TcGVL", gvlPlantPath.toString(), TcFileKind.GVL, "GVLs"),
            ),
            folders = listOf("POUs", "DUTs", "GVLs"),
        )

        return TempTwinCatWorkspace(
            rootDir = rootDir,
            plcProjPath = plcProjPath,
            solutionPath = solutionPath,
            fbConveyorPath = fbConveyorPath,
            mainPath = mainPath,
            driveStatePath = driveStatePath,
            gvlPlantPath = gvlPlantPath,
            projectInfo = projectInfo,
        )
    }

    private class FakeDocumentSyncApi(
        private val flushResults: List<TcSyncResult> = emptyList(),
        private val sourceMaps: Map<String, StXmlSourceMap> = emptyMap(),
        private val statuses: Map<String, TcSyncStatus> = emptyMap(),
    ) : TcDocumentSyncApi {
        val flushAllCount = AtomicInteger(0)
        val requestedSourceMapPaths = CopyOnWriteArrayList<String>()

        override fun flushAll(): List<TcSyncResult> {
            flushAllCount.incrementAndGet()
            return flushResults
        }

        override fun flushFile(backingFilePath: String): TcSyncResult =
            flushResults.firstOrNull { it.filePath.equals(backingFilePath, ignoreCase = true) }
                ?: TcSyncResult(backingFilePath, success = true, status = TcSyncStatus.CLEAN)

        override fun getSourceMap(backingFilePath: String): StXmlSourceMap? {
            requestedSourceMapPaths.add(backingFilePath)
            val norm = backingFilePath.replace('\\', '/').lowercase()
            return sourceMaps.entries.firstOrNull {
                it.key.replace('\\', '/').lowercase() == norm
            }?.value
        }

        override fun getStatus(backingFilePath: String): TcSyncStatus =
            statuses[backingFilePath] ?: TcSyncStatus.CLEAN
    }

    private class RecordingCompilerBackend(
        override val mode: CompilerBackendMode = CompilerBackendMode.MOCK,
        private val onBuild: (PlcBuildRequest, (String) -> Unit) -> PlcBuildResult,
        private val onDeploy: (PlcBuildRequest, PlcDeployAction, (String) -> Unit) -> PlcDeployResult = { _, action, emit ->
            emit("[FakeBackend] Deployed ${action.name}")
            PlcDeployResult(success = true, action = action, message = "Deployed ${action.name}")
        },
    ) : PlcCompilerBackend {
        val buildRequests = CopyOnWriteArrayList<PlcBuildRequest>()
        val deployCalls = CopyOnWriteArrayList<Pair<PlcBuildRequest, PlcDeployAction>>()
        val cancelCount = AtomicInteger(0)

        override fun isAvailable(): Boolean = true

        override fun build(request: PlcBuildRequest, onOutputLine: (String) -> Unit): PlcBuildResult {
            buildRequests.add(request)
            return onBuild(request, onOutputLine)
        }

        override fun deploy(
            request: PlcBuildRequest,
            action: PlcDeployAction,
            onOutputLine: (String) -> Unit,
        ): PlcDeployResult {
            deployCalls.add(request to action)
            return onDeploy(request, action, onOutputLine)
        }

        override fun cancelCurrentBuild() {
            cancelCount.incrementAndGet()
        }
    }

    private fun fakeProject(
        basePath: String? = "C:/Temp/SampleTwinCat",
        disposed: Boolean = false,
        withProjectService: Boolean = false,
    ): Project {
        val serviceRef = AtomicReference<TcProjectService?>()
        val proxy = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { instance, method, args ->
            when (method.name) {
                "getBasePath" -> basePath
                "getName" -> "SampleTwinCat"
                "isDisposed" -> disposed
                "getService" -> {
                    if (args?.firstOrNull() == TcProjectService::class.java) serviceRef.get() else null
                }
                "toString" -> "FakeProject($basePath, disposed=$disposed)"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                else -> null
            }
        } as Project
        if (withProjectService) {
            serviceRef.set(TcProjectService(proxy))
        }
        return proxy
    }

    private fun fakeModule(project: Project): Module =
        Proxy.newProxyInstance(
            Module::class.java.classLoader,
            arrayOf(Module::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getProject" -> project
                "getName" -> "SamplePlcModule"
                "isDisposed" -> project.isDisposed
                "toString" -> "FakeModule(${project.name})"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        } as Module

    // =========================================================================
    // 1. TcBuildEventEmitter Tests
    // =========================================================================

    @Test
    fun `TcBuildEventEmitter emits StartBuildEvent with DefaultBuildDescriptor metadata`() {
        val sink = RecordingBuildSink()
        val emitter = TcBuildEventEmitter(
            sink = sink,
            buildId = "build-42",
            clock = { 1_700_000_000_000L },
        )

        val event = emitter.startBuild(
            title = "TwinCAT 3.1 PLC Build",
            workingDir = """C:\Work\Plant""",
            message = "Starting TwinCAT build...",
        )

        assertEquals(1, sink.startEvents.size)
        assertSame(event, sink.startEvents.single())
        assertEquals("build-42", sink.records.single().buildId)
        assertEquals("build-42", event.buildDescriptor.id)
        assertEquals("TwinCAT 3.1 PLC Build", event.buildDescriptor.title)
        assertEquals("""C:\Work\Plant""", event.buildDescriptor.workingDir)
        assertEquals(1_700_000_000_000L, event.buildDescriptor.startTime)
        assertEquals("Starting TwinCAT build...", event.message)
    }

    @Test
    fun `TcBuildEventEmitter emits stdout, stderr, and system OutputBuildEvent lines with newline normalization`() {
        val sink = RecordingBuildSink()
        val emitter = TcBuildEventEmitter(sink = sink, buildId = "build-out")

        emitter.emitOutput("Compiling MAIN.TcPOU...")
        emitter.emitOutput("Already terminated\n")
        emitter.emitOutput("Fatal compiler error", isStdErr = true)
        emitter.emitSystemOutput("Build system notice")

        assertEquals(4, sink.outputEvents.size)

        assertEquals("Compiling MAIN.TcPOU...\n", sink.outputEvents[0].message)
        assertEquals(ProcessOutputType.STDOUT, sink.outputEvents[0].outputType)

        assertEquals("Already terminated\n", sink.outputEvents[1].message)
        assertEquals(ProcessOutputType.STDOUT, sink.outputEvents[1].outputType)

        assertEquals("Fatal compiler error\n", sink.outputEvents[2].message)
        assertEquals(ProcessOutputType.STDERR, sink.outputEvents[2].outputType)

        assertEquals("Build system notice\n", sink.outputEvents[3].message)
        assertEquals(ProcessOutputType.SYSTEM, sink.outputEvents[3].outputType)
    }

    @Test
    fun `TcBuildEventEmitter converts 1-based MappedDiagnosticLocation to exact 0-based FilePosition`(@TempDir tempDir: Path) {
        val sink = RecordingBuildSink()
        val emitter = TcBuildEventEmitter(sink = sink, buildId = "build-pos")
        val pouFile = tempDir.resolve("FB_Conveyor.TcPOU").toAbsolutePath().normalize()

        val mapped = MappedDiagnosticLocation(
            diagnostic = CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier 'xMissing' not defined",
                filePath = pouFile.toString(),
                objectName = "FB_Conveyor",
                memberName = "Start",
                section = XmlSectionKind.METHOD_IMPLEMENTATION,
                line = 6,
                column = 5,
                projectName = "SamplePlc",
            ),
            filePath = pouFile,
            stLine = 115,
            stColumn = 9,
            section = XmlSectionKind.METHOD_IMPLEMENTATION,
            memberName = "Start",
            mappedViaSourceMap = true,
        )

        val emitted = emitter.emitDiagnostic(mapped)
        val fileEvent = assertInstanceOf(FileMessageEvent::class.java, emitted)

        assertEquals(1, sink.fileMessageEvents.size)
        assertEquals(0, sink.projectMessageEvents.size)
        assertEquals(MessageEvent.Kind.ERROR, fileEvent.kind)
        assertEquals("C0046: Identifier 'xMissing' not defined", fileEvent.message)
        assertEquals(pouFile.toFile(), fileEvent.filePosition.file)
        assertEquals(114, fileEvent.filePosition.startLine)
        assertEquals(8, fileEvent.filePosition.startColumn)
        assertEquals(114, fileEvent.filePosition.endLine)
        assertEquals(8, fileEvent.filePosition.endColumn)
        assertTrue(fileEvent.description.orEmpty().contains("FB_Conveyor.Start"))
        assertTrue(fileEvent.description.orEmpty().contains("SamplePlc"))

        // Boundary check: 1-based line <= 1 and column <= 1 clamp cleanly to 0-based 0, 0
        val boundaryMapped = mapped.copy(stLine = 0, stColumn = 0)
        val boundaryEvent = assertInstanceOf(FileMessageEvent::class.java, emitter.emitDiagnostic(boundaryMapped))
        assertEquals(0, boundaryEvent.filePosition.startLine)
        assertEquals(0, boundaryEvent.filePosition.startColumn)
    }

    @Test
    fun `TcBuildEventEmitter emits pathless MessageEvent for project-level diagnostics and maps all severities`() {
        val sink = RecordingBuildSink()
        val emitter = TcBuildEventEmitter(sink = sink, buildId = "build-sev")

        val diagnostics = listOf(
            MappedDiagnosticLocation(
                diagnostic = CompilerDiagnostic(DiagnosticSeverity.ERROR, "TC1001", "Solution load failed"),
                filePath = null,
                stLine = 1,
                stColumn = 1,
                section = null,
                memberName = null,
                mappedViaSourceMap = false,
            ),
            MappedDiagnosticLocation(
                diagnostic = CompilerDiagnostic(DiagnosticSeverity.WARNING, "C0195", "Implicit conversion"),
                filePath = null,
                stLine = 1,
                stColumn = 1,
                section = null,
                memberName = null,
                mappedViaSourceMap = false,
            ),
            MappedDiagnosticLocation(
                diagnostic = CompilerDiagnostic(DiagnosticSeverity.INFO, null, "Compile info written"),
                filePath = null,
                stLine = 1,
                stColumn = 1,
                section = null,
                memberName = null,
                mappedViaSourceMap = false,
            ),
        )

        diagnostics.forEach { emitter.emitDiagnostic(it) }

        assertEquals(0, sink.fileMessageEvents.size)
        assertEquals(3, sink.projectMessageEvents.size)

        assertEquals(MessageEvent.Kind.ERROR, sink.projectMessageEvents[0].kind)
        assertEquals("TC1001: Solution load failed", sink.projectMessageEvents[0].message)

        assertEquals(MessageEvent.Kind.WARNING, sink.projectMessageEvents[1].kind)
        assertEquals("C0195: Implicit conversion", sink.projectMessageEvents[1].message)

        assertEquals(MessageEvent.Kind.INFO, sink.projectMessageEvents[2].kind)
        assertEquals("Compile info written", sink.projectMessageEvents[2].message)

        assertEquals(MessageEvent.Kind.ERROR, TcBuildEventEmitter.toMessageEventKind(DiagnosticSeverity.ERROR))
        assertEquals(MessageEvent.Kind.WARNING, TcBuildEventEmitter.toMessageEventKind(DiagnosticSeverity.WARNING))
        assertEquals(MessageEvent.Kind.INFO, TcBuildEventEmitter.toMessageEventKind(DiagnosticSeverity.INFO))
    }

    @Test
    fun `TcBuildEventEmitter emits SuccessResult, FailureResult, and SkippedResult finish events`() {
        val sink = RecordingBuildSink()
        var now = 1000L
        val emitter = TcBuildEventEmitter(sink = sink, buildId = "build-fin", clock = { now })

        now = 2000L
        val okEvent = emitter.finishSuccess("All good", isUpToDate = true)
        val okResult = assertInstanceOf(SuccessResult::class.java, okEvent.result)
        assertTrue(okResult.isUpToDate)
        assertEquals(2000L, okEvent.eventTime)

        now = 3000L
        val failEvent = emitter.finishFailure("Build failed", failureMessage = "2 errors")
        val failResult = assertInstanceOf(FailureResult::class.java, failEvent.result)
        assertEquals(1, failResult.failures.size)
        assertEquals("2 errors", failResult.failures.single().message)

        now = 4000L
        val cancelEvent = emitter.finishCancelled("Cancelled by user")
        assertInstanceOf(SkippedResult::class.java, cancelEvent.result)
        assertEquals("Cancelled by user", cancelEvent.message)
        assertEquals(3, sink.finishEvents.size)
    }

    // =========================================================================
    // 2. TcBuildOrchestrator & TcProjectTaskRunner Tests
    // =========================================================================

    @Test
    fun `TcBuildOrchestrator flushes clean TcDocumentSyncApi buffers, saves documents, and compiles`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val syncApi = FakeDocumentSyncApi(
            flushResults = listOf(
                TcSyncResult(ws.fbConveyorPath.toString(), success = true, status = TcSyncStatus.CLEAN),
            ),
        )
        val savedCount = AtomicInteger(0)
        val backend = RecordingCompilerBackend(
            onBuild = { req, emit ->
                emit("Compiling ${req.projectDir}...")
                PlcBuildResult(
                    success = true,
                    exitCode = 0,
                    durationMs = 15L,
                    backendMode = CompilerBackendMode.MOCK,
                    summary = "Compiled cleanly",
                )
            },
        )

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            settingsProvider = { TcSettingsState(flushStToXmlBeforeBuild = true) },
            projectInfoProvider = { ws.projectInfo },
            syncApiProvider = { syncApi },
            saveAllDocuments = { savedCount.incrementAndGet() },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))

        assertEquals(TcBuildOutcomeStatus.SUCCESS, outcome.status)
        assertEquals(TaskRunnerResults.SUCCESS, outcome.toTaskRunnerResult())
        assertEquals(1, syncApi.flushAllCount.get())
        assertEquals(1, savedCount.get())
        assertEquals(1, backend.buildRequests.size)
        assertEquals(ws.solutionPath.toString(), backend.buildRequests.single().solutionPath)
        assertEquals(ws.plcProjPath.toString(), backend.buildRequests.single().plcProjPath)
        assertEquals(1, sink.startEvents.size)
        assertEquals(1, sink.finishEvents.size)
        assertInstanceOf(SuccessResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildOrchestrator aborts build on STRUCTURAL_ERROR from TcDocumentSyncApi with clickable FileMessageEvent`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val syncApi = FakeDocumentSyncApi(
            flushResults = listOf(
                TcSyncResult(
                    filePath = ws.fbConveyorPath.toString(),
                    success = false,
                    status = TcSyncStatus.STRUCTURAL_ERROR,
                    message = "Missing END_METHOD header separator at line 42, col 7",
                ),
            ),
        )
        val savedCount = AtomicInteger(0)
        val backend = RecordingCompilerBackend(
            onBuild = { _, _ ->
                error("Compiler backend must NOT be invoked when pre-build sync reports STRUCTURAL_ERROR")
            },
        )

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            settingsProvider = { TcSettingsState(flushStToXmlBeforeBuild = true) },
            projectInfoProvider = { ws.projectInfo },
            syncApiProvider = { syncApi },
            saveAllDocuments = { savedCount.incrementAndGet() },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))

        assertEquals(TcBuildOutcomeStatus.FAILURE, outcome.status)
        assertEquals(TaskRunnerResults.FAILURE, outcome.toTaskRunnerResult())
        assertNull(outcome.buildResult)
        assertEquals(0, backend.buildRequests.size)
        assertEquals(0, savedCount.get())
        assertEquals(1, syncApi.flushAllCount.get())

        assertEquals(1, sink.fileMessageEvents.size)
        val syncEvent = sink.fileMessageEvents.single()
        assertEquals(MessageEvent.Kind.ERROR, syncEvent.kind)
        assertEquals(TcBuildEventEmitter.SYNC_DIAGNOSTIC_GROUP, syncEvent.group)
        assertTrue(syncEvent.message.contains("TC_SYNC_STRUCTURAL_ERROR"))
        assertTrue(syncEvent.message.contains("Missing END_METHOD"))
        assertEquals(ws.fbConveyorPath.toFile(), syncEvent.filePosition.file)
        assertEquals(41, syncEvent.filePosition.startLine)
        assertEquals(6, syncEvent.filePosition.startColumn)

        assertEquals(1, sink.finishEvents.size)
        assertInstanceOf(FailureResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildOrchestrator skips pre-build flush and save when flushStToXmlBeforeBuild is disabled`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val syncApi = FakeDocumentSyncApi(
            flushResults = listOf(
                TcSyncResult(
                    filePath = ws.fbConveyorPath.toString(),
                    success = false,
                    status = TcSyncStatus.STRUCTURAL_ERROR,
                    message = "Should not be invoked when disabled",
                ),
            ),
        )
        val savedCount = AtomicInteger(0)

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { MockCompilerBackend() },
            settingsProvider = { TcSettingsState(flushStToXmlBeforeBuild = false) },
            projectInfoProvider = { ws.projectInfo },
            syncApiProvider = { syncApi },
            saveAllDocuments = { savedCount.incrementAndGet() },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))

        assertEquals(TcBuildOutcomeStatus.SUCCESS, outcome.status)
        assertEquals(0, syncApi.flushAllCount.get())
        assertEquals(0, savedCount.get())
    }

    @Test
    fun `TcBuildOrchestrator runs full MockCompilerBackend build on real TwinCAT fixtures with zero errors`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val streamedLines = mutableListOf<String>()

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { MockCompilerBackend() },
            settingsProvider = { TcSettingsState() },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(
            request = PlcBuildRequest(
                projectDir = ws.rootDir.toString(),
                plcProjPath = ws.plcProjPath.toString(),
            ),
            onOutputLine = { streamedLines.add(it) },
        )

        assertEquals(TcBuildOutcomeStatus.SUCCESS, outcome.status)
        assertTrue(outcome.isSuccess)
        assertFalse(outcome.hasErrors)
        assertNotNull(outcome.buildResult)
        assertTrue(outcome.buildResult!!.success)
        assertEquals(0, outcome.mappedDiagnostics.size)
        assertEquals(0, sink.fileMessageEvents.size)
        assertEquals(1, sink.startEvents.size)
        assertTrue(sink.outputEvents.isNotEmpty())
        assertTrue(streamedLines.any { it.contains("FB_Conveyor.TcPOU") })
        assertEquals(1, sink.finishEvents.size)
        assertInstanceOf(SuccessResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildSyncBridge resolves registered TcDocumentSyncApi for clean flush and STRUCTURAL_ERROR abort`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val project = fakeProject(basePath = ws.rootDir.toString())
        val disposedProject = fakeProject(basePath = ws.rootDir.toString(), disposed = true)

        val cleanSyncApi = FakeDocumentSyncApi(
            flushResults = listOf(TcSyncResult(ws.fbConveyorPath.toString(), success = true, status = TcSyncStatus.CLEAN)),
        )
        val errorSyncApi = FakeDocumentSyncApi(
            flushResults = listOf(
                TcSyncResult(
                    filePath = ws.mainPath.toString(),
                    success = false,
                    status = TcSyncStatus.STRUCTURAL_ERROR,
                    message = "Missing END_PROGRAM at line 12, col 3",
                ),
            ),
        )

        var activeSyncApi: TcDocumentSyncApi? = cleanSyncApi
        TcBuildSyncBridge.registerProvider { activeSyncApi }
        try {
            assertSame(cleanSyncApi, TcBuildSyncBridge.resolve(project))
            assertNull(TcBuildSyncBridge.resolve(disposedProject))

            val backend = RecordingCompilerBackend(
                onBuild = { _, _ ->
                    PlcBuildResult(success = true, exitCode = 0, durationMs = 5L, backendMode = CompilerBackendMode.MOCK)
                },
            )
            val sink = RecordingBuildSink()
            val orchestrator = TcBuildOrchestrator(
                backendProvider = { backend },
                settingsProvider = { TcSettingsState(flushStToXmlBeforeBuild = true) },
                projectInfoProvider = { ws.projectInfo },
                syncApiProvider = { TcBuildSyncBridge.resolve(project) },
                buildSinkFactory = { sink },
            )

            val cleanOutcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))
            assertEquals(TcBuildOutcomeStatus.SUCCESS, cleanOutcome.status)
            assertEquals(1, cleanSyncApi.flushAllCount.get())
            assertEquals(1, backend.buildRequests.size)

            activeSyncApi = errorSyncApi
            sink.clear()
            val errorOutcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))
            assertEquals(TcBuildOutcomeStatus.FAILURE, errorOutcome.status)
            assertNull(errorOutcome.buildResult)
            assertEquals(1, errorSyncApi.flushAllCount.get())
            assertEquals(1, backend.buildRequests.size, "Backend must not be invoked again on STRUCTURAL_ERROR")
            assertEquals(1, sink.fileMessageEvents.size)
            assertEquals(11, sink.fileMessageEvents.single().filePosition.startLine)
            assertEquals(2, sink.fileMessageEvents.single().filePosition.startColumn)
        } finally {
            TcBuildSyncBridge.registerProvider(null)
        }
    }

    @Test
    fun `TcBuildOrchestrator runs successful build via PlcCompilerBackendRegistry and MockCompilerBackend`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val mockBackend = MockCompilerBackend()
        val registry = PlcCompilerBackendRegistry.createForTesting(
            settingsProvider = { TcSettingsState(compilerBackendMode = CompilerBackendMode.MOCK) },
            mockBackend = mockBackend,
        )

        try {
            val orchestrator = TcBuildOrchestrator(
                backendProvider = { registry.getActiveBackend() },
                settingsProvider = { TcSettingsState(compilerBackendMode = CompilerBackendMode.MOCK) },
                projectInfoProvider = { ws.projectInfo },
                buildSinkFactory = { sink },
            )

            val outcome = orchestrator.executeBuild(
                PlcBuildRequest(
                    projectDir = ws.rootDir.toString(),
                    plcProjPath = ws.plcProjPath.toString(),
                ),
            )

            assertEquals(TcBuildOutcomeStatus.SUCCESS, outcome.status)
            assertNotNull(outcome.buildResult)
            assertEquals(CompilerBackendMode.MOCK, outcome.buildResult!!.backendMode)
            assertTrue(outcome.buildResult!!.success)
            assertEquals(1, sink.startEvents.size)
            assertEquals(1, sink.finishEvents.size)
            assertInstanceOf(SuccessResult::class.java, sink.finishEvents.single().result)
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun `TcBuildOrchestrator maps injected MOCK_ERROR C0046 in FB_Conveyor Start method to exact 0-based ST FilePosition`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val originalXml = Files.readString(ws.fbConveyorPath, StandardCharsets.UTF_8)
        val markerComment = "    // MOCK_ERROR C0046: Identifier 'xUnknownAxis' not defined"
        val anchor = "TargetSpeed := fRequestedSpeed;"
        assertTrue(originalXml.contains(anchor), "Fixture FB_Conveyor.TcPOU must contain Start method anchor")

        val modifiedXml = originalXml.replace(anchor, "$markerComment\n$anchor")
        Files.writeString(ws.fbConveyorPath, modifiedXml, StandardCharsets.UTF_8)

        // Compute the ground-truth 1-based ST line & column directly from TcStProjector
        val projection = TcStProjector.project(TcXmlParser.parseFile(ws.fbConveyorPath))
        val stLines = projection.stText.split('\n')
        val expectedOneBasedLine = stLines.indexOfFirst { it.contains("MOCK_ERROR C0046") } + 1
        assertTrue(expectedOneBasedLine > 50, "Expected Start method ST line to be well past top-level POU sections")
        val expectedOneBasedColumn = stLines[expectedOneBasedLine - 1].indexOf("// MOCK_ERROR") + 1
        assertEquals(5, expectedOneBasedColumn)

        val sink = RecordingBuildSink()
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { MockCompilerBackend() },
            settingsProvider = { TcSettingsState() },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(
            request = PlcBuildRequest(
                projectDir = ws.rootDir.toString(),
                plcProjPath = ws.plcProjPath.toString(),
            ),
        )

        assertEquals(TcBuildOutcomeStatus.FAILURE, outcome.status)
        assertEquals(TaskRunnerResults.FAILURE, outcome.toTaskRunnerResult())
        assertEquals(1, outcome.mappedDiagnostics.size, "Structured diagnostic echoed in rawOutput must NOT be duplicated")

        val mapped = outcome.mappedDiagnostics.single()
        assertTrue(mapped.mappedViaSourceMap)
        assertEquals(ws.fbConveyorPath, mapped.filePath)
        assertEquals("Start", mapped.memberName)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, mapped.section)
        assertEquals(expectedOneBasedLine, mapped.stLine)
        assertEquals(expectedOneBasedColumn, mapped.stColumn)

        assertEquals(1, sink.fileMessageEvents.size)
        val event = sink.fileMessageEvents.single()
        assertEquals(MessageEvent.Kind.ERROR, event.kind)
        assertTrue(event.message.contains("C0046"))
        assertTrue(event.message.contains("Identifier 'xUnknownAxis' not defined"))
        assertEquals(ws.fbConveyorPath.toFile(), event.filePosition.file)
        assertEquals(expectedOneBasedLine - 1, event.filePosition.startLine)
        assertEquals(expectedOneBasedColumn - 1, event.filePosition.startColumn)

        assertEquals(1, sink.finishEvents.size)
        assertInstanceOf(FailureResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildOrchestrator prefers live open-editor StXmlSourceMap from TcDocumentSyncApi over disk XML`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val liveSourceMap = StXmlSourceMap(
            segments = listOf(
                SourceMapSegment(
                    section = XmlSectionKind.METHOD_IMPLEMENTATION,
                    memberName = "Start",
                    stStartLine = 250,
                    stEndLine = 265,
                    localStartLine = 1,
                ),
            ),
        )
        val syncApi = FakeDocumentSyncApi(
            flushResults = listOf(TcSyncResult(ws.fbConveyorPath.toString(), success = true, status = TcSyncStatus.CLEAN)),
            sourceMaps = mapOf(ws.fbConveyorPath.toString() to liveSourceMap),
        )
        val backend = RecordingCompilerBackend(
            onBuild = { _, _ ->
                PlcBuildResult(
                    success = false,
                    exitCode = 1,
                    durationMs = 5L,
                    backendMode = CompilerBackendMode.XAE_ROT_ATTACH,
                    diagnostics = listOf(
                        CompilerDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            code = "C0046",
                            message = "Live buffer diagnostic",
                            filePath = ws.fbConveyorPath.toString(),
                            objectName = "FB_Conveyor",
                            memberName = "Start",
                            section = XmlSectionKind.METHOD_IMPLEMENTATION,
                            line = 3,
                            column = 7,
                        ),
                    ),
                )
            },
        )
        val sink = RecordingBuildSink()
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            settingsProvider = { TcSettingsState(flushStToXmlBeforeBuild = true) },
            projectInfoProvider = { ws.projectInfo },
            syncApiProvider = { syncApi },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(PlcBuildRequest(projectDir = ws.rootDir.toString()))

        assertEquals(TcBuildOutcomeStatus.FAILURE, outcome.status)
        assertTrue(syncApi.requestedSourceMapPaths.isNotEmpty())
        val mapped = outcome.mappedDiagnostics.single()
        assertTrue(mapped.mappedViaSourceMap)
        // local line 3 with stStartLine = 250 -> 1-based ST line 252, column 7
        assertEquals(252, mapped.stLine)
        assertEquals(7, mapped.stColumn)

        val fileEvent = sink.fileMessageEvents.single()
        assertEquals(251, fileEvent.filePosition.startLine)
        assertEquals(6, fileEvent.filePosition.startColumn)
    }

    @Test
    fun `TcBuildOrchestrator merges structured diagnostics and rawOutput diagnostics without duplicates`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val structured = listOf(
            CompilerDiagnostic(
                severity = DiagnosticSeverity.ERROR,
                code = "C0046",
                message = "Identifier 'xUnknown' not defined",
                filePath = ws.fbConveyorPath.toString(),
                objectName = "FB_Conveyor",
                memberName = "Start",
                section = XmlSectionKind.METHOD_IMPLEMENTATION,
                line = 4,
                column = 5,
            ),
        )
        // rawOutput echoes the same FB_Conveyor error (without memberName) AND includes a second warning in MAIN
        val rawOutput = """
            ${ws.fbConveyorPath}(4,5): error C0046: Identifier 'xUnknown' not defined
            ${ws.mainPath}(2,1): warning C0195: Implicit conversion from DINT to INT
        """.trimIndent()

        val merged = TcBuildOrchestrator.mergeDiagnostics(structured, rawOutput)

        assertEquals(2, merged.size)
        assertEquals("C0046", merged[0].code)
        assertEquals("Start", merged[0].memberName)
        assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, merged[0].section)
        assertEquals("C0195", merged[1].code)
        assertEquals(DiagnosticSeverity.WARNING, merged[1].severity)
        assertEquals("MAIN", merged[1].objectName)
    }

    @Test
    fun `TcBuildOrchestrator propagates rebuild flag and TcProjectTaskRunner detects non-incremental BuildTask`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val backend = RecordingCompilerBackend(
            onBuild = { req, _ ->
                PlcBuildResult(
                    success = true,
                    exitCode = 0,
                    durationMs = 10L,
                    backendMode = CompilerBackendMode.MOCK,
                    summary = if (req.rebuild) "Rebuild OK" else "Build OK",
                )
            },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(
            PlcBuildRequest(projectDir = ws.rootDir.toString(), rebuild = true),
        )

        assertEquals(TcBuildOutcomeStatus.SUCCESS, outcome.status)
        assertTrue(backend.buildRequests.single().rebuild)
        assertTrue(sink.startEvents.single().buildDescriptor.title.contains("Rebuild"))

        val incrementalTask = object : BuildTask {
            override fun getPresentableName(): String = "Build"
            override fun isIncrementalBuild(): Boolean = true
        }
        val rebuildTask = object : BuildTask {
            override fun getPresentableName(): String = "Rebuild"
            override fun isIncrementalBuild(): Boolean = false
        }
        val genericTask = ProjectTask { "Generic" }

        assertFalse(TcProjectTaskRunner.isRebuildRequested(listOf(incrementalTask)))
        assertFalse(TcProjectTaskRunner.isRebuildRequested(listOf(genericTask)))
        assertTrue(TcProjectTaskRunner.isRebuildRequested(listOf(rebuildTask)))
        assertTrue(TcProjectTaskRunner.isRebuildRequested(listOf(incrementalTask, rebuildTask)))
    }

    @Test
    fun `TcBuildOrchestrator handles mid-build cancellation via TcBuildCancellationToken cleanly`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val mockBackend = MockCompilerBackend(simulatedDelayMs = 2_000L)
        val token = TcBuildCancellationToken()

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { mockBackend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcomeRef = AtomicReference<TcBuildExecutionOutcome>()
        val startedLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)

        val worker = Thread {
            startedLatch.countDown()
            outcomeRef.set(
                orchestrator.executeBuild(
                    request = PlcBuildRequest(projectDir = ws.rootDir.toString()),
                    cancellationToken = token,
                ),
            )
            doneLatch.countDown()
        }
        worker.start()

        assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
        Thread.sleep(60)
        token.cancel()
        assertTrue(doneLatch.await(5, TimeUnit.SECONDS), "Build should terminate promptly after cancellation")

        val outcome = outcomeRef.get()
        assertNotNull(outcome)
        assertEquals(TcBuildOutcomeStatus.ABORTED, outcome.status)
        assertTrue(outcome.isAborted)
        assertEquals(TaskRunnerResults.ABORTED, outcome.toTaskRunnerResult())
        assertEquals(1, sink.finishEvents.size)
        assertInstanceOf(SkippedResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildOrchestrator handles pre-start cancellation without invoking compiler backend`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val backend = RecordingCompilerBackend(
            onBuild = { _, _ -> error("Backend must not run when cancelled before start") },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcome = orchestrator.executeBuild(
            request = PlcBuildRequest(projectDir = ws.rootDir.toString()),
            isCancelled = { true },
        )

        assertEquals(TcBuildOutcomeStatus.ABORTED, outcome.status)
        assertEquals(0, backend.buildRequests.size)
        assertInstanceOf(SkippedResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcBuildOrchestrator cancellation token propagates to backend cancelCurrentBuild and returns ABORTED`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val token = TcBuildCancellationToken()
        val buildEnteredLatch = CountDownLatch(1)
        val cancelInvokedLatch = CountDownLatch(1)

        val backend = object : PlcCompilerBackend {
            override val mode: CompilerBackendMode = CompilerBackendMode.MOCK
            val cancelCount = AtomicInteger(0)

            override fun isAvailable(): Boolean = true

            override fun build(request: PlcBuildRequest, onOutputLine: (String) -> Unit): PlcBuildResult {
                onOutputLine("Compiling...")
                buildEnteredLatch.countDown()
                cancelInvokedLatch.await(5, TimeUnit.SECONDS)
                return PlcBuildResult(
                    success = false,
                    exitCode = MockCompilerBackend.EXIT_CODE_CANCELLED,
                    durationMs = 10L,
                    backendMode = mode,
                    summary = "Cancelled by token",
                )
            }

            override fun deploy(
                request: PlcBuildRequest,
                action: PlcDeployAction,
                onOutputLine: (String) -> Unit,
            ): PlcDeployResult = PlcDeployResult(success = true, action = action, message = "OK")

            override fun cancelCurrentBuild() {
                cancelCount.incrementAndGet()
                cancelInvokedLatch.countDown()
            }
        }

        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )

        val outcomeRef = AtomicReference<TcBuildExecutionOutcome>()
        val doneLatch = CountDownLatch(1)
        Thread {
            outcomeRef.set(
                orchestrator.executeBuild(
                    request = PlcBuildRequest(projectDir = ws.rootDir.toString()),
                    cancellationToken = token,
                ),
            )
            doneLatch.countDown()
        }.start()

        assertTrue(buildEnteredLatch.await(2, TimeUnit.SECONDS))
        token.cancel()
        assertTrue(doneLatch.await(5, TimeUnit.SECONDS))

        assertEquals(1, backend.cancelCount.get())
        val outcome = outcomeRef.get()
        assertNotNull(outcome)
        assertEquals(TcBuildOutcomeStatus.ABORTED, outcome.status)
        assertEquals(TaskRunnerResults.ABORTED, outcome.toTaskRunnerResult())
        assertInstanceOf(SkippedResult::class.java, sink.finishEvents.single().result)
    }

    @Test
    fun `TcProjectTaskRunner canRun checks supported task types, TwinCAT project detection, and disposed state`(@TempDir tempDir: Path) {
        val twincatDir = Files.createDirectories(tempDir.resolve("twincat_ws"))
        createTempTwinCatWorkspace(twincatDir)
        val nonTwinCatDir = Files.createDirectories(tempDir.resolve("plain_java_ws"))

        val tcProject = fakeProject(basePath = twincatDir.toString(), withProjectService = true)
        val plainProject = fakeProject(basePath = nonTwinCatDir.toString(), withProjectService = true)
        val disposedTcProject = fakeProject(basePath = twincatDir.toString(), disposed = true, withProjectService = true)

        val tcModule = fakeModule(tcProject)
        val plainModule = fakeModule(plainProject)
        val disposedModule = fakeModule(disposedTcProject)

        val buildTask = object : BuildTask {
            override fun getPresentableName(): String = "Build"
            override fun isIncrementalBuild(): Boolean = true
        }
        val moduleBuildTask = Proxy.newProxyInstance(
            ModuleBuildTask::class.java.classLoader,
            arrayOf(ModuleBuildTask::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getModule" -> tcModule
                "isIncrementalBuild" -> true
                "getPresentableName" -> "Module Build"
                else -> null
            }
        } as ModuleBuildTask
        val plainModuleBuildTask = Proxy.newProxyInstance(
            ModuleBuildTask::class.java.classLoader,
            arrayOf(ModuleBuildTask::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getModule" -> plainModule
                "isIncrementalBuild" -> true
                "getPresentableName" -> "Plain Module Build"
                else -> null
            }
        } as ModuleBuildTask
        val disposedModuleBuildTask = Proxy.newProxyInstance(
            ModuleBuildTask::class.java.classLoader,
            arrayOf(ModuleBuildTask::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getModule" -> disposedModule
                "isIncrementalBuild" -> true
                "getPresentableName" -> "Disposed Module Build"
                else -> null
            }
        } as ModuleBuildTask
        val projectModelBuildTask = Proxy.newProxyInstance(
            ProjectModelBuildTask::class.java.classLoader,
            arrayOf(ProjectModelBuildTask::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isIncrementalBuild" -> false
                "getPresentableName" -> "Project Model Rebuild"
                else -> null
            }
        } as ProjectModelBuildTask<*>
        val genericTask = ProjectTask { "NonBuildTask" }

        val runner = TcProjectTaskRunner()

        // 2-arg canRun(project, task)
        assertTrue(runner.canRun(tcProject, buildTask))
        assertTrue(runner.canRun(tcProject, moduleBuildTask))
        assertTrue(runner.canRun(tcProject, projectModelBuildTask))
        assertFalse(runner.canRun(tcProject, genericTask))
        assertFalse(runner.canRun(plainProject, buildTask))
        assertFalse(runner.canRun(plainProject, moduleBuildTask))
        assertFalse(runner.canRun(disposedTcProject, buildTask))

        // 1-arg deprecated canRun(task)
        @Suppress("DEPRECATION")
        assertTrue(runner.canRun(moduleBuildTask))
        @Suppress("DEPRECATION")
        assertFalse(runner.canRun(plainModuleBuildTask))
        @Suppress("DEPRECATION")
        assertFalse(runner.canRun(disposedModuleBuildTask))
        @Suppress("DEPRECATION")
        assertFalse(runner.canRun(buildTask))
        @Suppress("DEPRECATION")
        assertFalse(runner.canRun(genericTask))
    }

    // =========================================================================
    // 3. TcRunConfiguration, Options, Factory, Editor & Execution Pipeline Tests
    // =========================================================================

    @Test
    fun `TcRunConfigurationOptions exposes expected TwinCAT defaults and persists via XmlSerializer`() {
        val defaults = TcRunConfigurationOptions()
        assertNull(defaults.solutionPath)
        assertNull(defaults.plcProjPath)
        assertEquals("Debug", defaults.configuration)
        assertEquals("TwinCAT RT (x64)", defaults.targetPlatform)
        assertFalse(defaults.rebuildBeforeDeploy)
        assertEquals(PlcDeployAction.PLC_DOWNLOAD_START.name, defaults.deployActionName)
        assertTrue(defaults.focusAdsLogWindow)

        val customized = TcRunConfigurationOptions().apply {
            solutionPath = """C:\Work\Plant\Plant.sln"""
            plcProjPath = """C:\Work\Plant\PLC\MainPlc.plcproj"""
            configuration = "Release"
            targetPlatform = "TwinCAT RT (x86)"
            rebuildBeforeDeploy = true
            deployActionName = PlcDeployAction.PLC_ONLINE_CHANGE.name
            focusAdsLogWindow = false
        }

        val serialized = XmlSerializer.serialize(customized, customized)
        val restored = XmlSerializer.deserialize(serialized, TcRunConfigurationOptions::class.java)

        assertEquals("""C:\Work\Plant\Plant.sln""", restored.solutionPath)
        assertEquals("""C:\Work\Plant\PLC\MainPlc.plcproj""", restored.plcProjPath)
        assertEquals("Release", restored.configuration)
        assertEquals("TwinCAT RT (x86)", restored.targetPlatform)
        assertTrue(restored.rebuildBeforeDeploy)
        assertEquals(PlcDeployAction.PLC_ONLINE_CHANGE.name, restored.deployActionName)
        assertFalse(restored.focusAdsLogWindow)

        val copied = TcRunConfigurationOptions()
        copied.copyFrom(customized)
        assertEquals(customized, copied)

        // Storage round-trip for every TcRunDeployOption (NONE + all 5 PlcDeployActions)
        for (option in TcRunDeployOption.entries) {
            val perOption = TcRunConfigurationOptions().apply {
                deployActionName = option.storageValue
            }
            val xml = XmlSerializer.serialize(perOption)
            val roundTripped = XmlSerializer.deserialize(xml, TcRunConfigurationOptions::class.java)
            assertEquals(option.storageValue, roundTripped.deployActionName)
            assertEquals(option, TcRunDeployOption.fromStorageValue(roundTripped.deployActionName))
            assertEquals(option.deployAction, TcRunDeployOption.resolveDeployAction(roundTripped.deployActionName))
        }
    }

    @Test
    fun `TcRunConfigurationType and TcRunConfigurationFactory expose expected metadata and create valid template`() {
        val type = TcRunConfigurationType()
        assertEquals("TwinCatStRunConfiguration", type.id)
        assertEquals("TwinCAT 3.1 PLC", type.displayName)
        assertTrue(type.configurationTypeDescription.isNotBlank())
        assertSame(TcIcons.TC_PRG, type.icon)

        val factories = type.configurationFactories
        assertEquals(1, factories.size)
        val factory = assertInstanceOf(TcRunConfigurationFactory::class.java, factories.single())
        assertEquals(TcRunConfigurationType.ID, factory.id)
        assertEquals("TwinCAT 3.1 PLC", factory.name)
        assertEquals(TcRunConfigurationOptions::class.java, factory.optionsClass)

        val project = fakeProject("""C:\Work\Plant""")
        val config = assertInstanceOf(TcRunConfiguration::class.java, factory.createTemplateConfiguration(project))
        assertEquals("TwinCAT 3.1 PLC", config.name)
        assertEquals("Debug", config.configuration)
        assertEquals("TwinCAT RT (x64)", config.targetPlatform)
        assertFalse(config.rebuildBeforeDeploy)
        assertEquals(PlcDeployAction.PLC_DOWNLOAD_START, config.resolveDeployAction())
        assertTrue(config.focusAdsLogWindow)

        // Default configuration validates cleanly
        config.checkConfiguration()

        // Blank configuration throws RuntimeConfigurationError
        config.configuration = ""
        assertThrows(RuntimeConfigurationError::class.java) {
            config.checkConfiguration()
        }
    }

    @Test
    fun `TcRunDeployOption resolves NONE and all 5 PlcDeployAction values accurately`() {
        assertEquals(TcRunDeployOption.NONE, TcRunDeployOption.fromStorageValue("NONE"))
        assertEquals(TcRunDeployOption.NONE, TcRunDeployOption.fromStorageValue("none"))
        assertEquals(TcRunDeployOption.NONE, TcRunDeployOption.fromStorageValue(""))
        assertEquals(TcRunDeployOption.NONE, TcRunDeployOption.fromStorageValue(null))
        assertEquals(TcRunDeployOption.NONE, TcRunDeployOption.fromStorageValue("UNKNOWN_VALUE"))
        assertNull(TcRunDeployOption.resolveDeployAction("NONE"))
        assertNull(TcRunDeployOption.resolveDeployAction(null))

        val expectedLabels = mapOf(
            PlcDeployAction.ACTIVATE_CONFIGURATION to "Activate Configuration",
            PlcDeployAction.GENERATE_BOOT_PROJECT to "Generate Boot Project",
            PlcDeployAction.PLC_DOWNLOAD_START to "PLC Download & Start",
            PlcDeployAction.PLC_ONLINE_CHANGE to "PLC Online Change",
            PlcDeployAction.RESTART_TWINCAT to "Restart TwinCAT",
        )

        for ((action, expectedDisplay) in expectedLabels) {
            val resolved = TcRunDeployOption.resolveDeployAction(action.name)
            assertEquals(action, resolved)
            assertEquals(action, TcRunDeployOption.resolveDeployAction(action.name.lowercase()))
            val option = TcRunDeployOption.fromStorageValue(action.name)
            assertEquals(expectedDisplay, option.displayName)
        }

        // Verify all 6 combo box choices exist: Build Only + 5 PlcDeployAction values
        assertEquals(6, TcRunDeployOption.entries.size)
        assertEquals("Build Only", TcRunDeployOption.NONE.displayName)
    }

    @Test
    fun `TcRunConfigurationSettingsEditor resets from and applies edits to TcRunConfiguration`() {
        val type = TcRunConfigurationType()
        val factory = type.configurationFactories.single()
        val project = fakeProject("""C:\Work\Plant""")
        val config = TcRunConfiguration(project, factory, "Deploy Plant").apply {
            solutionPath = """C:\Work\Plant\Plant.sln"""
            plcProjPath = """C:\Work\Plant\PLC\SamplePlc.plcproj"""
            configuration = "Release"
            targetPlatform = "TwinCAT RT (x64)"
            rebuildBeforeDeploy = true
            deployActionName = PlcDeployAction.ACTIVATE_CONFIGURATION.name
            focusAdsLogWindow = false
        }

        val editor = assertInstanceOf(TcRunConfigurationSettingsEditor::class.java, config.configurationEditor)
        val panel = editor.component
        assertNotNull(panel)

        editor.resetFrom(config)
        assertEquals("""C:\Work\Plant\Plant.sln""", editor.solutionPathField.text)
        assertEquals("""C:\Work\Plant\PLC\SamplePlc.plcproj""", editor.plcProjPathField.text)
        assertEquals("Release", editor.configurationCombo.selectedItem)
        assertEquals("TwinCAT RT (x64)", editor.targetPlatformCombo.selectedItem)
        assertTrue(editor.rebuildCheckBox.isSelected)
        assertEquals(TcRunDeployOption.ACTIVATE_CONFIGURATION, editor.deployActionCombo.selectedItem)
        assertFalse(editor.focusAdsLogCheckBox.isSelected)

        // Mutate Swing form and apply back to a fresh TcRunConfiguration
        editor.solutionPathField.text = """D:\Line2\Line2.sln"""
        editor.plcProjPathField.text = ""
        editor.configurationCombo.selectedItem = "Debug"
        editor.targetPlatformCombo.selectedItem = "TwinCAT RT (x86)"
        editor.rebuildCheckBox.isSelected = false
        editor.deployActionCombo.selectedItem = TcRunDeployOption.NONE
        editor.focusAdsLogCheckBox.isSelected = true

        val target = TcRunConfiguration(project, factory, "Target")
        editor.applyTo(target)

        assertEquals("""D:\Line2\Line2.sln""", target.solutionPath)
        assertNull(target.plcProjPath)
        assertEquals("Debug", target.configuration)
        assertEquals("TwinCAT RT (x86)", target.targetPlatform)
        assertFalse(target.rebuildBeforeDeploy)
        assertEquals("NONE", target.deployActionName)
        assertNull(target.resolveDeployAction())
        assertTrue(target.focusAdsLogWindow)

        editor.dispose()
    }

    @Test
    fun `TcRunExecutionPipeline runs Build then Deploy then focuses ADS Log tool window on success`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val eventsOrder = mutableListOf<String>()
        val backend = RecordingCompilerBackend(
            onBuild = { req, emit ->
                eventsOrder.add("build:rebuild=${req.rebuild}")
                emit("Build OK")
                PlcBuildResult(
                    success = true,
                    exitCode = 0,
                    durationMs = 20L,
                    backendMode = CompilerBackendMode.MOCK,
                    summary = "Build OK",
                )
            },
            onDeploy = { _, action, emit ->
                eventsOrder.add("deploy:${action.name}")
                emit("Downloading PLC application...")
                PlcDeployResult(
                    success = true,
                    action = action,
                    message = "PLC downloaded and started",
                )
            },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )
        val adsFocusCount = AtomicInteger(0)
        val pipeline = TcRunExecutionPipeline(
            orchestrator = orchestrator,
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = {
                eventsOrder.add("focusAdsLog")
                adsFocusCount.incrementAndGet()
            },
        )

        val consoleLines = mutableListOf<Pair<String, Boolean>>()
        val summary = pipeline.execute(
            config = TcRunExecutionConfig(
                name = "Deploy Conveyor",
                projectDir = ws.rootDir.toString(),
                rebuildBeforeDeploy = true,
                deployActionName = PlcDeployAction.PLC_DOWNLOAD_START.name,
                focusAdsLogWindow = true,
            ),
            onConsoleOutput = { text, isErr -> consoleLines.add(text to isErr) },
        )

        assertTrue(summary.isSuccess)
        assertEquals(0, summary.exitCode)
        assertEquals(TcBuildOutcomeStatus.SUCCESS, summary.buildOutcome.status)
        assertNotNull(summary.deployResult)
        assertTrue(summary.deployResult!!.success)
        assertEquals(PlcDeployAction.PLC_DOWNLOAD_START, summary.deployResult!!.action)
        assertTrue(summary.adsLogFocused)
        assertEquals(1, adsFocusCount.get())
        assertEquals(
            listOf("build:rebuild=true", "deploy:PLC_DOWNLOAD_START", "focusAdsLog"),
            eventsOrder,
        )
        assertTrue(consoleLines.any { it.first.contains("Downloading PLC application") && !it.second })
    }

    @Test
    fun `TcRunExecutionPipeline skips deploy and ADS Log focus when build fails`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val backend = RecordingCompilerBackend(
            onBuild = { _, emit ->
                emit("Syntax error in MAIN.TcPOU")
                PlcBuildResult(
                    success = false,
                    exitCode = 1,
                    durationMs = 12L,
                    backendMode = CompilerBackendMode.MOCK,
                    diagnostics = listOf(
                        CompilerDiagnostic(
                            severity = DiagnosticSeverity.ERROR,
                            code = "C0018",
                            message = "Unclosed IF block",
                            filePath = ws.mainPath.toString(),
                            line = 5,
                            column = 1,
                        ),
                    ),
                    summary = "Build failed",
                )
            },
            onDeploy = { _, _, _ ->
                error("Deploy MUST NOT execute when build fails")
            },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )
        val adsFocusCount = AtomicInteger(0)
        val pipeline = TcRunExecutionPipeline(
            orchestrator = orchestrator,
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = { adsFocusCount.incrementAndGet() },
        )

        val consoleLines = mutableListOf<Pair<String, Boolean>>()
        val summary = pipeline.execute(
            config = TcRunExecutionConfig(
                name = "Broken Deploy",
                projectDir = ws.rootDir.toString(),
                deployActionName = PlcDeployAction.PLC_DOWNLOAD_START.name,
                focusAdsLogWindow = true,
            ),
            onConsoleOutput = { text, isErr -> consoleLines.add(text to isErr) },
        )

        assertFalse(summary.isSuccess)
        assertEquals(1, summary.exitCode)
        assertEquals(TcBuildOutcomeStatus.FAILURE, summary.buildOutcome.status)
        assertNull(summary.deployResult)
        assertEquals(0, backend.deployCalls.size)
        assertFalse(summary.adsLogFocused)
        assertEquals(0, adsFocusCount.get())
        assertTrue(consoleLines.any { it.first.contains("skipping deployment") && it.second })
    }

    @Test
    fun `TcRunExecutionPipeline build-only configuration skips deploy and ADS Log focus on success`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val backend = RecordingCompilerBackend(
            onBuild = { _, _ ->
                PlcBuildResult(
                    success = true,
                    exitCode = 0,
                    durationMs = 8L,
                    backendMode = CompilerBackendMode.MOCK,
                    summary = "Build OK",
                )
            },
            onDeploy = { _, _, _ -> error("Build-only configuration must not invoke deploy") },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )
        val adsFocusCount = AtomicInteger(0)
        val pipeline = TcRunExecutionPipeline(
            orchestrator = orchestrator,
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = { adsFocusCount.incrementAndGet() },
        )

        val summary = pipeline.execute(
            config = TcRunExecutionConfig(
                name = "Build Only",
                projectDir = ws.rootDir.toString(),
                deployActionName = TcRunConfigurationOptions.DEPLOY_ACTION_NONE,
                focusAdsLogWindow = true,
            ),
        )

        assertTrue(summary.isSuccess)
        assertEquals(0, summary.exitCode)
        assertNull(summary.deployResult)
        assertEquals(0, backend.deployCalls.size)
        assertFalse(summary.adsLogFocused)
        assertEquals(0, adsFocusCount.get())
    }

    @Test
    fun `TcRunExecutionPipeline does not focus ADS Log window when focusAdsLogWindow is false`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val backend = RecordingCompilerBackend(
            onBuild = { _, _ ->
                PlcBuildResult(success = true, exitCode = 0, durationMs = 5L, backendMode = CompilerBackendMode.MOCK)
            },
        )
        val orchestrator = TcBuildOrchestrator(
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            buildSinkFactory = { sink },
        )
        val adsFocusCount = AtomicInteger(0)
        val pipeline = TcRunExecutionPipeline(
            orchestrator = orchestrator,
            backendProvider = { backend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = { adsFocusCount.incrementAndGet() },
        )

        val summary = pipeline.execute(
            config = TcRunExecutionConfig(
                name = "No Focus Deploy",
                projectDir = ws.rootDir.toString(),
                deployActionName = PlcDeployAction.ACTIVATE_CONFIGURATION.name,
                focusAdsLogWindow = false,
            ),
        )

        assertTrue(summary.isSuccess)
        assertEquals(PlcDeployAction.ACTIVATE_CONFIGURATION, summary.deployResult?.action)
        assertFalse(summary.adsLogFocused)
        assertEquals(0, adsFocusCount.get())
    }

    @Test
    fun `TcRunExecutionPipeline aborts cleanly on cancellation during build and during deploy`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()

        // 1. Cancellation during build skips deploy and returns EXIT_CODE_ABORTED
        val buildToken = TcBuildCancellationToken()
        val buildEnteredLatch = CountDownLatch(1)
        val buildCancelledLatch = CountDownLatch(1)
        val buildCancelBackend = object : PlcCompilerBackend {
            override val mode: CompilerBackendMode = CompilerBackendMode.MOCK
            val deployCalls = AtomicInteger(0)
            val cancelCalls = AtomicInteger(0)

            override fun isAvailable(): Boolean = true

            override fun build(request: PlcBuildRequest, onOutputLine: (String) -> Unit): PlcBuildResult {
                buildEnteredLatch.countDown()
                buildCancelledLatch.await(5, TimeUnit.SECONDS)
                return PlcBuildResult(
                    success = false,
                    exitCode = MockCompilerBackend.EXIT_CODE_CANCELLED,
                    durationMs = 5L,
                    backendMode = mode,
                )
            }

            override fun deploy(request: PlcBuildRequest, action: PlcDeployAction, onOutputLine: (String) -> Unit): PlcDeployResult {
                deployCalls.incrementAndGet()
                return PlcDeployResult(success = true, action = action, message = "Should not run")
            }

            override fun cancelCurrentBuild() {
                cancelCalls.incrementAndGet()
                buildCancelledLatch.countDown()
            }
        }

        val adsFocusCount = AtomicInteger(0)
        val buildCancelPipeline = TcRunExecutionPipeline(
            orchestrator = TcBuildOrchestrator(
                backendProvider = { buildCancelBackend },
                projectInfoProvider = { ws.projectInfo },
                buildSinkFactory = { sink },
            ),
            backendProvider = { buildCancelBackend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = { adsFocusCount.incrementAndGet() },
        )

        val buildSummaryRef = AtomicReference<TcRunExecutionSummary>()
        val buildDoneLatch = CountDownLatch(1)
        Thread {
            buildSummaryRef.set(
                buildCancelPipeline.execute(
                    config = TcRunExecutionConfig(
                        name = "Cancelled Build Run",
                        projectDir = ws.rootDir.toString(),
                        deployActionName = PlcDeployAction.PLC_DOWNLOAD_START.name,
                        focusAdsLogWindow = true,
                    ),
                    cancellationToken = buildToken,
                ),
            )
            buildDoneLatch.countDown()
        }.start()

        assertTrue(buildEnteredLatch.await(2, TimeUnit.SECONDS))
        buildToken.cancel()
        assertTrue(buildDoneLatch.await(5, TimeUnit.SECONDS))

        val buildSummary = buildSummaryRef.get()
        assertNotNull(buildSummary)
        assertFalse(buildSummary.isSuccess)
        assertEquals(TcRunExecutionPipeline.EXIT_CODE_ABORTED, buildSummary.exitCode)
        assertEquals(TcBuildOutcomeStatus.ABORTED, buildSummary.buildOutcome.status)
        assertNull(buildSummary.deployResult)
        assertEquals(0, buildCancelBackend.deployCalls.get())
        assertEquals(1, buildCancelBackend.cancelCalls.get())
        assertFalse(buildSummary.adsLogFocused)
        assertEquals(0, adsFocusCount.get())

        // 2. Cancellation during deploy returns EXIT_CODE_ABORTED and skips ADS Log focus
        val deployToken = TcBuildCancellationToken()
        val deployEnteredLatch = CountDownLatch(1)
        val deployCancelledLatch = CountDownLatch(1)
        val deployCancelBackend = object : PlcCompilerBackend {
            override val mode: CompilerBackendMode = CompilerBackendMode.MOCK
            val cancelCalls = AtomicInteger(0)

            override fun isAvailable(): Boolean = true

            override fun build(request: PlcBuildRequest, onOutputLine: (String) -> Unit): PlcBuildResult =
                PlcBuildResult(success = true, exitCode = 0, durationMs = 5L, backendMode = mode)

            override fun deploy(request: PlcBuildRequest, action: PlcDeployAction, onOutputLine: (String) -> Unit): PlcDeployResult {
                deployEnteredLatch.countDown()
                deployCancelledLatch.await(5, TimeUnit.SECONDS)
                return PlcDeployResult(success = false, action = action, message = "Deploy cancelled")
            }

            override fun cancelCurrentBuild() {
                cancelCalls.incrementAndGet()
                deployCancelledLatch.countDown()
            }
        }

        val deployCancelPipeline = TcRunExecutionPipeline(
            orchestrator = TcBuildOrchestrator(
                backendProvider = { deployCancelBackend },
                projectInfoProvider = { ws.projectInfo },
                buildSinkFactory = { RecordingBuildSink() },
            ),
            backendProvider = { deployCancelBackend },
            projectInfoProvider = { ws.projectInfo },
            focusAdsLogWindow = { adsFocusCount.incrementAndGet() },
        )

        val deploySummaryRef = AtomicReference<TcRunExecutionSummary>()
        val deployDoneLatch = CountDownLatch(1)
        Thread {
            deploySummaryRef.set(
                deployCancelPipeline.execute(
                    config = TcRunExecutionConfig(
                        name = "Cancelled Deploy Run",
                        projectDir = ws.rootDir.toString(),
                        deployActionName = PlcDeployAction.RESTART_TWINCAT.name,
                        focusAdsLogWindow = true,
                    ),
                    cancellationToken = deployToken,
                ),
            )
            deployDoneLatch.countDown()
        }.start()

        assertTrue(deployEnteredLatch.await(2, TimeUnit.SECONDS))
        deployToken.cancel()
        assertTrue(deployDoneLatch.await(5, TimeUnit.SECONDS))

        val deploySummary = deploySummaryRef.get()
        assertNotNull(deploySummary)
        assertFalse(deploySummary.isSuccess)
        assertEquals(TcRunExecutionPipeline.EXIT_CODE_ABORTED, deploySummary.exitCode)
        assertEquals(TcBuildOutcomeStatus.SUCCESS, deploySummary.buildOutcome.status)
        assertTrue(deployCancelBackend.cancelCalls.get() >= 1)
        assertFalse(deploySummary.adsLogFocused)
        assertEquals(0, adsFocusCount.get())
    }

    @Test
    fun `TcRunProcessHandler streams build and deploy output to ProcessListener and terminates with exit code 0`(@TempDir tempDir: Path) {
        val ws = createTempTwinCatWorkspace(tempDir)
        val sink = RecordingBuildSink()
        val mockBackend = MockCompilerBackend()
        val adsFocused = AtomicBoolean(false)

        val config = TcRunExecutionConfig(
            name = "Mock PLC Run",
            projectDir = ws.rootDir.toString(),
            plcProjPath = ws.plcProjPath.toString(),
            deployActionName = PlcDeployAction.PLC_ONLINE_CHANGE.name,
            focusAdsLogWindow = true,
        )

        val handler = TcRunProcessHandler(
            config = config,
            pipelineFactory = {
                TcRunExecutionPipeline(
                    orchestrator = TcBuildOrchestrator(
                        backendProvider = { mockBackend },
                        projectInfoProvider = { ws.projectInfo },
                        buildSinkFactory = { sink },
                    ),
                    backendProvider = { mockBackend },
                    projectInfoProvider = { ws.projectInfo },
                    focusAdsLogWindow = { adsFocused.set(true) },
                )
            },
        )

        val outputBuffer = CopyOnWriteArrayList<String>()
        val terminatedLatch = CountDownLatch(1)
        val recordedExitCode = AtomicInteger(-999)

        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                outputBuffer.add(event.text)
            }

            override fun processTerminated(event: ProcessEvent) {
                recordedExitCode.set(event.exitCode)
                terminatedLatch.countDown()
            }
        })

        handler.startNotify()
        assertTrue(terminatedLatch.await(10, TimeUnit.SECONDS), "ProcessHandler should complete within timeout")
        assertEquals(0, recordedExitCode.get())
        assertTrue(handler.isProcessTerminated)
        assertEquals(0, handler.exitCode)
        assertTrue(adsFocused.get())
        assertNotNull(handler.lastSummary)
        assertTrue(handler.lastSummary!!.isSuccess)
        assertEquals(PlcDeployAction.PLC_ONLINE_CHANGE, handler.lastSummary!!.deployResult?.action)

        val allOutput = outputBuffer.joinToString("")
        assertTrue(allOutput.contains("[MockCompiler]"))
        assertTrue(allOutput.contains("PLC_ONLINE_CHANGE"))
    }
}
