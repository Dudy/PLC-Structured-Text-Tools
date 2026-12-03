package de.podolak.tools.twincat.st.e2e

import com.intellij.build.events.MessageEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.lang.LanguageNamesValidation
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.refactoring.rename.PsiElementRenameHandler
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.ads.AdsConstants
import de.podolak.tools.twincat.st.ads.AdsLogMessage
import de.podolak.tools.twincat.st.ads.AdsLogSeverity
import de.podolak.tools.twincat.st.ads.AdsRuntimeMonitorEngine
import de.podolak.tools.twincat.st.ads.AdsState
import de.podolak.tools.twincat.st.ads.AdsTransport
import de.podolak.tools.twincat.st.ads.MockAdsRouterServer
import de.podolak.tools.twincat.st.ads.protocol.AdsTcpTransport
import de.podolak.tools.twincat.st.build.RecordingBuildSink
import de.podolak.tools.twincat.st.build.TcBuildOutcomeStatus
import de.podolak.tools.twincat.st.build.TcBuildOrchestrator
import de.podolak.tools.twincat.st.compiler.CompilerBackendMode
import de.podolak.tools.twincat.st.compiler.PlcBuildRequest
import de.podolak.tools.twincat.st.compiler.PlcCompilerBackendRegistry
import de.podolak.tools.twincat.st.compiler.mock.MockCompilerBackend
import de.podolak.tools.twincat.st.editor.TcDocumentSyncService
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.editor.TcStFileEditorProvider
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.project.TcProjectService
import de.podolak.tools.twincat.st.refactor.StNamesValidator
import de.podolak.tools.twincat.st.refactor.StRenamePsiElementProcessor
import de.podolak.tools.twincat.st.resolve.StGotoDeclarationHandler
import de.podolak.tools.twincat.st.resolve.TcResolvedSymbolElement
import de.podolak.tools.twincat.st.settings.TcSettingsState
import de.podolak.tools.twincat.st.ui.AdsLogPouLinkFilter
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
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
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end integration test exercising the complete TwinCAT 3.1 Build 4026 workflow:
 * 1. `.sln` -> `.tsproj` -> `.plcproj` discovery on a copy of `sample-twincat-project/`
 * 2. Projected ST editing, safe cross-file rename across `.TcPOU`/`.TcGVL`, and lossless XML save
 * 3. `TcBuildOrchestrator` + `MockCompilerBackend` clean build and diagnostic `StXmlSourceMap` error mapping
 * 4. `MockAdsRouterServer` + `AdsRuntimeMonitorEngine` live ADS logging + `AdsLogPouLinkFilter` link navigation
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FullWorkflowIntegrationTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val gotoHandler = StGotoDeclarationHandler()

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "FullWorkflowIntegrationTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()

        if (LanguageNamesValidation.INSTANCE.forLanguage(StLanguage) !is StNamesValidator) {
            LanguageNamesValidation.INSTANCE.addExplicitExtension(
                StLanguage,
                StNamesValidator(),
                fixture.testRootDisposable,
            )
        }
        if (RenamePsiElementProcessor.EP_NAME.extensionList.none { it is StRenamePsiElementProcessor }) {
            RenamePsiElementProcessor.EP_NAME.point.registerExtension(
                StRenamePsiElementProcessor(),
                LoadingOrder.FIRST,
                fixture.testRootDisposable,
            )
        }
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

    private fun copyDirectoryRecursively(sourceDir: Path, targetDir: Path) {
        Files.walkFileTree(
            sourceDir,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val relative = sourceDir.relativize(dir)
                    Files.createDirectories(targetDir.resolve(relative))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val relative = sourceDir.relativize(file)
                    Files.copy(file, targetDir.resolve(relative), StandardCopyOption.REPLACE_EXISTING)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun resolveTargetInProjectedEditor(
        editor: TcStFileEditor,
        snippet: String,
        needle: String,
    ): PsiElement {
        val stText = onEdt { editor.getStDocument().text }
        val baseIdx = stText.indexOf(snippet)
        assertTrue(baseIdx >= 0, "Missing snippet '$snippet' in ${editor.backingFile.name}")
        val needleIdx = snippet.indexOf(needle)
        assertTrue(needleIdx >= 0)
        val offset = baseIdx + needleIdx
        return onEdt {
            PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.getStDocument())
            ReadAction.compute<PsiElement, RuntimeException> {
                val psiFile = PsiDocumentManager.getInstance(fixture.project).getPsiFile(editor.getStDocument())!!
                val leaf = psiFile.findElementAt(offset)
                assertNotNull(leaf, "Missing leaf at offset $offset")
                val resolved = gotoHandler.getGotoDeclarationTargets(leaf, offset, editor.editor)?.firstOrNull()
                assertNotNull(resolved, "Failed to resolve '$needle' inside '${editor.backingFile.name}'")
                resolved!!
            }
        }
    }

    private fun runRenameProcessor(target: PsiElement, newName: String) {
        runOnEdt {
            PsiElementRenameHandler.rename(target, fixture.project, target, null, newName)
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue(condition(), "Timed out after ${timeoutMs}ms waiting for condition")
    }

    @Test
    fun `complete TwinCAT 4026 workflow from discovery, ST editing, rename, lossless XML save, build error mapping, to ADS log link navigation`(
        @TempDir tempDir: Path,
    ) {
        val sourceSampleRoot = Path.of("sample-twincat-project")
        assertTrue(Files.isDirectory(sourceSampleRoot), "Expected sample-twincat-project at repository root")

        val workspaceRoot = tempDir.resolve("sample-twincat-project").toAbsolutePath().normalize()
        copyDirectoryRecursively(sourceSampleRoot, workspaceRoot)

        // =====================================================================
        // Step 1: Discover .sln -> .tsproj -> .plcproj on copied sample project
        // =====================================================================
        val discovered = TcProjectService.discoverProjectsIn(workspaceRoot)
        assertEquals(1, discovered.size)
        val plcProject = discovered.single()
        assertEquals("PlcApp", plcProject.name)
        assertEquals(6, plcProject.files.size)

        val plcAppRoot = Path.of(plcProject.rootDir)
        val mainPath = plcAppRoot.resolve("POUs/MAIN.TcPOU")
        val fbPath = plcAppRoot.resolve("POUs/FB_ConveyorDrive.TcPOU")
        val gvlPath = plcAppRoot.resolve("GVLs/GVL_Plant.TcGVL")
        assertTrue(Files.isRegularFile(mainPath))
        assertTrue(Files.isRegularFile(fbPath))
        assertTrue(Files.isRegularFile(gvlPath))

        val localFs = LocalFileSystem.getInstance()
        val plcAppVf = localFs.refreshAndFindFileByNioFile(plcAppRoot)
        assertNotNull(plcAppVf, "PlcApp root must exist in LocalFileSystem")
        plcAppVf!!.refresh(false, true)

        val mainVf = requireNotNull(localFs.refreshAndFindFileByNioFile(mainPath))
        val fbVf = requireNotNull(localFs.refreshAndFindFileByNioFile(fbPath))
        val gvlVf = requireNotNull(localFs.refreshAndFindFileByNioFile(gvlPath))

        val openedEditors = mutableListOf<TcStFileEditor>()
        val symbolService = TcSymbolService.getInstance(fixture.project)
        val registeredPaths = mutableListOf<String>()

        var adsServer: MockAdsRouterServer? = null
        var adsEngine: AdsRuntimeMonitorEngine? = null

        try {
            val provider = TcStFileEditorProvider()
            val mainEditor = onEdt { provider.createEditor(fixture.project, mainVf) as TcStFileEditor }
                .also { openedEditors += it }
            val fbEditor = onEdt { provider.createEditor(fixture.project, fbVf) as TcStFileEditor }
                .also { openedEditors += it }
            val gvlEditor = onEdt { provider.createEditor(fixture.project, gvlVf) as TcStFileEditor }
                .also { openedEditors += it }

            registeredPaths += listOf(mainVf.path, fbVf.path, gvlVf.path)

            val syncService = TcDocumentSyncService.getInstance(fixture.project)
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(mainVf))
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(fbVf))
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(gvlVf))

            // =================================================================
            // Step 2: Edit projected ST, flush cleanly, and cross-file rename
            // =================================================================
            val origMainSt = onEdt { mainEditor.getStDocument().text }
            val updatedMainSt = origMainSt.replace(
                "nCycleCount := nCycleCount + 1;",
                "nCycleCount := nCycleCount + 1;\n// E2E Cycle Update",
            )
            assertTrue(updatedMainSt != origMainSt)
            runOnEdt {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    mainEditor.getStDocument().setText(updatedMainSt)
                }
            }
            assertEquals(TcSyncStatus.DIRTY, syncService.getStatus(mainVf))

            val flushResults = syncService.flushAll()
            assertTrue(flushResults.all { it.success }, "Expected all editors to flush cleanly: $flushResults")
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(mainVf))

            val mainXmlAfterEdit = Files.readString(mainPath, StandardCharsets.UTF_8)
            assertTrue(mainXmlAfterEdit.contains("// E2E Cycle Update"))
            assertTrue(mainXmlAfterEdit.contains("""ProductVersion="3.1.4026.13""""))
            assertTrue(mainXmlAfterEdit.contains("""<LineIds Name="MAIN">"""))

            // Cross-file rename of qualified GVL constant across GVL_Plant + FB_ConveyorDrive + MAIN
            val gvlConstTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(fbEditor, "GVL_Plant.fMaxConveyorSpeed", "fMaxConveyorSpeed"),
            )
            runRenameProcessor(gvlConstTarget, "fMaxLineSpeedLimit")

            assertEquals(TcSyncStatus.CLEAN, gvlEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, fbEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())

            val gvlXmlRenamed = Files.readString(gvlPath, StandardCharsets.UTF_8)
            assertTrue(gvlXmlRenamed.contains("fMaxLineSpeedLimit : LREAL := 150.0;"))
            assertFalse(gvlXmlRenamed.contains("fMaxConveyorSpeed"))
            assertTrue(gvlXmlRenamed.contains("""ProductVersion="3.1.4026.13""""))
            val reparsedGvl = assertInstanceOf(
                TcGvlModel::class.java,
                TcXmlParser.parseBytes(gvlXmlRenamed.toByteArray(StandardCharsets.UTF_8), "GVL_Plant.TcGVL"),
            )
            assertTrue(reparsedGvl.qualifiedOnly)

            val fbXmlRenamed = Files.readString(fbPath, StandardCharsets.UTF_8)
            assertTrue(fbXmlRenamed.contains("GVL_Plant.fMaxLineSpeedLimit"))
            assertFalse(fbXmlRenamed.contains("fMaxConveyorSpeed"))
            assertTrue(fbXmlRenamed.contains("""ProductVersion="3.1.4026.13""""))
            assertTrue(fbXmlRenamed.contains("""<Folder Name="Methods" """))
            assertTrue(fbXmlRenamed.contains("""<LineIds Name="FB_ConveyorDrive.Reset">"""))
            val reparsedFb = assertInstanceOf(
                TcPouModel::class.java,
                TcXmlParser.parseBytes(fbXmlRenamed.toByteArray(StandardCharsets.UTF_8), "FB_ConveyorDrive.TcPOU"),
            )
            assertEquals("FB_ConveyorDrive", reparsedFb.name)

            val mainXmlRenamed = Files.readString(mainPath, StandardCharsets.UTF_8)
            assertTrue(mainXmlRenamed.contains("GVL_Plant.fMaxLineSpeedLimit"))
            assertFalse(mainXmlRenamed.contains("fMaxConveyorSpeed"))

            // =================================================================
            // Step 3: Build via TcBuildOrchestrator + MockCompilerBackend
            // =================================================================
            val sink = RecordingBuildSink()
            val mockBackend = MockCompilerBackend()
            val registry = PlcCompilerBackendRegistry.createForTesting(
                settingsProvider = { TcSettingsState(compilerBackendMode = CompilerBackendMode.MOCK) },
                mockBackend = mockBackend,
            )
            try {
                val orchestrator = TcBuildOrchestrator(
                    backendProvider = { registry.getActiveBackend() },
                    settingsProvider = {
                        TcSettingsState(
                            compilerBackendMode = CompilerBackendMode.MOCK,
                            flushStToXmlBeforeBuild = true,
                        )
                    },
                    projectInfoProvider = { plcProject },
                    syncApiProvider = { syncService },
                    buildSinkFactory = { sink },
                )

                val cleanOutcome = orchestrator.executeBuild(
                    PlcBuildRequest(
                        projectDir = workspaceRoot.toString(),
                        plcProjPath = plcProject.plcProjPath,
                    ),
                )
                assertEquals(TcBuildOutcomeStatus.SUCCESS, cleanOutcome.status, cleanOutcome.summary)
                assertNotNull(cleanOutcome.buildResult)
                assertTrue(cleanOutcome.buildResult!!.success)
                assertEquals(1, sink.finishEvents.size)
                assertInstanceOf(SuccessResultImpl::class.java, sink.finishEvents.single().result)

                // Now inject a compiler diagnostic inside FB_ConveyorDrive.Reset via projected ST edit & flush
                val origFbSt = onEdt { fbEditor.getStDocument().text }
                val errorComment = "    // MOCK_ERROR C0046: Identifier 'xMissingSensor' not defined"
                val withErrorFbSt = origFbSt.replace("Reset := TRUE;", "$errorComment\nReset := TRUE;")
                assertTrue(withErrorFbSt != origFbSt)

                runOnEdt {
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        fbEditor.getStDocument().setText(withErrorFbSt)
                    }
                }
                val errorFlush = syncService.flushFile(fbEditor.backingFilePath)
                assertTrue(errorFlush.success, "Expected comment edit flush to succeed: ${errorFlush.message}")

                val projected = TcStProjector.project(TcXmlParser.parseFile(fbPath))
                val stLines = projected.stText.split('\n')
                val expectedLine1 = stLines.indexOfFirst { it.contains("MOCK_ERROR C0046") } + 1
                assertTrue(expectedLine1 > 1)
                val expectedCol1 = stLines[expectedLine1 - 1].indexOf("// MOCK_ERROR") + 1

                sink.clear()
                val failureOutcome = orchestrator.executeBuild(
                    PlcBuildRequest(
                        projectDir = workspaceRoot.toString(),
                        plcProjPath = plcProject.plcProjPath,
                    ),
                )
                assertEquals(TcBuildOutcomeStatus.FAILURE, failureOutcome.status)
                assertEquals(1, failureOutcome.mappedDiagnostics.size)

                val mapped = failureOutcome.mappedDiagnostics.single()
                assertTrue(mapped.mappedViaSourceMap)
                assertEquals(fbPath, mapped.filePath)
                assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, mapped.section)
                assertEquals("Reset", mapped.memberName)
                assertEquals(expectedLine1, mapped.stLine)
                assertEquals(expectedCol1, mapped.stColumn)

                assertEquals(1, sink.fileMessageEvents.size)
                val buildErrorEvent = sink.fileMessageEvents.single()
                assertEquals(MessageEvent.Kind.ERROR, buildErrorEvent.kind)
                assertTrue(buildErrorEvent.message.contains("C0046"))
                assertEquals(fbPath.toFile(), buildErrorEvent.filePosition.file)
                assertEquals(expectedLine1 - 1, buildErrorEvent.filePosition.startLine)
                assertEquals(expectedCol1 - 1, buildErrorEvent.filePosition.startColumn)
                assertInstanceOf(FailureResultImpl::class.java, sink.finishEvents.single().result)
            } finally {
                registry.dispose()
            }

            // =================================================================
            // Step 4: Live ADS router logging + AdsLogPouLinkFilter navigation
            // =================================================================
            val server = MockAdsRouterServer().also { adsServer = it }
            val engine = AdsRuntimeMonitorEngine(
                tcpTransportFactory = { AdsTcpTransport(connectTimeoutMs = 2_000, requestTimeoutMs = 2_000) },
                tcAdsDllResolver = { null },
                pollIntervalMs = 50L,
                initialBackoffMs = 50L,
                maxBackoffMs = 200L,
            ).also { adsEngine = it }

            val receivedLogs = CopyOnWriteArrayList<AdsLogMessage>()
            engine.addLogListener { receivedLogs += it }
            engine.connect(server.toConnectionConfig())

            awaitCondition { engine.currentStatus().connected && server.activeNotificationCount == 1 }
            assertEquals(AdsState.RUN, engine.currentStatus().plcState)

            server.emitAdsLog(
                severityMask = AdsConstants.ADSLOG_MSGTYPE_WARN or AdsConstants.ADSLOG_MSGTYPE_STRING,
                senderPort = AdsConstants.AMSPORT_PLC_RUNTIME_1,
                senderName = "PlcTask",
                message = "E2E warning in FB_ConveyorDrive:42 check GVL_Plant.fMaxLineSpeedLimit",
            )
            awaitCondition { receivedLogs.any { it.message.contains("FB_ConveyorDrive:42") } }

            val logLine = receivedLogs.first { it.message.contains("FB_ConveyorDrive:42") }.message
            val navigatedLocations = mutableListOf<de.podolak.tools.twincat.st.index.TcSymbolLocation>()
            val filter = AdsLogPouLinkFilter(
                project = fixture.project,
                navigator = { _, loc -> navigatedLocations += loc },
            )
            val filterResult = filter.applyFilter(logLine, logLine.length)
            assertNotNull(filterResult, "Expected AdsLogPouLinkFilter to match POU/GVL identifiers in '$logLine'")
            val items = filterResult!!.resultItems
            assertTrue(items.size >= 2, "Expected links for both FB_ConveyorDrive:42 and GVL_Plant.fMaxLineSpeedLimit")

            for (item in items) {
                item.hyperlinkInfo?.navigate(fixture.project)
            }
            assertTrue(
                navigatedLocations.any {
                    Path.of(it.filePath).normalize() == fbPath.normalize() && it.stLine == 42
                },
                "Expected hyperlink navigation to ${fbPath}:42, got $navigatedLocations",
            )
            assertTrue(
                navigatedLocations.any {
                    Path.of(it.filePath).normalize() == gvlPath.normalize()
                },
                "Expected hyperlink navigation to $gvlPath, got $navigatedLocations",
            )
        } finally {
            runCatching { adsEngine?.close() }
            runCatching { adsServer?.close() }
            runOnEdt {
                for (editor in openedEditors) {
                    if (!Disposer.isDisposed(editor)) {
                        Disposer.dispose(editor)
                    }
                }
            }
            for (path in registeredPaths) {
                symbolService.removeFile(path)
            }
        }
    }
}
