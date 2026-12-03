package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.model.StSplitResult
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcFileKind
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StVarBlock
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcStSplitter
import de.podolak.tools.twincat.st.xml.TcXmlParser
import de.podolak.tools.twincat.st.xml.TcXmlSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.beans.PropertyChangeEvent
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TcStFileEditorTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val project: Project
        get() = fixture.project

    private val fileCounter = AtomicInteger(0)

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "TcStFileEditorTest",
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

    private fun loadFixtureBytes(fixtureName: String): ByteArray =
        javaClass.getResourceAsStream("/fixtures/$fixtureName")?.use { it.readAllBytes() }
            ?: error("Missing test fixture resource: /fixtures/$fixtureName")

    private fun createTempVirtualFile(relativePath: String, bytes: ByteArray): VirtualFile {
        val uniqueDir = "case_${fileCounter.incrementAndGet()}"
        val fullRelativePath = "$uniqueDir/$relativePath"
        return onEdt {
            val vf = fixture.tempDirFixture.createFile(fullRelativePath)
            WriteAction.run<IOException> {
                vf.setBinaryContent(bytes)
            }
            vf
        }
    }

    private fun createTempVirtualFile(relativePath: String, content: String): VirtualFile =
        createTempVirtualFile(relativePath, content.toByteArray(StandardCharsets.UTF_8))

    private fun openProjectedEditor(xmlFile: VirtualFile): TcStFileEditor {
        val provider = TcStFileEditorProvider()
        val editor = onEdt { provider.createEditor(project, xmlFile) }
        return assertInstanceOf(TcStFileEditor::class.java, editor)
    }

    private fun disposeEditor(editor: FileEditor) {
        runOnEdt {
            if (!Disposer.isDisposed(editor)) {
                Disposer.dispose(editor)
            }
        }
    }

    // =========================================================================
    // 1. Provider Accept & Policy Rules
    // =========================================================================

    @Test
    fun `TcStFileEditorProvider accepts TcPOU, TcDUT, TcGVL and rejects st, txt, plcproj and directories with HIDE_DEFAULT_EDITOR`() {
        val provider = TcStFileEditorProvider()
        assertEquals("twincat-st-projected-editor", provider.editorTypeId)
        assertEquals(FileEditorPolicy.HIDE_DEFAULT_EDITOR, provider.policy)

        val pouFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val dutFile = createTempVirtualFile("DUTs/ST_DriveState.TcDUT", loadFixtureBytes("ST_DriveState.TcDUT"))
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", loadFixtureBytes("GVL_Plant.TcGVL"))
        val lowerPou = createTempVirtualFile("POUs/main.tcpou", loadFixtureBytes("MAIN.TcPOU"))
        val mixedDut = createTempVirtualFile("DUTs/drive.tCdUt", loadFixtureBytes("ST_DriveState.TcDUT"))
        val upperGvl = createTempVirtualFile("GVLs/PLANT.TCGVL", loadFixtureBytes("GVL_Plant.TcGVL"))

        val stFile = createTempVirtualFile("Standalone.st", "PROGRAM P\nEND_PROGRAM")
        val txtFile = createTempVirtualFile("notes.txt", "hello")
        val plcProjFile = createTempVirtualFile("Machine.plcproj", "<Project />")
        val xmlFile = createTempVirtualFile("config.xml", "<root />")
        val dirFile = onEdt {
            WriteAction.compute<VirtualFile, IOException> {
                fixture.tempDirFixture.findOrCreateDir("case_${fileCounter.incrementAndGet()}/POUs")
            }
        }

        assertTrue(provider.accept(project, pouFile))
        assertTrue(provider.accept(project, dutFile))
        assertTrue(provider.accept(project, gvlFile))
        assertTrue(provider.accept(project, lowerPou))
        assertTrue(provider.accept(project, mixedDut))
        assertTrue(provider.accept(project, upperGvl))

        assertFalse(provider.accept(project, stFile))
        assertFalse(provider.accept(project, txtFile))
        assertFalse(provider.accept(project, plcProjFile))
        assertFalse(provider.accept(project, xmlFile))
        assertFalse(provider.accept(project, dirFile))
    }

    // =========================================================================
    // 2. Projection, StFile PSI, Tabs & TcVirtualStFile Metadata (POU/DUT/GVL)
    // =========================================================================

    @Test
    fun `opening FB_Conveyor TcPOU builds error-free StFile PSI, valid SourceMap, backing keys, and Structured Text plus Raw XML tabs`() {
        val bytes = loadFixtureBytes("FB_Conveyor.TcPOU")
        val expectedModel = TcXmlParser.parseBytes(bytes, fileName = "FB_Conveyor.TcPOU")
        val expectedProjection = TcStProjector.project(expectedModel)
        val expectedHash = TcStFileEditor.computeSha256(bytes)
        val xmlFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", bytes)

        val editor = openProjectedEditor(xmlFile)
        try {
            assertEquals("Structured Text", editor.name)
            assertSame(xmlFile, editor.file)
            assertSame(xmlFile, editor.backingFile)
            assertEquals(expectedHash, editor.lastDiskHash)
            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertTrue(editor.isValid)
            assertNotNull(editor.getStructureViewBuilder())

            val tabbedPane = editor.getTabbedPane()
            assertEquals(2, tabbedPane.tabCount)
            assertEquals("Structured Text", tabbedPane.getTitleAt(0))
            assertEquals("Raw XML", tabbedPane.getTitleAt(1))
            assertEquals(0, tabbedPane.selectedIndex)

            val stText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            assertEquals(expectedProjection.stText, stText)
            assertEquals(expectedProjection.sourceMap, editor.getCurrentSourceMap())
            assertEquals(expectedModel, editor.getOriginalModel())

            val rawXmlDoc = editor.getRawXmlDocument()
            assertFalse(rawXmlDoc.isWritable, "Raw XML viewer document must be read-only")
            val rawXmlText = ReadAction.compute<String, RuntimeException> { rawXmlDoc.text }
            assertTrue(rawXmlText.contains("<TcPlcObject"))
            assertTrue(rawXmlText.contains("""<POU Name="FB_Conveyor""""))

            val virtualStFile = editor.getVirtualStFile()
            assertEquals("FB_Conveyor.st", virtualStFile.name)
            assertEquals(TcFileKind.POU, virtualStFile.fileKind)
            assertSame(xmlFile, virtualStFile.backingFile)
            assertEquals(TcVirtualStFile.normalizePath(xmlFile.path), virtualStFile.backingFilePath)
            assertSame(xmlFile, TcVirtualStFile.resolveBackingFile(virtualStFile))
            assertEquals(virtualStFile.backingFilePath, TcVirtualStFile.resolveBackingPath(virtualStFile))
            assertSame(xmlFile, virtualStFile.getUserData(TcVirtualStFile.BACKING_FILE_KEY))
            assertEquals(virtualStFile.backingFilePath, virtualStFile.getUserData(TcVirtualStFile.BACKING_PATH_KEY))
            assertSame(xmlFile, TcVirtualStFile.resolveBackingFile(editor.getStDocument()))
            assertEquals(virtualStFile.backingFilePath, TcVirtualStFile.resolveBackingPath(editor.getStDocument()))

            ReadAction.run<RuntimeException> {
                val psiFromDoc = PsiDocumentManager.getInstance(project).getPsiFile(editor.getStDocument())
                val psiFromVfs = PsiManager.getInstance(project).findFile(virtualStFile)
                val stFile = assertInstanceOf(StFile::class.java, psiFromDoc)
                assertSame(stFile, psiFromVfs)
                assertSame(xmlFile, TcVirtualStFile.resolveBackingFile(stFile.virtualFile))
                assertSame(xmlFile, TcVirtualStFile.resolveBackingFile(stFile))
                assertEquals(virtualStFile.backingFilePath, TcVirtualStFile.resolveBackingPath(stFile))
                assertEquals(
                    0,
                    PsiTreeUtil.collectElementsOfType(stFile, PsiErrorElement::class.java).size,
                    "Projected FB_Conveyor.TcPOU must parse with zero PsiErrorElements",
                )
                val fbs = PsiTreeUtil.collectElementsOfType(stFile, StFunctionBlockDecl::class.java)
                assertEquals(1, fbs.size)
                assertEquals("FB_Conveyor", fbs.single().name)
                assertEquals(listOf("Reset", "Start"), fbs.single().methodDeclList.map { it.name })
                assertEquals(listOf("TargetSpeed", "IsRunning"), fbs.single().propertyDeclList.map { it.name })
                assertEquals(listOf("Act_EmergencyStop"), fbs.single().actionDeclList.map { it.name })
            }
        } finally {
            disposeEditor(editor)
        }
    }

    @Test
    fun `opening ST_DriveState TcDUT and GVL_Plant TcGVL produce valid StFile PSI and TcOpenEditorRegistry tracks and disposes editors`() {
        val registry = TcOpenEditorRegistry.getInstance(project)

        val dutBytes = loadFixtureBytes("ST_DriveState.TcDUT")
        val gvlBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val dutFile = createTempVirtualFile("DUTs/ST_DriveState.TcDUT", dutBytes)
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", gvlBytes)

        val dutEditor = openProjectedEditor(dutFile)
        val gvlEditor = openProjectedEditor(gvlFile)
        try {
            assertSame(dutEditor, registry.getEditor(dutFile))
            assertSame(dutEditor, registry.getEditor(dutFile.path))
            assertSame(dutEditor, registry.getEditor(dutFile.path.replace('/', '\\')))
            assertSame(gvlEditor, registry.getEditor(gvlFile))
            assertSame(dutEditor, registry.findEditorForVirtualStFile(dutEditor.getVirtualStFile()))
            assertSame(gvlEditor, registry.findEditorForDocument(gvlEditor.getStDocument()))
            assertTrue(registry.getAllOpenEditors().containsAll(listOf(dutEditor, gvlEditor)))

            assertEquals(TcFileKind.DUT, dutEditor.getVirtualStFile().fileKind)
            assertNotNull(dutEditor.getCurrentSourceMap().findSegment(XmlSectionKind.DUT_DECLARATION))
            assertEquals(TcFileKind.GVL, gvlEditor.getVirtualStFile().fileKind)
            assertNotNull(gvlEditor.getCurrentSourceMap().findSegment(XmlSectionKind.GVL_DECLARATION))

            ReadAction.run<RuntimeException> {
                val dutPsi = assertInstanceOf(
                    StFile::class.java,
                    PsiDocumentManager.getInstance(project).getPsiFile(dutEditor.getStDocument()),
                )
                assertEquals(0, PsiTreeUtil.collectElementsOfType(dutPsi, PsiErrorElement::class.java).size)
                val structs = PsiTreeUtil.collectElementsOfType(dutPsi, StStructTypeDef::class.java)
                assertEquals(listOf("ST_DriveState"), structs.map { it.name })

                val gvlPsi = assertInstanceOf(
                    StFile::class.java,
                    PsiDocumentManager.getInstance(project).getPsiFile(gvlEditor.getStDocument()),
                )
                assertEquals(0, PsiTreeUtil.collectElementsOfType(gvlPsi, PsiErrorElement::class.java).size)
                val varBlocks = PsiTreeUtil.collectElementsOfType(gvlPsi, StVarBlock::class.java)
                assertEquals(1, varBlocks.size)
                assertEquals(
                    listOf("bEmergencyStopOk", "nActiveStation", "fMaxLineSpeed", "sPlantName"),
                    varBlocks.single().varDeclList.flatMap { it.varNameDeclList }.map { it.name },
                )
            }
        } finally {
            disposeEditor(dutEditor)
            disposeEditor(gvlEditor)
        }

        assertNull(registry.getEditor(dutFile))
        assertNull(registry.getEditor(gvlFile))
        assertNull(registry.findEditorForVirtualStFile(dutEditor.getVirtualStFile()))
        assertNull(registry.findEditorForDocument(gvlEditor.getStDocument()))
    }

    // =========================================================================
    // 3. Navigation (navigateToStLine & OpenFileDescriptor)
    // =========================================================================

    @Test
    fun `navigateToStLine switches to Structured Text tab and moves caret to expected 1-based line and column`() {
        val xmlFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val editor = openProjectedEditor(xmlFile)
        try {
            val stLines = ReadAction.compute<List<String>, RuntimeException> {
                editor.getStDocument().text.split('\n')
            }
            val targetZeroLine = stLines.indexOfFirst { it.contains("Reset();") }
            assertTrue(targetZeroLine > 0, "Expected 'Reset();' line in projected FB_Conveyor ST")
            val targetZeroCol = stLines[targetZeroLine].indexOf("Reset();")
            assertTrue(targetZeroCol >= 0)

            // Navigation switches from Raw XML and unfolds the destination line.
            runOnEdt {
                val stEditor = editor.getTextEditor().editor
                val document = stEditor.document
                val folding = stEditor.foldingModel
                val foldedLine = document.getLineStartOffset(targetZeroLine)
                lateinit var region: FoldRegion
                folding.runBatchFoldingOperation {
                    region = requireNotNull(folding.addFoldRegion(foldedLine, document.getLineEndOffset(targetZeroLine), "..."))
                    region.isExpanded = false
                }
                assertFalse(region.isExpanded)
                editor.getTabbedPane().selectedIndex = TcStFileEditor.RAW_XML_TAB_INDEX
                assertEquals(TcStFileEditor.RAW_XML_TAB_INDEX, editor.getTabbedPane().selectedIndex)
                editor.navigateToStLine(targetZeroLine + 1, targetZeroCol + 1)
                assertTrue(region.isExpanded)
            }

            assertEquals(TcStFileEditor.ST_TAB_INDEX, editor.getTabbedPane().selectedIndex)
            val actualPos = onEdt { editor.getTextEditor().editor.caretModel.logicalPosition }
            assertEquals(LogicalPosition(targetZeroLine, targetZeroCol), actualPos)

            // OpenFileDescriptor navigation also jumps cleanly
            val offsetTarget = ReadAction.compute<Int, RuntimeException> {
                editor.getStDocument().text.indexOf("METHOD PUBLIC Start")
            }
            assertTrue(offsetTarget > 0)
            val offsetDescriptor = OpenFileDescriptor(project, xmlFile, offsetTarget)
            assertTrue(editor.canNavigateTo(offsetDescriptor))
            runOnEdt {
                editor.navigateTo(offsetDescriptor)
            }
            assertEquals(offsetTarget, onEdt { editor.getTextEditor().editor.caretModel.offset })

            // Out-of-range line clamps safely
            runOnEdt {
                editor.navigateToStLine(999_999, 1)
            }
            val clampedPos = onEdt { editor.getTextEditor().editor.caretModel.logicalPosition }
            assertEquals(editor.getStDocument().lineCount - 1, clampedPos.line)
        } finally {
            disposeEditor(editor)
        }
    }

    // =========================================================================
    // 4. Dirty Tracking, updateAfterSave, Conflict Status & Reload
    // =========================================================================

    @Test
    fun `updateAfterSave, setConflictOrErrorStatus, and reloadFromBackingFile synchronize ST buffer, Raw XML tab, and status`() {
        val originalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val xmlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", originalBytes)
        val editor = openProjectedEditor(xmlFile)
        try {
            val events = mutableListOf<PropertyChangeEvent>()
            val listener = PropertyChangeListener { events.add(it) }
            editor.addPropertyChangeListener(listener)

            val originalText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            val editedText = originalText.replace("120.0", "175.5")
            runOnEdt {
                WriteCommandAction.runWriteCommandAction(project) {
                    editor.getStDocument().setText(editedText)
                }
            }
            assertEquals(TcSyncStatus.DIRTY, editor.getSyncStatus())
            assertTrue(editor.isModified)
            assertEquals(1, events.size)

            // Simulate WP-14 save updating model, sourceMap, disk hash, and Raw XML viewer
            val split = assertInstanceOf(
                StSplitResult.Success::class.java,
                TcStSplitter.split(editedText, editor.getOriginalModel()),
            )
            val newXmlBytes = TcXmlSerializer.serializeToBytes(split.model)
            val newHash = TcStFileEditor.computeSha256(newXmlBytes)
            runOnEdt {
                WriteAction.run<IOException> {
                    xmlFile.setBinaryContent(newXmlBytes)
                }
                editor.updateAfterSave(split.model, split.sourceMap, newHash, newXmlBytes)
            }
            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertEquals(newHash, editor.lastDiskHash)
            assertTrue(
                ReadAction.compute<String, RuntimeException> { editor.getRawXmlDocument().text }
                    .contains("175.5"),
            )

            // Conflict/error status updates isModified & message
            runOnEdt {
                editor.setConflictOrErrorStatus(TcSyncStatus.EXTERNAL_CONFLICT, "Changed externally")
            }
            assertEquals(TcSyncStatus.EXTERNAL_CONFLICT, editor.getSyncStatus())
            assertEquals("Changed externally", editor.getSyncStatusMessage())
            assertTrue(editor.isModified)

            // External disk update + reloadFromBackingFile restores CLEAN and refreshes both ST and Raw XML
            val externalXml = String(originalBytes, StandardCharsets.UTF_8)
                .replace("sPlantName : STRING(40) := 'Line_A';", "sPlantName : STRING(40) := 'Line_C_Reload';")
            val externalBytes = externalXml.toByteArray(StandardCharsets.UTF_8)
            runOnEdt {
                WriteAction.run<IOException> {
                    xmlFile.setBinaryContent(externalBytes)
                }
            }
            val reloaded = onEdt { editor.reloadFromBackingFile() }
            assertTrue(reloaded)
            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertNull(editor.getSyncStatusMessage())
            assertEquals(TcStFileEditor.computeSha256(externalBytes), editor.lastDiskHash)
            assertTrue(
                ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
                    .contains("'Line_C_Reload'"),
            )
            assertTrue(
                ReadAction.compute<String, RuntimeException> { editor.getRawXmlDocument().text }
                    .contains("'Line_C_Reload'"),
            )

            editor.removePropertyChangeListener(listener)
        } finally {
            disposeEditor(editor)
        }
    }

    @Test
    fun `flushToXml writes lossless XML and blocks on structural errors without touching disk`() {
        val originalBytes = loadFixtureBytes("FB_Conveyor.TcPOU")
        val xmlFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", originalBytes)
        val editor = openProjectedEditor(xmlFile)
        try {
            val originalText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            val brokenSt = "$originalText\n\nMETHOD PUBLIC BrokenMethod : BOOL\nVAR\n    x : INT;\nEND_VAR\n"
            runOnEdt {
                WriteCommandAction.runWriteCommandAction(project) {
                    editor.getStDocument().setText(brokenSt)
                }
            }

            val failedFlush = onEdt { editor.flushToXml() }
            assertFalse(failedFlush.success)
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, failedFlush.status)
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, editor.getSyncStatus())
            val diskBytesAfterError = ReadAction.compute<ByteArray, IOException> { xmlFile.contentsToByteArray() }
            assertArrayEquals(originalBytes, diskBytesAfterError)

            // Repair ST and flush cleanly
            val validEdited = originalText.replace(
                "_fActualSpeed := 0.0;",
                "_fActualSpeed := 0.0;\n    _bFault := FALSE;",
            )
            runOnEdt {
                WriteCommandAction.runWriteCommandAction(project) {
                    editor.getStDocument().setText(validEdited)
                }
            }
            val okFlush = onEdt { editor.flushToXml() }
            assertTrue(okFlush.success, "Expected flushToXml to succeed, got: ${okFlush.message}")
            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)

            val flushedBytes = ReadAction.compute<ByteArray, IOException> { xmlFile.contentsToByteArray() }
            val flushedXml = String(flushedBytes, StandardCharsets.UTF_8)
            assertTrue(flushedXml.contains("_bFault := FALSE;"))
            assertTrue(flushedXml.contains("""Id="{1a2b3c4d-2222-4aaa-8bbb-000000000002}""""))
            val reparsed = assertInstanceOf(
                TcPouModel::class.java,
                TcXmlParser.parseBytes(flushedBytes, fileName = "FB_Conveyor.TcPOU"),
            )
            assertEquals(reparsed, editor.getOriginalModel())
        } finally {
            disposeEditor(editor)
        }
    }

    @Test
    fun `TcStFileEditorProvider opens read-only fallback editor for malformed XML`() {
        val malformedXml = """<?xml version="1.0" encoding="utf-8"?><TcPlcObject><POU Name="Broken">"""
        val xmlFile = createTempVirtualFile("POUs/Broken.TcPOU", malformedXml)
        val provider = TcStFileEditorProvider()
        assertTrue(provider.accept(project, xmlFile))

        val editor = onEdt { provider.createEditor(project, xmlFile) }
        try {
            assertInstanceOf(TextEditor::class.java, editor)
            assertFalse(editor is TcStFileEditor)
            assertSame(xmlFile, editor.file)
            assertFalse(editor.isModified)
            val doc = (editor as TextEditor).editor.document
            assertFalse(doc.isWritable)
            assertTrue(doc.text.contains("TwinCAT XML Projection Warning"))
        } finally {
            disposeEditor(editor)
        }
    }
}
