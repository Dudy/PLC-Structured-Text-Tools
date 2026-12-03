package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.HyperlinkLabel
import com.intellij.util.ThrowableRunnable
import com.intellij.util.ui.UIUtil
import de.podolak.tools.twincat.st.build.TcBuildSyncBridge
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.model.XmlSectionKind
import de.podolak.tools.twincat.st.xml.TcXmlParser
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
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TcDocumentSyncTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val project: Project
        get() = fixture.project

    private val fileCounter = AtomicInteger(0)

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "TcDocumentSyncTest",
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
        val uniqueDir = "sync_case_${fileCounter.incrementAndGet()}"
        val fullRelativePath = "$uniqueDir/$relativePath"
        return onEdt {
            val vf = fixture.tempDirFixture.createFile(fullRelativePath)
            WriteAction.run<IOException> {
                vf.setBinaryContent(bytes)
            }
            vf
        }
    }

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

    private fun editStText(editor: TcStFileEditor, newText: String) {
        runOnEdt {
            WriteCommandAction.runWriteCommandAction(project) {
                editor.getStDocument().setText(newText)
            }
        }
    }

    private fun collectBanner(file: VirtualFile, editor: FileEditor): EditorNotificationPanel? {
        val provider = TcSyncBannerProvider()
        return onEdt {
            val fn = provider.collectNotificationData(project, file) ?: return@onEdt null
            fn.apply(editor) as? EditorNotificationPanel
        }
    }

    private fun actionLinks(panel: EditorNotificationPanel): List<HyperlinkLabel> =
        UIUtil.findComponentsOfType(panel, HyperlinkLabel::class.java)

    // =========================================================================
    // 1. Lossless Bidirectional ST -> XML Save (flushFile / flushAll / Ctrl+S / Pre-Build)
    // =========================================================================

    @Test
    fun `flushFile and flushAll write lossless TwinCAT 4026 XML for TcPOU, TcDUT, TcGVL and update SourceMap and symbols`() {
        val pouBytes = loadFixtureBytes("FB_Conveyor.TcPOU")
        val dutBytes = loadFixtureBytes("ST_DriveState.TcDUT")
        val gvlBytes = loadFixtureBytes("GVL_Plant.TcGVL")

        val pouFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", pouBytes)
        val dutFile = createTempVirtualFile("DUTs/ST_DriveState.TcDUT", dutBytes)
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", gvlBytes)

        val pouEditor = openProjectedEditor(pouFile)
        val dutEditor = openProjectedEditor(dutFile)
        val gvlEditor = openProjectedEditor(gvlFile)

        val syncService = TcDocumentSyncService.getInstance(project)
        val symbolService = TcSymbolService.getInstance(project)

        try {
            // TcBuildSyncBridge resolves TcDocumentSyncService automatically
            assertSame(syncService, TcBuildSyncBridge.resolve(project))

            // Edit POU: add a new variable and a new statement inside Reset()
            val origPouSt = ReadAction.compute<String, RuntimeException> { pouEditor.getStDocument().text }
            val editedPouSt = origPouSt
                .replace(
                    "_bFault : BOOL;",
                    "_bFault : BOOL;\n    _nResetCount : UDINT;",
                )
                .replace(
                    "Reset := TRUE;",
                    "_nResetCount := _nResetCount + 1;\nReset := TRUE;",
                )
            editStText(pouEditor, editedPouSt)
            assertEquals(TcSyncStatus.DIRTY, syncService.getStatus(pouEditor.backingFilePath))

            // Single-file flush via flushFile
            val pouFlush = syncService.flushFile(pouEditor.backingFilePath)
            assertTrue(pouFlush.success, "Expected POU flushFile to succeed, got: ${pouFlush.message}")
            assertEquals(TcSyncStatus.CLEAN, pouFlush.status)
            assertEquals(TcSyncStatus.CLEAN, pouEditor.getSyncStatus())
            assertFalse(pouEditor.isModified)

            // Self-write VFS event must NOT trigger EXTERNAL_CONFLICT
            assertNull(collectBanner(pouFile, pouEditor))

            // Verify lossless TwinCAT 4026 XML preservation on disk
            val writtenPouBytes = ReadAction.compute<ByteArray, IOException> { pouFile.contentsToByteArray() }
            val writtenPouXml = String(writtenPouBytes, StandardCharsets.UTF_8)
            assertTrue(writtenPouXml.contains("""ProductVersion="3.1.4026.0""""))
            assertTrue(writtenPouXml.contains("""Id="{1a2b3c4d-2222-4aaa-8bbb-000000000002}""""))
            assertTrue(writtenPouXml.contains("""<Folder Name="Methods" Id="{1a2b3c4d-2222-4aaa-8bbb-0000000000f1}" />"""))
            assertTrue(writtenPouXml.contains("""<Method Name="Reset" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000011}" FolderPath="Methods\">"""))
            assertTrue(writtenPouXml.contains("""<LineIds Name="FB_Conveyor">"""))
            assertTrue(writtenPouXml.contains("_nResetCount : UDINT;"))
            assertTrue(writtenPouXml.contains("_nResetCount := _nResetCount + 1;"))

            val reparsedPou = assertInstanceOf(
                TcPouModel::class.java,
                TcXmlParser.parseBytes(writtenPouBytes, "FB_Conveyor.TcPOU"),
            )
            assertEquals(reparsedPou, pouEditor.getOriginalModel())

            // Updated StXmlSourceMap tracks the added line in Reset
            val liveSourceMap = syncService.getSourceMap(pouEditor.backingFilePath)
            assertNotNull(liveSourceMap)
            val resetStLine = editedPouSt.lines().indexOfFirst { it.contains("_nResetCount := _nResetCount + 1;") } + 1
            val mappedXmlLoc = liveSourceMap!!.toXmlLocation(resetStLine, 1)
            assertNotNull(mappedXmlLoc)
            assertEquals(XmlSectionKind.METHOD_IMPLEMENTATION, mappedXmlLoc!!.section)
            assertEquals("Reset", mappedXmlLoc.memberName)

            // TcSymbolService reflects the newly added POU variable
            assertNotNull(symbolService.resolveMember("FB_Conveyor", "_nResetCount"))

            // Edit DUT and GVL, then flush via Ctrl+S (FileDocumentManager.saveAllDocuments)
            val origDutSt = ReadAction.compute<String, RuntimeException> { dutEditor.getStDocument().text }
            val editedDutSt = origDutSt.replace(
                "sStatusText : STRING(80);",
                "sStatusText : STRING(80);\n    nSyncCycle : UINT;",
            )
            editStText(dutEditor, editedDutSt)

            val origGvlSt = ReadAction.compute<String, RuntimeException> { gvlEditor.getStDocument().text }
            val editedGvlSt = origGvlSt.replace(
                "fMaxLineSpeed : LREAL := 120.0;",
                "fMaxLineSpeed : LREAL := 240.0;",
            )
            editStText(gvlEditor, editedGvlSt)

            assertEquals(TcSyncStatus.DIRTY, syncService.getStatus(dutEditor.backingFilePath))
            assertEquals(TcSyncStatus.DIRTY, syncService.getStatus(gvlEditor.backingFilePath))

            runOnEdt {
                FileDocumentManager.getInstance().saveAllDocuments()
            }

            assertEquals(TcSyncStatus.CLEAN, dutEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, gvlEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(dutEditor.backingFilePath))
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(gvlEditor.backingFilePath))

            val writtenDutBytes = ReadAction.compute<ByteArray, IOException> { dutFile.contentsToByteArray() }
            val reparsedDut = assertInstanceOf(
                TcDutModel::class.java,
                TcXmlParser.parseBytes(writtenDutBytes, "ST_DriveState.TcDUT"),
            )
            assertTrue(reparsedDut.declaration.contains("nSyncCycle : UINT;"))
            assertEquals("{1a2b3c4d-4444-4aaa-8bbb-000000000004}", reparsedDut.id)
            assertNotNull(symbolService.resolveMember("ST_DriveState", "nSyncCycle"))

            val writtenGvlBytes = ReadAction.compute<ByteArray, IOException> { gvlFile.contentsToByteArray() }
            val reparsedGvl = assertInstanceOf(
                TcGvlModel::class.java,
                TcXmlParser.parseBytes(writtenGvlBytes, "GVL_Plant.TcGVL"),
            )
            assertTrue(reparsedGvl.declaration.contains("240.0"))
            assertEquals("{1a2b3c4d-7777-4aaa-8bbb-000000000007}", reparsedGvl.id)

            // flushAll() also works cleanly and leaves everything CLEAN
            val flushAllResults = syncService.flushAll()
            assertEquals(3, flushAllResults.size)
            assertTrue(flushAllResults.all { it.success && it.status == TcSyncStatus.CLEAN })
        } finally {
            disposeEditor(pouEditor)
            disposeEditor(dutEditor)
            disposeEditor(gvlEditor)
        }
    }

    // =========================================================================
    // 2. Structural Error Protection & Error Banner
    // =========================================================================

    @Test
    fun `structural error during flushFile leaves backing XML untouched and shows Error banner with Jump to Line and Re-validate`() {
        val originalBytes = loadFixtureBytes("FB_Conveyor.TcPOU")
        val pouFile = createTempVirtualFile("POUs/FB_Conveyor.TcPOU", originalBytes)
        val editor = openProjectedEditor(pouFile)
        val syncService = TcDocumentSyncService.getInstance(project)

        try {
            val originalSt = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            // Introduce unclosed METHOD (missing END_METHOD)
            val brokenSt = "$originalSt\n\nMETHOD PUBLIC UnclosedMethod : BOOL\nVAR\n    x : INT;\nEND_VAR\n"
            editStText(editor, brokenSt)

            val result = syncService.flushFile(editor.backingFilePath)
            assertFalse(result.success)
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, result.status)
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, editor.getSyncStatus())
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, syncService.getStatus(editor.backingFilePath))
            assertNotNull(result.message)
            assertNotNull(syncService.getStatusMessage(editor.backingFilePath))

            // Backing XML file must remain 100% untouched byte-for-byte
            val diskBytes = ReadAction.compute<ByteArray, IOException> { pouFile.contentsToByteArray() }
            assertArrayEquals(originalBytes, diskBytes)

            // TcSyncBannerProvider produces an Error banner for both backing XML and TcVirtualStFile
            val bannerOnXml = collectBanner(pouFile, editor)
            assertNotNull(bannerOnXml, "Expected Error banner on backing XML file")
            val bannerOnVirtualSt = collectBanner(editor.getVirtualStFile(), editor)
            assertNotNull(bannerOnVirtualSt, "Expected Error banner on TcVirtualStFile")

            assertTrue(bannerOnXml!!.text.contains("structural error", ignoreCase = true))
            val links = actionLinks(bannerOnXml)
            val linkTexts = links.map { it.text }
            assertTrue("Jump to Line" in linkTexts, "Expected 'Jump to Line' action, got: $linkTexts")
            assertTrue("Re-validate" in linkTexts, "Expected 'Re-validate' action, got: $linkTexts")

            // Clicking "Jump to Line" navigates caret to the offending METHOD line
            val expectedErrorLine = syncService.getStructuralErrorLine(editor.backingFilePath)
            assertNotNull(expectedErrorLine)
            runOnEdt {
                links.first { it.text == "Jump to Line" }.doClick()
            }
            val caretLine1Based = onEdt { editor.getTextEditor().editor.caretModel.logicalPosition.line + 1 }
            assertEquals(expectedErrorLine, caretLine1Based)

            // Repair the ST code and click "Re-validate" -> flushes cleanly and clears banner
            val fixedSt = "$brokenSt\nUnclosedMethod := TRUE;\nEND_METHOD\n"
            editStText(editor, fixedSt)
            runOnEdt {
                links.first { it.text == "Re-validate" }.doClick()
            }

            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertNull(syncService.getStatusMessage(editor.backingFilePath))
            assertNull(collectBanner(pouFile, editor))

            val updatedBytes = ReadAction.compute<ByteArray, IOException> { pouFile.contentsToByteArray() }
            val updatedXml = String(updatedBytes, StandardCharsets.UTF_8)
            assertTrue(updatedXml.contains("""<Method Name="UnclosedMethod""""))
        } finally {
            disposeEditor(editor)
        }
    }

    @Test
    fun `unclosed END_VAR blocks flushFile and preserves GVL XML bytes on disk`() {
        val originalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", originalBytes)
        val editor = openProjectedEditor(gvlFile)
        val syncService = TcDocumentSyncService.getInstance(project)

        try {
            val originalSt = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            val brokenGvl = originalSt.replace("END_VAR", "// END_VAR removed")
            editStText(editor, brokenGvl)

            val result = syncService.flushFile(editor.backingFilePath)
            assertFalse(result.success)
            assertEquals(TcSyncStatus.STRUCTURAL_ERROR, result.status)
            assertArrayEquals(
                originalBytes,
                ReadAction.compute<ByteArray, IOException> { gvlFile.contentsToByteArray() },
            )
        } finally {
            disposeEditor(editor)
        }
    }

    // =========================================================================
    // 3. External Modification when CLEAN -> Seamless Reload
    // =========================================================================

    @Test
    fun `external modification when CLEAN seamlessly reloads ST buffer, Raw XML tab, and TcSymbolService`() {
        val originalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", originalBytes)
        val editor = openProjectedEditor(gvlFile)
        val syncService = TcDocumentSyncService.getInstance(project)
        val symbolService = TcSymbolService.getInstance(project)

        try {
            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())

            val externalXml = String(originalBytes, StandardCharsets.UTF_8)
                .replace(
                    "sPlantName : STRING(40) := 'Line_A';",
                    "sPlantName : STRING(40) := 'Line_B_External';\n    bExternalReloadedFlag : BOOL := TRUE;",
                )
            val externalBytes = externalXml.toByteArray(StandardCharsets.UTF_8)

            // Simulate external tool / Git modifying the backing XML file on disk
            runOnEdt {
                WriteAction.run<IOException> {
                    gvlFile.setBinaryContent(externalBytes)
                }
            }
            // Also verify explicit checkExternalChanges() is idempotent after VFS event
            syncService.checkExternalChanges()

            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertEquals(TcStFileEditor.computeSha256(externalBytes), editor.lastDiskHash)

            val stText = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            assertTrue(stText.contains("'Line_B_External'"))
            assertTrue(stText.contains("bExternalReloadedFlag : BOOL := TRUE;"))

            val rawXmlText = ReadAction.compute<String, RuntimeException> { editor.getRawXmlDocument().text }
            assertTrue(rawXmlText.contains("bExternalReloadedFlag"))

            assertNotNull(symbolService.findGlobalVariableInGvl("GVL_Plant", "bExternalReloadedFlag"))
            assertNull(collectBanner(gvlFile, editor))
        } finally {
            disposeEditor(editor)
        }
    }

    // =========================================================================
    // 4. External Modification when DIRTY -> EXTERNAL_CONFLICT & Both Resolutions
    // =========================================================================

    @Test
    fun `external modification when DIRTY sets EXTERNAL_CONFLICT, shows Warning banner, and reloadFromDisk discards ST edits`() {
        val originalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val gvlFile = createTempVirtualFile("GVLs/GVL_Plant.TcGVL", originalBytes)
        val editor = openProjectedEditor(gvlFile)
        val syncService = TcDocumentSyncService.getInstance(project)

        try {
            // Make ST buffer DIRTY locally
            val origSt = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            editStText(editor, origSt.replace("120.0", "999.0"))
            assertEquals(TcSyncStatus.DIRTY, editor.getSyncStatus())

            // Modify backing XML externally
            val externalXml = String(originalBytes, StandardCharsets.UTF_8)
                .replace("'Line_A'", "'Line_Disk_Winner'")
            val externalBytes = externalXml.toByteArray(StandardCharsets.UTF_8)
            runOnEdt {
                WriteAction.run<IOException> {
                    gvlFile.setBinaryContent(externalBytes)
                }
            }

            assertEquals(TcSyncStatus.EXTERNAL_CONFLICT, editor.getSyncStatus())
            assertEquals(TcSyncStatus.EXTERNAL_CONFLICT, syncService.getStatus(editor.backingFilePath))
            assertNotNull(syncService.getStatusMessage(editor.backingFilePath))

            // Normal flushAll() must NOT overwrite external changes while conflicted
            val blockedFlush = syncService.flushAll().single()
            assertFalse(blockedFlush.success)
            assertEquals(TcSyncStatus.EXTERNAL_CONFLICT, blockedFlush.status)
            assertTrue(
                String(
                    ReadAction.compute<ByteArray, IOException> { gvlFile.contentsToByteArray() },
                    StandardCharsets.UTF_8,
                ).contains("'Line_Disk_Winner'"),
            )

            // Warning banner offers both resolution actions
            val banner = collectBanner(gvlFile, editor)
            assertNotNull(banner)
            val links = actionLinks(banner!!)
            val linkTexts = links.map { it.text }
            assertTrue("Reload from Disk" in linkTexts, "Expected 'Reload from Disk', got: $linkTexts")
            assertTrue(
                "Overwrite XML with ST Buffer" in linkTexts,
                "Expected 'Overwrite XML with ST Buffer', got: $linkTexts",
            )

            // Trigger "Reload from Disk" action
            runOnEdt {
                links.first { it.text == "Reload from Disk" }.doClick()
            }

            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertNull(syncService.getStatusMessage(editor.backingFilePath))
            assertNull(collectBanner(gvlFile, editor))

            val stAfterReload = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            assertTrue(stAfterReload.contains("'Line_Disk_Winner'"))
            assertFalse(stAfterReload.contains("999.0"))
        } finally {
            disposeEditor(editor)
        }
    }

    @Test
    fun `forceOverwriteDisk resolves EXTERNAL_CONFLICT by writing ST buffer to XML and clearing conflict banner`() {
        val originalBytes = loadFixtureBytes("ST_DriveState.TcDUT")
        val dutFile = createTempVirtualFile("DUTs/ST_DriveState.TcDUT", originalBytes)
        val editor = openProjectedEditor(dutFile)
        val syncService = TcDocumentSyncService.getInstance(project)

        try {
            // Make ST buffer DIRTY locally
            val origSt = ReadAction.compute<String, RuntimeException> { editor.getStDocument().text }
            editStText(editor, origSt.replace("nErrorId : UDINT;", "nErrorId : UDINT;\n    bLocalWins : BOOL;"))
            assertEquals(TcSyncStatus.DIRTY, editor.getSyncStatus())

            // Modify backing XML externally
            val externalXml = String(originalBytes, StandardCharsets.UTF_8)
                .replace("sStatusText : STRING(80);", "sStatusText : STRING(120);")
            runOnEdt {
                WriteAction.run<IOException> {
                    dutFile.setBinaryContent(externalXml.toByteArray(StandardCharsets.UTF_8))
                }
            }

            assertEquals(TcSyncStatus.EXTERNAL_CONFLICT, editor.getSyncStatus())

            val banner = collectBanner(editor.getVirtualStFile(), editor)
            assertNotNull(banner)
            val overwriteLink = actionLinks(banner!!).first { it.text == "Overwrite XML with ST Buffer" }

            runOnEdt {
                overwriteLink.doClick()
            }

            assertEquals(TcSyncStatus.CLEAN, editor.getSyncStatus())
            assertFalse(editor.isModified)
            assertNull(syncService.getStatusMessage(editor.backingFilePath))
            assertNull(collectBanner(dutFile, editor))

            val diskBytes = ReadAction.compute<ByteArray, IOException> { dutFile.contentsToByteArray() }
            val diskXml = String(diskBytes, StandardCharsets.UTF_8)
            assertTrue(diskXml.contains("bLocalWins : BOOL;"))
            assertFalse(diskXml.contains("STRING(120)"))
            assertEquals(TcStFileEditor.computeSha256(diskBytes), editor.lastDiskHash)
        } finally {
            disposeEditor(editor)
        }
    }
}
