package de.podolak.tools.twincat.st.refactor

import com.intellij.lang.LanguageNamesValidation
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.rename.PsiElementRenameHandler
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.refactoring.util.CommonRefactoringUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.IncorrectOperationException
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.editor.TcDocumentSyncService
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.editor.TcStFileEditorProvider
import de.podolak.tools.twincat.st.editor.TcSyncStatus
import de.podolak.tools.twincat.st.index.TcBuiltinCatalog
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.model.TcDutModel
import de.podolak.tools.twincat.st.model.TcGvlModel
import de.podolak.tools.twincat.st.model.TcPouModel
import de.podolak.tools.twincat.st.psi.StElementFactory
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import de.podolak.tools.twincat.st.resolve.StGotoDeclarationHandler
import de.podolak.tools.twincat.st.resolve.TcBuiltinDocElement
import de.podolak.tools.twincat.st.resolve.TcProjectedNavigationTarget
import de.podolak.tools.twincat.st.resolve.TcResolvedSymbolElement
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StRenameRefactoringTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val caseCounter = AtomicInteger(0)
    private val gotoHandler = StGotoDeclarationHandler()
    private val createdFilesInTest = mutableListOf<VirtualFile>()
    private val openedEditorsInTest = mutableListOf<TcStFileEditor>()

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StRenameRefactoringTest",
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

    @AfterEach
    fun cleanUpTestCase() {
        if (!::fixture.isInitialized) return
        val editors = openedEditorsInTest.toList()
        openedEditorsInTest.clear()
        if (editors.isNotEmpty()) {
            disposeEditors(*editors.toTypedArray())
        }
        val files = createdFilesInTest.toList()
        createdFilesInTest.clear()
        val symbolService = TcSymbolService.getInstance(fixture.project)
        for (vf in files) {
            symbolService.removeFile(vf.path)
        }
        runOnEdt {
            WriteAction.run<IOException> {
                for (vf in files.asReversed()) {
                    if (vf.isValid) {
                        vf.delete(this)
                    }
                }
            }
        }
        symbolService.refreshAll()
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

    private fun <T> read(block: () -> T): T =
        ReadAction.compute<T, RuntimeException> { block() }

    private fun loadFixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/fixtures/$name")?.use { it.readAllBytes() }
            ?: error("Missing fixture resource: /fixtures/$name")

    private fun createTempVirtualFile(relativePath: String, bytes: ByteArray): VirtualFile =
        onEdt {
            val vf = fixture.tempDirFixture.createFile(relativePath)
            WriteAction.run<IOException> {
                vf.setBinaryContent(bytes)
            }
            createdFilesInTest.add(vf)
            vf
        }

    private fun createTempVirtualFile(relativePath: String, text: String): VirtualFile =
        createTempVirtualFile(relativePath, text.toByteArray(StandardCharsets.UTF_8))

    private fun openProjectedEditor(xmlFile: VirtualFile): TcStFileEditor {
        val provider = TcStFileEditorProvider()
        val editor = onEdt { provider.createEditor(fixture.project, xmlFile) }
        return assertInstanceOf(TcStFileEditor::class.java, editor).also {
            openedEditorsInTest.add(it)
        }
    }

    private fun disposeEditors(vararg editors: TcStFileEditor) {
        runOnEdt {
            for (editor in editors) {
                if (!Disposer.isDisposed(editor)) {
                    Disposer.dispose(editor)
                }
            }
        }
    }

    private fun readDiskBytes(vf: VirtualFile): ByteArray =
        read { vf.contentsToByteArray() }

    private fun readDiskString(vf: VirtualFile): String =
        String(readDiskBytes(vf), StandardCharsets.UTF_8)

    private fun resolveTargetInProjectedEditor(
        editor: TcStFileEditor,
        snippet: String,
        needle: String,
    ): PsiElement? {
        val stText = onEdt { editor.getStDocument().text }
        val baseIdx = stText.indexOf(snippet)
        assertTrue(baseIdx >= 0, "Missing snippet '$snippet' in ${editor.backingFile.name}")
        val needleIdx = snippet.indexOf(needle)
        assertTrue(needleIdx >= 0, "Missing needle '$needle' in snippet '$snippet'")
        val offset = baseIdx + needleIdx
        return onEdt {
            PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.getStDocument())
            read {
                val psiFile = PsiDocumentManager.getInstance(fixture.project).getPsiFile(editor.getStDocument())!!
                val leaf = psiFile.findElementAt(offset)
                gotoHandler.getGotoDeclarationTargets(leaf, offset, editor.editor)?.firstOrNull()
            }
        }
    }

    private fun runRenameProcessor(target: PsiElement, newName: String) {
        runOnEdt {
            PsiElementRenameHandler.rename(target, fixture.project, target, null, newName)
        }
    }

    // =========================================================================
    // (a) StNamesValidator
    // =========================================================================

    @Test
    fun `StNamesValidator validates IEC 61131-3 identifiers and rejects keywords case-insensitively`() {
        val validator = StNamesValidator()
        val project = fixture.project

        // Valid identifiers
        for (valid in listOf("nSpeed_1", "_fbDrive", "A", "FB_Conveyor_V2", "_123")) {
            assertTrue(validator.isIdentifier(valid, project), "Expected valid identifier: '$valid'")
            assertFalse(validator.isKeyword(valid, project), "Did not expect keyword: '$valid'")
            read {
                assertNotNull(StElementFactory.createIdentifier(project, valid))
            }
        }

        // Invalid identifier syntax (not keywords)
        for (invalid in listOf("1abc", "foo-bar", "", " ", "a.b", "nSpeed!", "123")) {
            assertFalse(validator.isIdentifier(invalid, project), "Expected invalid identifier: '$invalid'")
            assertFalse(validator.isKeyword(invalid, project), "Invalid syntax should not be keyword: '$invalid'")
        }

        // Case-insensitive ST keywords, literal keywords, and built-in elementary types
        for (kw in listOf(
            "PROGRAM",
            "program",
            "End_If",
            "FUNCTION_BLOCK",
            "end_method",
            "INT",
            "lreal",
            "BOOL",
            "STRING",
            "wstring",
            "TIME",
            "date",
            "TRUE",
            "false",
            "NULL",
            "THIS",
            "super",
            "VAR_GLOBAL",
            "ADR",
            "sizeof",
            "REF",
        )) {
            assertTrue(validator.isKeyword(kw, project), "Expected keyword: '$kw'")
            assertFalse(validator.isIdentifier(kw, project), "Keyword must not be valid identifier: '$kw'")
        }
    }

    // =========================================================================
    // (b) Same-file .st rename & StRenamePsiElementProcessor target filtering
    // =========================================================================

    @Test
    fun `same-file st rename updates declaration and case-insensitive usages without touching comments strings or other scopes`() {
        val dir = "rename_st_${caseCounter.incrementAndGet()}"
        val originalCode = """
            (* Comment mentioning nSpeed and NSPEED must remain unchanged *)
            PROGRAM PRG_Drive
            VAR
                <caret>nSpeed : INT := 0;
                sLabel : STRING := 'nSpeed';
                sWide : WSTRING := "NSPEED";
            END_VAR
                // Line comment with nSpeed should stay intact
                nSpeed := 10;
                IF NSPEED > 5 THEN
                    nspeed := nSpeed + 1;
                END_IF
            END_PROGRAM

            FUNCTION_BLOCK FB_Other
            VAR
                nSpeed : INT := 42;
            END_VAR
                nSpeed := nSpeed + 2;
            END_FUNCTION_BLOCK
        """.trimIndent()

        val stVf = createTempVirtualFile("$dir/PRG_Drive.st", originalCode.replace("<caret>", ""))
        val caretOffset = originalCode.indexOf("<caret>")
        onEdt {
            fixture.configureFromExistingVirtualFile(stVf)
            fixture.editor.caretModel.moveToOffset(caretOffset)
            fixture.renameElementAtCaret("nVelocity")
        }

        val updatedText = onEdt { fixture.editor.document.text }
        val expected = """
            (* Comment mentioning nSpeed and NSPEED must remain unchanged *)
            PROGRAM PRG_Drive
            VAR
                nVelocity : INT := 0;
                sLabel : STRING := 'nSpeed';
                sWide : WSTRING := "NSPEED";
            END_VAR
                // Line comment with nSpeed should stay intact
                nVelocity := 10;
                IF nVelocity > 5 THEN
                    nVelocity := nVelocity + 1;
                END_IF
            END_PROGRAM

            FUNCTION_BLOCK FB_Other
            VAR
                nSpeed : INT := 42;
            END_VAR
                nSpeed := nSpeed + 2;
            END_FUNCTION_BLOCK
        """.trimIndent()
        assertEquals(expected, updatedText)
    }

    @Test
    fun `StRenamePsiElementProcessor supports StNamedElement TcResolvedSymbolElement TcProjectedNavigationTarget and rejects TcBuiltinDocElement`() {
        val processor = StRenamePsiElementProcessor()

        val builtinTon = TcBuiltinCatalog.findType("TON")!!
        val builtinElement = TcBuiltinDocElement(PsiManager.getInstance(fixture.project), typeSymbol = builtinTon)
        assertFalse(processor.canProcessElement(builtinElement))

        val dir = "rename_proc_${caseCounter.incrementAndGet()}"
        val pouVf = createTempVirtualFile("$dir/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val gvlVf = createTempVirtualFile("$dir/GVL_Plant.TcGVL", loadFixtureBytes("GVL_Plant.TcGVL"))
        val mainVf = createTempVirtualFile("$dir/MAIN.TcPOU", loadFixtureBytes("MAIN.TcPOU"))

        val mainEditor = openProjectedEditor(mainVf)
        try {
            val crossFileTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(mainEditor, "GVL_Plant.sPlantName", "sPlantName"),
            )
            assertTrue(processor.canProcessElement(crossFileTarget))

            val sameFileProjected = assertInstanceOf(
                TcProjectedNavigationTarget::class.java,
                resolveTargetInProjectedEditor(mainEditor, "bInitLogged := TRUE;", "bInitLogged"),
            )
            assertTrue(read { processor.canProcessElement(sameFileProjected) })
            read {
                assertInstanceOf(StVarNameDecl::class.java, processor.substituteElementToRename(sameFileProjected, mainEditor.editor))
                assertTrue(processor.canProcessElement(sameFileProjected.targetElement))
            }

            // Confirm RenamePsiElementProcessor.forElement selects StRenamePsiElementProcessor and rejects builtin
            read {
                assertInstanceOf(StRenamePsiElementProcessor::class.java, RenamePsiElementProcessor.forElement(crossFileTarget))
                assertFalse(RenamePsiElementProcessor.forElement(builtinElement) is StRenamePsiElementProcessor)
            }
            // Keep unused variables referenced cleanly
            assertTrue(pouVf.isValid && gvlVf.isValid)
        } finally {
            disposeEditors(mainEditor)
        }
    }

    // =========================================================================
    // (c) Cross-file rename across real .TcPOU, .TcDUT, .TcGVL files
    // =========================================================================

    @Test
    fun `cross-file rename updates GVL variable, DUT struct field, and Enum value while preserving XML metadata`() {
        val dir = "rename_cross_symbols_${caseCounter.incrementAndGet()}"
        val gvlVf = createTempVirtualFile("$dir/GVLs/GVL_Plant.TcGVL", loadFixtureBytes("GVL_Plant.TcGVL"))
        val dutStructVf = createTempVirtualFile("$dir/DUTs/ST_DriveState.TcDUT", loadFixtureBytes("ST_DriveState.TcDUT"))
        val dutEnumVf = createTempVirtualFile("$dir/DUTs/E_MachineMode.TcDUT", loadFixtureBytes("E_MachineMode.TcDUT"))
        val fbVf = createTempVirtualFile("$dir/POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val fcVf = createTempVirtualFile("$dir/POUs/FC_ScaleValue.TcPOU", loadFixtureBytes("FC_ScaleValue.TcPOU"))
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", loadFixtureBytes("MAIN.TcPOU"))

        val mainEditor = openProjectedEditor(mainVf)
        val gvlEditor = openProjectedEditor(gvlVf)
        val syncService = TcDocumentSyncService.getInstance(fixture.project)

        try {
            // 1. Rename GVL variable: GVL_Plant.fMaxLineSpeed -> GVL_Plant.fPeakLineSpeed
            val gvlVarTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(mainEditor, "fOutMax := GVL_Plant.fMaxLineSpeed", "fMaxLineSpeed"),
            )
            runRenameProcessor(gvlVarTarget, "fPeakLineSpeed")

            assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, gvlEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, syncService.getStatus(mainVf))

            val gvlXml = readDiskString(gvlVf)
            assertTrue(gvlXml.contains("fPeakLineSpeed : LREAL := 120.0;"))
            assertFalse(gvlXml.contains("fMaxLineSpeed"))
            assertTrue(gvlXml.contains("""Id="{1a2b3c4d-7777-4aaa-8bbb-000000000007}""""))
            assertTrue(gvlXml.contains("""ProductVersion="3.1.4026.0""""))
            val reparsedGvl = assertInstanceOf(TcGvlModel::class.java, TcXmlParser.parseBytes(readDiskBytes(gvlVf)))
            assertEquals("GVL_Plant", reparsedGvl.name)
            assertTrue(reparsedGvl.qualifiedOnly)

            val fbXmlAfterGvl = readDiskString(fbVf)
            assertTrue(fbXmlAfterGvl.contains("ELSIF TargetSpeed > GVL_Plant.fPeakLineSpeed THEN"))
            assertTrue(fbXmlAfterGvl.contains("fClamped := GVL_Plant.fPeakLineSpeed;"))
            assertFalse(fbXmlAfterGvl.contains("fMaxLineSpeed"))

            val mainXmlAfterGvl = readDiskString(mainVf)
            assertTrue(mainXmlAfterGvl.contains("fOutMax := GVL_Plant.fPeakLineSpeed"))
            assertTrue(onEdt { mainEditor.getStDocument().text }.contains("fOutMax := GVL_Plant.fPeakLineSpeed"))

            // 2. Rename DUT struct field: ST_DriveState.fActualVelocity -> ST_DriveState.fMeasuredVelocity
            val fbEditor = openProjectedEditor(fbVf)
            try {
                val fieldTarget = assertInstanceOf(
                    TcResolvedSymbolElement::class.java,
                    resolveTargetInProjectedEditor(fbEditor, "DriveState.fActualVelocity := _fActualSpeed;", "fActualVelocity"),
                )
                runRenameProcessor(fieldTarget, "fMeasuredVelocity")

                val dutXml = readDiskString(dutStructVf)
                assertTrue(dutXml.contains("fMeasuredVelocity : LREAL;"))
                assertFalse(dutXml.contains("fActualVelocity"))
                assertTrue(dutXml.contains("""Id="{1a2b3c4d-4444-4aaa-8bbb-000000000004}""""))
                assertTrue(dutXml.contains("""ProductVersion="3.1.4026.0""""))
                val reparsedDut = assertInstanceOf(TcDutModel::class.java, TcXmlParser.parseBytes(readDiskBytes(dutStructVf)))
                assertEquals("ST_DriveState", reparsedDut.name)

                val fbXmlAfterField = readDiskString(fbVf)
                assertTrue(fbXmlAfterField.contains("DriveState.fMeasuredVelocity := _fActualSpeed;"))
                assertFalse(fbXmlAfterField.contains("fActualVelocity"))
                assertEquals(TcSyncStatus.CLEAN, fbEditor.getSyncStatus())

                // 3. Rename Enum value: E_MachineMode.Auto -> E_MachineMode.Automatic
                val enumValTarget = assertInstanceOf(
                    TcResolvedSymbolElement::class.java,
                    resolveTargetInProjectedEditor(mainEditor, "eMode = E_MachineMode.Auto", "Auto"),
                )
                runRenameProcessor(enumValTarget, "Automatic")

                val enumXml = readDiskString(dutEnumVf)
                assertTrue(enumXml.contains("Automatic := 2,"))
                assertTrue(enumXml.contains("""Id="{1a2b3c4d-5555-4aaa-8bbb-000000000005}""""))
                assertTrue(enumXml.contains("""ProductVersion="3.1.4026.0""""))

                val mainXmlAfterEnum = readDiskString(mainVf)
                assertTrue(mainXmlAfterEnum.contains("E_MachineMode.Automatic"))
                assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())

                // Symbol service reflects updated symbols
                val updatedSymbol = TcSymbolService.getInstance(fixture.project)
                    .findGlobalVariableInGvl("GVL_Plant", "fPeakLineSpeed")
                assertNotNull(updatedSymbol)
                assertNull(
                    TcSymbolService.getInstance(fixture.project)
                        .findGlobalVariableInGvl("GVL_Plant", "fMaxLineSpeed"),
                )
                assertTrue(fcVf.isValid)
            } finally {
                disposeEditors(fbEditor)
            }
        } finally {
            disposeEditors(mainEditor, gvlEditor)
        }
    }

    @Test
    fun `cross-file rename updates FB method, property, and FB type name while preserving GUIDs, Folder, and LineIds`() {
        val dir = "rename_pou_members_${caseCounter.incrementAndGet()}"
        createTempVirtualFile("$dir/GVLs/GVL_Plant.TcGVL", loadFixtureBytes("GVL_Plant.TcGVL"))
        createTempVirtualFile("$dir/DUTs/ST_DriveState.TcDUT", loadFixtureBytes("ST_DriveState.TcDUT"))
        createTempVirtualFile("$dir/DUTs/E_MachineMode.TcDUT", loadFixtureBytes("E_MachineMode.TcDUT"))
        createTempVirtualFile("$dir/POUs/FC_ScaleValue.TcPOU", loadFixtureBytes("FC_ScaleValue.TcPOU"))
        val fbVf = createTempVirtualFile("$dir/POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", loadFixtureBytes("MAIN.TcPOU"))

        val fbEditor = openProjectedEditor(fbVf)
        val mainEditor = openProjectedEditor(mainVf)

        try {
            // 1. Rename Method: FB_Conveyor.Reset -> FB_Conveyor.ResetDrive
            val resetMethodDecl = onEdt {
                PsiDocumentManager.getInstance(fixture.project).commitDocument(fbEditor.getStDocument())
                read {
                    val psi = PsiDocumentManager.getInstance(fixture.project).getPsiFile(fbEditor.getStDocument())!!
                    PsiTreeUtil.collectElementsOfType(psi, StMethodDecl::class.java)
                        .first { it.name == "Reset" }
                }
            }
            runRenameProcessor(resetMethodDecl, "ResetDrive")

            val fbXmlAfterMethod = readDiskString(fbVf)
            assertTrue(fbXmlAfterMethod.contains("""<Method Name="ResetDrive" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000011}" FolderPath="Methods\">"""))
            assertTrue(fbXmlAfterMethod.contains("""<LineIds Name="FB_Conveyor.ResetDrive">"""))
            assertTrue(fbXmlAfterMethod.contains("""<Folder Name="Methods" Id="{1a2b3c4d-2222-4aaa-8bbb-0000000000f1}" />"""))
            assertTrue(fbXmlAfterMethod.contains("METHOD PUBLIC ResetDrive : BOOL"))
            assertTrue(fbXmlAfterMethod.contains("ResetDrive := TRUE;"))
            assertTrue(fbXmlAfterMethod.contains("ResetDrive();"))
            assertEquals(TcSyncStatus.CLEAN, fbEditor.getSyncStatus())

            // 2. Rename Property: FB_Conveyor.TargetSpeed -> FB_Conveyor.SetpointSpeed
            val propTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(mainEditor, "fbConveyor.TargetSpeed := fScaledSpeed;", "TargetSpeed"),
            )
            runRenameProcessor(propTarget, "SetpointSpeed")

            val fbXmlAfterProp = readDiskString(fbVf)
            assertTrue(fbXmlAfterProp.contains("""<Property Name="SetpointSpeed" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000021}">"""))
            assertTrue(fbXmlAfterProp.contains("""<Get Name="Get" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000022}">"""))
            assertTrue(fbXmlAfterProp.contains("""<Set Name="Set" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000023}">"""))
            assertTrue(fbXmlAfterProp.contains("""<LineIds Name="FB_Conveyor.SetpointSpeed.Get">"""))
            assertTrue(fbXmlAfterProp.contains("""<LineIds Name="FB_Conveyor.SetpointSpeed.Set">"""))
            assertTrue(fbXmlAfterProp.contains("SetpointSpeed := _fTargetSpeed;"))
            assertTrue(fbXmlAfterProp.contains("SetpointSpeed := fRequestedSpeed;"))

            val mainXmlAfterProp = readDiskString(mainVf)
            assertTrue(mainXmlAfterProp.contains("fbConveyor.SetpointSpeed := fScaledSpeed;"))
            assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())

            // 3. Rename FB Type: FB_Conveyor -> FB_MainConveyor
            val fbDecl = onEdt {
                PsiDocumentManager.getInstance(fixture.project).commitDocument(fbEditor.getStDocument())
                read {
                    val psi = PsiDocumentManager.getInstance(fixture.project).getPsiFile(fbEditor.getStDocument())!!
                    PsiTreeUtil.collectElementsOfType(psi, StFunctionBlockDecl::class.java)
                        .first { it.name == "FB_Conveyor" }
                }
            }
            runRenameProcessor(fbDecl, "FB_MainConveyor")

            val fbXmlAfterPou = readDiskString(fbVf)
            assertTrue(fbXmlAfterPou.contains("""ProductVersion="3.1.4026.0""""))
            assertTrue(fbXmlAfterPou.contains("""<POU Name="FB_MainConveyor" Id="{1a2b3c4d-2222-4aaa-8bbb-000000000002}" SpecialFunc="None">"""))
            assertTrue(fbXmlAfterPou.contains("FUNCTION_BLOCK PUBLIC FB_MainConveyor EXTENDS FB_BaseUnit IMPLEMENTS I_Conveyor"))
            assertTrue(fbXmlAfterPou.contains("""<LineIds Name="FB_MainConveyor">"""))
            assertTrue(fbXmlAfterPou.contains("""<LineIds Name="FB_MainConveyor.ResetDrive">"""))
            assertTrue(fbXmlAfterPou.contains("""<LineIds Name="FB_MainConveyor.SetpointSpeed.Get">"""))
            assertTrue(fbXmlAfterPou.contains("""<LineIds Name="FB_MainConveyor.SetpointSpeed.Set">"""))
            assertTrue(fbXmlAfterPou.contains("""<LineIds Name="FB_MainConveyor.Act_EmergencyStop">"""))
            assertTrue(fbXmlAfterPou.contains("""<Folder Name="Methods" Id="{1a2b3c4d-2222-4aaa-8bbb-0000000000f1}" />"""))

            val reparsedFb = assertInstanceOf(TcPouModel::class.java, TcXmlParser.parseBytes(readDiskBytes(fbVf)))
            assertEquals("FB_MainConveyor", reparsedFb.name)
            assertEquals("{1a2b3c4d-2222-4aaa-8bbb-000000000002}", reparsedFb.id)

            val mainXmlAfterPou = readDiskString(mainVf)
            assertTrue(mainXmlAfterPou.contains("fbConveyor : FB_MainConveyor;"))
            assertTrue(mainXmlAfterPou.contains("""<POU Name="MAIN" Id="{1a2b3c4d-1111-4aaa-8bbb-000000000001}" SpecialFunc="None">"""))
            assertEquals(TcSyncStatus.CLEAN, fbEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())
        } finally {
            disposeEditors(fbEditor, mainEditor)
        }
    }

    // =========================================================================
    // (d) Atomic rollback on structural error / unsplitable state
    // =========================================================================

    @Test
    fun `atomic rollback leaves zero files modified on disk and open buffers intact when an open buffer has a structural error`() {
        val dir = "rename_rollback_open_${caseCounter.incrementAndGet()}"
        val gvlOriginalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val fbOriginalBytes = loadFixtureBytes("FB_Conveyor.TcPOU")
        val mainOriginalBytes = loadFixtureBytes("MAIN.TcPOU")

        val gvlVf = createTempVirtualFile("$dir/GVLs/GVL_Plant.TcGVL", gvlOriginalBytes)
        val fbVf = createTempVirtualFile("$dir/POUs/FB_Conveyor.TcPOU", fbOriginalBytes)
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", mainOriginalBytes)

        val gvlEditor = openProjectedEditor(gvlVf)
        val fbEditor = openProjectedEditor(fbVf)
        val mainEditor = openProjectedEditor(mainVf)

        try {
            val gvlInitialText = onEdt { gvlEditor.getStDocument().text }
            val mainInitialText = onEdt { mainEditor.getStDocument().text }

            // Break FB_Conveyor's projected ST buffer with an unclosed VAR block while keeping GVL_Plant.fMaxLineSpeed
            val brokenFbText = onEdt { fbEditor.getStDocument().text } + "\nVAR\n    nBroken : INT;\n"
            runOnEdt {
                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    fbEditor.getStDocument().setText(brokenFbText)
                }
            }

            val gvlVarTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(mainEditor, "fOutMax := GVL_Plant.fMaxLineSpeed", "fMaxLineSpeed"),
            )

            assertThrows(IncorrectOperationException::class.java) {
                TcCrossFileRenamer.rename(fixture.project, gvlVarTarget, "fSafeMaxSpeed")
            }
            val handlerError = assertThrows(RuntimeException::class.java) {
                runRenameProcessor(gvlVarTarget, "fSafeMaxSpeed")
            }
            assertTrue(
                handlerError is CommonRefactoringUtil.RefactoringErrorHintException ||
                    handlerError.cause is IncorrectOperationException,
            )

            // ZERO files on disk may be modified
            assertArrayEquals(gvlOriginalBytes, readDiskBytes(gvlVf))
            assertArrayEquals(fbOriginalBytes, readDiskBytes(fbVf))
            assertArrayEquals(mainOriginalBytes, readDiskBytes(mainVf))

            // Open buffers must remain completely intact
            assertEquals(gvlInitialText, onEdt { gvlEditor.getStDocument().text })
            assertEquals(brokenFbText, onEdt { fbEditor.getStDocument().text })
            assertEquals(mainInitialText, onEdt { mainEditor.getStDocument().text })
            assertEquals(TcSyncStatus.CLEAN, gvlEditor.getSyncStatus())
            assertEquals(TcSyncStatus.CLEAN, mainEditor.getSyncStatus())
        } finally {
            disposeEditors(gvlEditor, fbEditor, mainEditor)
        }
    }

    @Test
    fun `atomic rollback leaves zero files modified on disk when a closed XML file has an unsplitable ST block`() {
        val dir = "rename_rollback_closed_${caseCounter.incrementAndGet()}"
        val gvlOriginalBytes = loadFixtureBytes("GVL_Plant.TcGVL")
        val mainOriginalBytes = loadFixtureBytes("MAIN.TcPOU")
        val brokenPouXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1" ProductVersion="3.1.4026.0">
              <POU Name="FB_Broken" Id="{aaaaaaaa-bbbb-cccc-dddd-000000000099}" SpecialFunc="None">
                <Declaration><![CDATA[FUNCTION_BLOCK FB_Broken
            VAR
                fLimit : LREAL := GVL_Plant.fMaxLineSpeed;
            (* Intentionally missing END_VAR to make TcStSplitter return StructuralError *)]]></Declaration>
                <Implementation>
                  <ST><![CDATA[fLimit := GVL_Plant.fMaxLineSpeed;]]></ST>
                </Implementation>
              </POU>
            </TcPlcObject>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val gvlVf = createTempVirtualFile("$dir/GVLs/GVL_Plant.TcGVL", gvlOriginalBytes)
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", mainOriginalBytes)
        val brokenVf = createTempVirtualFile("$dir/POUs/FB_Broken.TcPOU", brokenPouXml)

        val mainEditor = openProjectedEditor(mainVf)
        try {
            val gvlVarTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveTargetInProjectedEditor(mainEditor, "fOutMax := GVL_Plant.fMaxLineSpeed", "fMaxLineSpeed"),
            )

            assertThrows(IncorrectOperationException::class.java) {
                TcCrossFileRenamer.rename(fixture.project, gvlVarTarget, "fSafeMaxSpeed")
            }
            val handlerError = assertThrows(RuntimeException::class.java) {
                runRenameProcessor(gvlVarTarget, "fSafeMaxSpeed")
            }
            assertTrue(
                handlerError is CommonRefactoringUtil.RefactoringErrorHintException ||
                    handlerError.cause is IncorrectOperationException,
            )

            // ZERO files on disk may be modified
            assertArrayEquals(gvlOriginalBytes, readDiskBytes(gvlVf))
            assertArrayEquals(mainOriginalBytes, readDiskBytes(mainVf))
            assertArrayEquals(brokenPouXml, readDiskBytes(brokenVf))
        } finally {
            disposeEditors(mainEditor)
        }
    }
}
