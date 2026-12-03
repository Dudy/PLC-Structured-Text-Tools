package de.podolak.tools.twincat.st.resolve

import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordOccurrence
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.patterns.ElementPattern
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReferenceProvider
import com.intellij.psi.PsiReferenceRegistrar
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.util.ProcessingContext
import com.intellij.util.ThrowableRunnable
import de.podolak.tools.twincat.st.editor.TcStFileEditor
import de.podolak.tools.twincat.st.editor.TcStFileEditorProvider
import de.podolak.tools.twincat.st.index.TcSymbolKind
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.psi.StActionDecl
import de.podolak.tools.twincat.st.psi.StAliasTypeDef
import de.podolak.tools.twincat.st.psi.StEnumTypeDef
import de.podolak.tools.twincat.st.psi.StEnumValue
import de.podolak.tools.twincat.st.psi.StFile
import de.podolak.tools.twincat.st.psi.StFunctionBlockDecl
import de.podolak.tools.twincat.st.psi.StFunctionDecl
import de.podolak.tools.twincat.st.psi.StInterfaceDecl
import de.podolak.tools.twincat.st.psi.StMemberAccessExpr
import de.podolak.tools.twincat.st.psi.StMethodDecl
import de.podolak.tools.twincat.st.psi.StNamedElement
import de.podolak.tools.twincat.st.psi.StProgramDecl
import de.podolak.tools.twincat.st.psi.StPropertyDecl
import de.podolak.tools.twincat.st.psi.StQualifiedName
import de.podolak.tools.twincat.st.psi.StRefExpr
import de.podolak.tools.twincat.st.psi.StStructTypeDef
import de.podolak.tools.twincat.st.psi.StUnionTypeDef
import de.podolak.tools.twincat.st.psi.StVarNameDecl
import org.junit.jupiter.api.AfterAll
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
class StResolveAndDocTest {

    private lateinit var fixture: CodeInsightTestFixture
    private val caseCounter = AtomicInteger(0)

    private val gotoHandler = StGotoDeclarationHandler()
    private val findUsagesProvider = StFindUsagesProvider()
    private val docProvider = StDocumentationProvider()

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StResolveAndDocTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()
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

    private fun psiName(element: PsiElement?): String? =
        read { (element as? StNamedElement)?.name }

    private fun loadFixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/fixtures/$name")?.use { it.readAllBytes() }
            ?: error("Missing fixture resource: /fixtures/$name")

    private fun createTempVirtualFile(relativePath: String, bytes: ByteArray): VirtualFile =
        onEdt {
            val vf = fixture.tempDirFixture.createFile(relativePath)
            WriteAction.run<IOException> {
                vf.setBinaryContent(bytes)
            }
            vf
        }

    private fun createTempVirtualFile(relativePath: String, text: String): VirtualFile =
        createTempVirtualFile(relativePath, text.toByteArray(StandardCharsets.UTF_8))

    private fun resolveAtMarker(codeWithCaret: String, fileName: String = "Test.st"): PsiElement? {
        val caretOffset = codeWithCaret.indexOf("<caret>")
        require(caretOffset >= 0) { "Missing <caret> marker in test snippet" }
        val cleanCode = codeWithCaret.replace("<caret>", "")
        return onEdt {
            val psiFile = fixture.configureByText(fileName, cleanCode)
            ReadAction.compute<PsiElement?, RuntimeException> {
                val leaf = psiFile.findElementAt(caretOffset)
                gotoHandler.getGotoDeclarationTargets(leaf, caretOffset, fixture.editor)?.firstOrNull()
            }
        }
    }

    private fun customDocTargetAtMarker(codeWithCaret: String, fileName: String = "Test.st"): Pair<PsiElement?, PsiElement?> {
        val caretOffset = codeWithCaret.indexOf("<caret>")
        require(caretOffset >= 0) { "Missing <caret> marker in test snippet" }
        val cleanCode = codeWithCaret.replace("<caret>", "")
        return onEdt {
            val psiFile = fixture.configureByText(fileName, cleanCode)
            ReadAction.compute<Pair<PsiElement?, PsiElement?>, RuntimeException> {
                val leaf = psiFile.findElementAt(caretOffset)
                val target = docProvider.getCustomDocumentationElement(fixture.editor, psiFile, leaf, caretOffset)
                target to leaf
            }
        }
    }

    // =========================================================================
    // 1. Same-File Scope, Parameters, Case-Insensitivity & Chained Access
    // =========================================================================

    @Test
    fun `resolves local variables, parameters, implicit method return, FOR loop var, and case-insensitive names`() {
        val code = """
            FUNCTION_BLOCK FB_Drive
            VAR_INPUT
                bEnable : BOOL;
            END_VAR
            VAR_OUTPUT
                bReady : BOOL;
            END_VAR
            VAR
                _nCounter : INT;
                _i : INT;
            END_VAR
            METHOD PUBLIC Compute : BOOL
            VAR_INPUT
                nTarget : INT;
            END_VAR
            VAR
                nLocal : INT;
            END_VAR
                nLocal := nTarget + _nCounter;
                FOR _i := 1 TO 10 DO
                    bReady := BENABLE;
                END_FOR
                COMPUTE := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()

        // Local var inside method
        val resolvedLocal = resolveAtMarker(
            code.replace("nLocal := nTarget", "<caret>nLocal := nTarget"),
        )
        assertInstanceOf(StVarNameDecl::class.java, resolvedLocal)
        assertEquals("nLocal", psiName(resolvedLocal))

        // Method VAR_INPUT parameter
        val resolvedParam = resolveAtMarker(
            code.replace("nLocal := nTarget", "nLocal := <caret>nTarget"),
        )
        assertInstanceOf(StVarNameDecl::class.java, resolvedParam)
        assertEquals("nTarget", psiName(resolvedParam))

        // Enclosing FB member variable
        val resolvedMemberVar = resolveAtMarker(
            code.replace("_nCounter;", "<caret>_nCounter;"),
        )
        assertInstanceOf(StVarNameDecl::class.java, resolvedMemberVar)
        assertEquals("_nCounter", psiName(resolvedMemberVar))

        // Case-insensitive reference to VAR_INPUT BENABLE -> bEnable
        val resolvedInputCase = resolveAtMarker(
            code.replace("BENABLE;", "<caret>BENABLE;"),
        )
        assertInstanceOf(StVarNameDecl::class.java, resolvedInputCase)
        assertEquals("bEnable", psiName(resolvedInputCase))

        // FOR loop variable
        val resolvedForVar = resolveAtMarker(
            code.replace("FOR _i :=", "FOR <caret>_i :="),
        )
        assertInstanceOf(StVarNameDecl::class.java, resolvedForVar)
        assertEquals("_i", psiName(resolvedForVar))

        // Implicit method return assignment (COMPUTE -> Compute)
        val resolvedMethodReturn = resolveAtMarker(
            code.replace("COMPUTE := TRUE;", "<caret>COMPUTE := TRUE;"),
        )
        assertInstanceOf(StMethodDecl::class.java, resolvedMethodReturn)
        assertEquals("Compute", psiName(resolvedMethodReturn))
    }

    @Test
    fun `resolves EXTENDS inheritance, THIS^, SUPER^ override distinction, and IMPLEMENTS`() {
        val code = """
            INTERFACE I_Unit
            METHOD Reset : BOOL
            END_METHOD
            END_INTERFACE

            FUNCTION_BLOCK FB_Base IMPLEMENTS I_Unit
            VAR
                _nBaseCount : INT;
            END_VAR
            METHOD PUBLIC Reset : BOOL
                Reset := TRUE;
            END_METHOD
            METHOD PUBLIC BaseOnly : BOOL
                BaseOnly := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK

            FUNCTION_BLOCK FB_Child EXTENDS FB_Base
            METHOD PUBLIC Reset : BOOL
                _nBaseCount := 0;
                BaseOnly();
                SUPER^.Reset();
                THIS^.Reset();
                THIS^._nBaseCount := 1;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()

        // Implicit inherited variable _nBaseCount
        val baseVar = resolveAtMarker(code.replace("_nBaseCount := 0;", "<caret>_nBaseCount := 0;"))
        assertInstanceOf(StVarNameDecl::class.java, baseVar)
        assertEquals("_nBaseCount", psiName(baseVar))

        // Implicit inherited method BaseOnly()
        val baseMethod = resolveAtMarker(code.replace("BaseOnly();", "<caret>BaseOnly();"))
        assertInstanceOf(StMethodDecl::class.java, baseMethod)
        assertEquals("BaseOnly", psiName(baseMethod))

        // SUPER^.Reset() must resolve strictly to FB_Base.Reset (NOT FB_Child.Reset)
        val superReset = resolveAtMarker(code.replace("SUPER^.Reset();", "SUPER^.<caret>Reset();"))
        val superMethod = assertInstanceOf(StMethodDecl::class.java, superReset)
        assertEquals("Reset", psiName(superMethod))
        assertEquals(
            "FB_Base",
            onEdt { read { PsiTreeUtil.getParentOfType(superMethod, StFunctionBlockDecl::class.java)?.name } },
        )

        // THIS^.Reset() must resolve to overridden FB_Child.Reset
        val thisReset = resolveAtMarker(code.replace("THIS^.Reset();", "THIS^.<caret>Reset();"))
        val thisMethod = assertInstanceOf(StMethodDecl::class.java, thisReset)
        assertEquals("Reset", psiName(thisMethod))
        assertEquals(
            "FB_Child",
            onEdt { read { PsiTreeUtil.getParentOfType(thisMethod, StFunctionBlockDecl::class.java)?.name } },
        )

        // THIS^._nBaseCount resolves to inherited _nBaseCount in FB_Base
        val thisBaseVar = resolveAtMarker(code.replace("THIS^._nBaseCount", "THIS^.<caret>_nBaseCount"))
        assertInstanceOf(StVarNameDecl::class.java, thisBaseVar)
        assertEquals("_nBaseCount", psiName(thisBaseVar))
        assertEquals(read { baseVar!!.textOffset }, read { thisBaseVar!!.textOffset })

        // EXTENDS FB_Base resolves to FB_Base
        val extendsTarget = resolveAtMarker(code.replace("EXTENDS FB_Base", "EXTENDS <caret>FB_Base"))
        assertInstanceOf(StFunctionBlockDecl::class.java, extendsTarget)
        assertEquals("FB_Base", psiName(extendsTarget))

        // IMPLEMENTS I_Unit resolves to I_Unit
        val implTarget = resolveAtMarker(code.replace("IMPLEMENTS I_Unit", "IMPLEMENTS <caret>I_Unit"))
        assertInstanceOf(StInterfaceDecl::class.java, implTarget)
        assertEquals("I_Unit", psiName(implTarget))
    }

    @Test
    fun `resolves chained dot access, POINTER TO deref, ARRAY indexing, named args, and struct init`() {
        val code = """
            TYPE ST_Motor :
            STRUCT
                fSpeed : LREAL;
                bOk : BOOL;
            END_STRUCT
            END_TYPE

            TYPE ST_Axis :
            STRUCT
                stMotor : ST_Motor;
            END_STRUCT
            END_TYPE

            FUNCTION_BLOCK FB_AxisCtrl
            VAR_INPUT
                fSetpoint : LREAL;
            END_VAR
            VAR
                stAxis : ST_Axis;
            END_VAR
            METHOD PUBLIC GetAxis : ST_Axis
                GetAxis := stAxis;
            END_METHOD
            END_FUNCTION_BLOCK

            PROGRAM MAIN
            VAR
                fbCtrl : FB_AxisCtrl;
                pMotor : POINTER TO ST_Motor;
                aAxes : ARRAY[0..3] OF ST_Axis;
                stInit : ST_Motor := (fSpeed := 10.0, bOk := TRUE);
                fOut : LREAL;
            END_VAR
                fbCtrl(fSetpoint := 42.0);
                fOut := fbCtrl.stAxis.stMotor.fSpeed;
                fOut := pMotor^.fSpeed;
                fOut := aAxes[1].stMotor.fSpeed;
                fOut := fbCtrl.GetAxis().stMotor.fSpeed;
            END_PROGRAM
        """.trimIndent()

        val namedArg = resolveAtMarker(code.replace("fSetpoint := 42.0", "<caret>fSetpoint := 42.0"))
        assertInstanceOf(StVarNameDecl::class.java, namedArg)
        assertEquals("fSetpoint", psiName(namedArg))

        val chainedField = resolveAtMarker(code.replace("fbCtrl.stAxis.stMotor.fSpeed;", "fbCtrl.stAxis.stMotor.<caret>fSpeed;"))
        assertInstanceOf(StVarNameDecl::class.java, chainedField)
        assertEquals("fSpeed", psiName(chainedField))

        val expectedOffset = read { chainedField!!.textOffset }

        val ptrField = resolveAtMarker(code.replace("pMotor^.fSpeed;", "pMotor^.<caret>fSpeed;"))
        assertInstanceOf(StVarNameDecl::class.java, ptrField)
        assertEquals("fSpeed", psiName(ptrField))
        assertEquals(expectedOffset, read { ptrField!!.textOffset })

        val arrayField = resolveAtMarker(code.replace("aAxes[1].stMotor.fSpeed;", "aAxes[1].stMotor.<caret>fSpeed;"))
        assertInstanceOf(StVarNameDecl::class.java, arrayField)
        assertEquals("fSpeed", psiName(arrayField))
        assertEquals(expectedOffset, read { arrayField!!.textOffset })

        val callChainField = resolveAtMarker(code.replace("fbCtrl.GetAxis().stMotor.fSpeed;", "fbCtrl.GetAxis().stMotor.<caret>fSpeed;"))
        assertInstanceOf(StVarNameDecl::class.java, callChainField)
        assertEquals("fSpeed", psiName(callChainField))
        assertEquals(expectedOffset, read { callChainField!!.textOffset })

        val structInitField = resolveAtMarker(code.replace("(fSpeed := 10.0", "(<caret>fSpeed := 10.0"))
        assertInstanceOf(StVarNameDecl::class.java, structInitField)
        assertEquals("fSpeed", psiName(structInitField))
        assertEquals(expectedOffset, read { structInitField!!.textOffset })
    }

    // =========================================================================
    // 2. Cross-File Resolution Across .TcPOU / .TcDUT / .TcGVL & qualified_only
    // =========================================================================

    @Test
    fun `resolves cross-file Go-To-Definition across real TcPOU, TcDUT, TcGVL fixtures and navigates TcStFileEditor`() {
        val dir = "cross_${caseCounter.incrementAndGet()}"
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", loadFixtureBytes("MAIN.TcPOU"))
        val fbVf = createTempVirtualFile("$dir/POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val fcVf = createTempVirtualFile("$dir/POUs/FC_ScaleValue.TcPOU", loadFixtureBytes("FC_ScaleValue.TcPOU"))
        val dutStructVf = createTempVirtualFile("$dir/DUTs/ST_DriveState.TcDUT", loadFixtureBytes("ST_DriveState.TcDUT"))
        val dutEnumVf = createTempVirtualFile("$dir/DUTs/E_MachineMode.TcDUT", loadFixtureBytes("E_MachineMode.TcDUT"))
        val gvlVf = createTempVirtualFile("$dir/GVLs/GVL_Plant.TcGVL", loadFixtureBytes("GVL_Plant.TcGVL"))

        // Also add a qualified_only GVL & unqualified GVL to verify qualification rules
        val gvlQualifiedXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1">
              <GVL Name="GVL_Strict" Id="{11111111-1111-1111-1111-111111111111}">
                <Declaration><![CDATA[{attribute 'qualified_only'}
            VAR_GLOBAL
                nSecretCode : INT := 99;
            END_VAR]]></Declaration>
              </GVL>
            </TcPlcObject>
        """.trimIndent()
        val gvlOpenXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <TcPlcObject Version="1.1.0.1">
              <GVL Name="GVL_Open" Id="{22222222-2222-2222-2222-222222222222}">
                <Declaration><![CDATA[VAR_GLOBAL
                nOpenCounter : INT := 1;
            END_VAR]]></Declaration>
              </GVL>
            </TcPlcObject>
        """.trimIndent()
        val gvlStrictVf = createTempVirtualFile("$dir/GVLs/GVL_Strict.TcGVL", gvlQualifiedXml)
        val gvlOpenVf = createTempVirtualFile("$dir/GVLs/GVL_Open.TcGVL", gvlOpenXml)

        val provider = TcStFileEditorProvider()
        val mainEditor = onEdt { provider.createEditor(fixture.project, mainVf) as TcStFileEditor }
        try {
            // Check Go-To-Definition from inside projected MAIN.TcPOU!
            val mainPsi = onEdt {
                ReadAction.compute<PsiFile, RuntimeException> {
                    PsiDocumentManager.getInstance(fixture.project).getPsiFile(mainEditor.getStDocument())!!
                }
            }
            val mainText = onEdt { mainEditor.getStDocument().text }

            fun resolveInMain(snippet: String, needle: String): PsiElement? {
                val baseIdx = mainText.indexOf(snippet)
                assertTrue(baseIdx >= 0, "Missing snippet '$snippet' in projected MAIN.TcPOU")
                val needleIdx = snippet.indexOf(needle)
                assertTrue(needleIdx >= 0)
                val offset = baseIdx + needleIdx
                return onEdt {
                    ReadAction.compute<PsiElement?, RuntimeException> {
                        val leaf = mainPsi.findElementAt(offset)
                        gotoHandler.getGotoDeclarationTargets(leaf, offset, mainEditor.editor)?.firstOrNull()
                    }
                }
            }

            // 1) Cross-file FB type reference: fbConveyor : FB_Conveyor;
            val fbTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("fbConveyor : FB_Conveyor;", "FB_Conveyor"),
            )
            assertEquals("FB_Conveyor", fbTarget.name)
            assertEquals(fbVf, fbTarget.targetFile)

            // 2) Cross-file STRUCT type reference: stDriveState : ST_DriveState;
            val dutTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("stDriveState : ST_DriveState;", "ST_DriveState"),
            )
            assertEquals("ST_DriveState", dutTarget.name)
            assertEquals(dutStructVf, dutTarget.targetFile)

            // 3) Cross-file ENUM value: E_MachineMode.Auto
            val enumValTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("eMode = E_MachineMode.Auto", "Auto"),
            )
            assertEquals("Auto", enumValTarget.name)
            assertEquals(dutEnumVf, enumValTarget.targetFile)

            // 4) Cross-file GVL variable: GVL_Plant.sPlantName
            val gvlVarTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("GVL_Plant.sPlantName", "sPlantName"),
            )
            assertEquals("sPlantName", gvlVarTarget.name)
            assertEquals(gvlVf, gvlVarTarget.targetFile)

            // 5) Cross-file FUNCTION call & named parameter: FC_ScaleValue(fRawValue := ...)
            val fcTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("fScaledSpeed := FC_ScaleValue(", "FC_ScaleValue"),
            )
            assertEquals("FC_ScaleValue", fcTarget.name)
            assertEquals(fcVf, fcTarget.targetFile)

            val fcParamTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("fRawValue := 16384.0", "fRawValue"),
            )
            assertEquals("fRawValue", fcParamTarget.name)
            assertEquals(fcVf, fcParamTarget.targetFile)

            // 6) Cross-file FB Property & Action: fbConveyor.TargetSpeed, fbConveyor.Act_EmergencyStop()
            val propTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("fbConveyor.TargetSpeed :=", "TargetSpeed"),
            )
            assertEquals("TargetSpeed", propTarget.name)
            assertEquals(fbVf, propTarget.targetFile)

            val actionTarget = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInMain("fbConveyor.Act_EmergencyStop();", "Act_EmergencyStop"),
            )
            assertEquals("Act_EmergencyStop", actionTarget.name)
            assertEquals(fbVf, actionTarget.targetFile)

            // 7) Same-file target inside projected MAIN.TcPOU wraps in TcProjectedNavigationTarget
            val sameFileTarget = assertInstanceOf(
                TcProjectedNavigationTarget::class.java,
                resolveInMain("bInitLogged := TRUE;", "bInitLogged"),
            )
            assertEquals("bInitLogged", read { sameFileTarget.name })
            assertEquals(mainVf, sameFileTarget.backingFile)

            // 8) Navigate to cross-file TcResolvedSymbolElement opens/navigates cleanly
            assertTrue(propTarget.canNavigate())
            runOnEdt {
                propTarget.navigate(true)
            }
            val openedEditor = FileEditorManager.getInstance(fixture.project).getSelectedEditor(fbVf)
            if (openedEditor is TcStFileEditor) {
                val caretLine = onEdt { openedEditor.editor.caretModel.logicalPosition.line + 1 }
                assertEquals(propTarget.location!!.stLine, caretLine)
            }

            // 9) Qualified vs unqualified GVL access in caller file
            val gvlCallerCode = """
                PROGRAM P_TestGvl
                VAR
                    a : INT;
                    b : INT;
                    c : INT;
                END_VAR
                    a := GVL_Strict.nSecretCode;
                    b := nSecretCode;
                    c := nOpenCounter;
                END_PROGRAM
            """.trimIndent()
            val callerVf = createTempVirtualFile("$dir/POUs/P_TestGvl.st", gvlCallerCode)

            fun resolveInCaller(needle: String): PsiElement? {
                val offset = gvlCallerCode.indexOf(needle)
                assertTrue(offset >= 0)
                return onEdt {
                    fixture.configureFromExistingVirtualFile(callerVf)
                    read {
                        val psiFile = com.intellij.psi.PsiManager.getInstance(fixture.project).findFile(callerVf)!!
                        val leaf = psiFile.findElementAt(offset)
                        gotoHandler.getGotoDeclarationTargets(leaf, offset, fixture.editor)?.firstOrNull()
                    }
                }
            }

            val qualifiedStrict = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInCaller("nSecretCode;"),
            )
            assertEquals("nSecretCode", qualifiedStrict.name)
            assertEquals(gvlStrictVf, qualifiedStrict.targetFile)

            // Unqualified access to qualified_only GVL variable MUST NOT resolve
            val unqualifiedStrictOffset = gvlCallerCode.indexOf("b := nSecretCode;") + "b := ".length
            val unqualifiedStrict = onEdt {
                fixture.configureFromExistingVirtualFile(callerVf)
                read {
                    val psiFile = com.intellij.psi.PsiManager.getInstance(fixture.project).findFile(callerVf)!!
                    val leaf = psiFile.findElementAt(unqualifiedStrictOffset)
                    gotoHandler.getGotoDeclarationTargets(leaf, unqualifiedStrictOffset, fixture.editor)?.firstOrNull()
                }
            }
            assertNull(unqualifiedStrict, "Unqualified reference to {attribute 'qualified_only'} GVL variable must not resolve")

            // Unqualified access to non-qualified_only GVL variable MUST resolve
            val unqualifiedOpen = assertInstanceOf(
                TcResolvedSymbolElement::class.java,
                resolveInCaller("nOpenCounter;"),
            )
            assertEquals("nOpenCounter", unqualifiedOpen.name)
            assertEquals(gvlOpenVf, unqualifiedOpen.targetFile)
        } finally {
            runOnEdt {
                FileEditorManager.getInstance(fixture.project).closeFile(fbVf)
                if (!Disposer.isDisposed(mainEditor)) {
                    Disposer.dispose(mainEditor)
                }
            }
        }
    }

    // =========================================================================
    // 3. ReferenceContributor, StReference & Builtins
    // =========================================================================

    @Test
    fun `StReferenceContributor and StReference resolve user symbols and Beckhoff builtins`() {
        val code = """
            PROGRAM MAIN
            VAR
                fbTon : TON;
                bOut : BOOL;
                fVal : LREAL;
                pMem : PVOID;
            END_VAR
                fbTon(IN := TRUE, PT := T#1s);
                bOut := fbTon.Q;
                ADSLOGSTR(msgCtrlMask := ADSLOG_MSGTYPE_HINT, msgFmtStr := '%s', strArg := 'hi');
                pMem := ADR(bOut);
                fVal := INT_TO_LREAL(42);
            END_PROGRAM
        """.trimIndent()

        // Builtin FB type TON
        val tonType = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("fbTon : TON;", "fbTon : <caret>TON;")),
        )
        assertEquals("TON", tonType.name)
        assertEquals(TcSymbolKind.BUILTIN_FB, tonType.typeSymbol?.kind)

        // Builtin FB member fbTon.Q
        val tonQ = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("fbTon.Q;", "fbTon.<caret>Q;")),
        )
        assertEquals("Q", tonQ.name)
        assertEquals("TON", tonQ.ownerType?.name)

        // Builtin function ADSLOGSTR & constant ADSLOG_MSGTYPE_HINT
        val adsLog = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("ADSLOGSTR(", "<caret>ADSLOGSTR(")),
        )
        assertEquals("ADSLOGSTR", adsLog.name)

        val adsConst = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("ADSLOG_MSGTYPE_HINT", "<caret>ADSLOG_MSGTYPE_HINT")),
        )
        assertEquals("ADSLOG_MSGTYPE_HINT", adsConst.name)

        // Builtin operator ADR & dynamic conversion INT_TO_LREAL
        val adrTarget = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("ADR(bOut)", "<caret>ADR(bOut)")),
        )
        assertEquals("ADR", adrTarget.name)

        val convTarget = assertInstanceOf(
            TcBuiltinDocElement::class.java,
            resolveAtMarker(code.replace("INT_TO_LREAL(42)", "<caret>INT_TO_LREAL(42)")),
        )
        assertEquals("INT_TO_LREAL", convTarget.name)

        // Verify StReferenceContributor + StReference directly via a capturing PsiReferenceRegistrar
        onEdt {
            val psiFile = fixture.configureByText(StFileType, code)
            ReadAction.run<RuntimeException> {
                val registered = mutableListOf<Pair<ElementPattern<out PsiElement>, PsiReferenceProvider>>()
                val registrar = object : PsiReferenceRegistrar() {
                    override fun <T : PsiElement> registerReferenceProvider(
                        pattern: ElementPattern<T>,
                        provider: PsiReferenceProvider,
                        priority: Double,
                    ) {
                        registered.add(pattern to provider)
                    }
                }
                StReferenceContributor().registerReferenceProviders(registrar)

                fun resolveViaContributor(element: PsiElement) =
                    registered
                        .filter { (pattern, _) -> pattern.accepts(element) }
                        .flatMap { (_, provider) -> provider.getReferencesByElement(element, ProcessingContext()).toList() }

                val qName = PsiTreeUtil.collectElementsOfType(psiFile, StQualifiedName::class.java)
                    .first { it.text == "TON" }
                val qRefs = resolveViaContributor(qName)
                assertTrue(qRefs.any { it is StReference && (it.resolve() as? TcBuiltinDocElement)?.name == "TON" })

                val memberExpr = PsiTreeUtil.collectElementsOfType(psiFile, StMemberAccessExpr::class.java).first()
                val memberRefs = resolveViaContributor(memberExpr)
                assertTrue(memberRefs.any { it is StReference && (it.resolve() as? TcBuiltinDocElement)?.name == "Q" })

                val refExpr = PsiTreeUtil.collectElementsOfType(psiFile, StRefExpr::class.java)
                    .first { it.text == "bOut" }
                val varRefs = resolveViaContributor(refExpr)
                assertTrue(varRefs.any { it is StReference && (it.resolve() as? StVarNameDecl)?.name == "bOut" })
            }
        }
    }

    // =========================================================================
    // 4. StFindUsagesProvider
    // =========================================================================

    @Test
    fun `StFindUsagesProvider provides words scanner and metadata for all StNamedElement declarations`() {
        val code = """
            (* Block comment with ignoredWord *)
            PROGRAM PRG_Main
            VAR
                nLocal : INT; // line comment ignoredAlso
                sMsg : STRING := 'ignoredInString';
            END_VAR
                nLocal := 1;
            END_PROGRAM

            FUNCTION_BLOCK FB_Unit
            VAR_INPUT
                bIn : BOOL;
            END_VAR
            METHOD PUBLIC DoWork : BOOL
                DoWork := TRUE;
            END_METHOD
            PROPERTY PUBLIC Speed : LREAL
            GET
                Speed := 0.0;
            END_GET
            END_PROPERTY
            ACTION Act_Stop:
            END_ACTION
            END_FUNCTION_BLOCK

            FUNCTION FC_Add : INT
                FC_Add := 1;
            END_FUNCTION

            INTERFACE I_Unit
            END_INTERFACE

            TYPE
                ST_Point : STRUCT
                    x : REAL;
                END_STRUCT;
                U_Data : UNION
                    dw : DWORD;
                END_UNION;
                E_State : (Idle, Running);
                T_Id : UDINT;
            END_TYPE
        """.trimIndent()

        // WordsScanner test
        val scanner = findUsagesProvider.wordsScanner
        assertInstanceOf(DefaultWordsScanner::class.java, scanner)
        val codeWords = mutableSetOf<String>()
        val commentWords = mutableSetOf<String>()
        val literalWords = mutableSetOf<String>()
        scanner.processWords(code) { occurrence ->
            val word = occurrence.baseText.subSequence(occurrence.start, occurrence.end).toString()
            when (occurrence.kind) {
                WordOccurrence.Kind.CODE -> codeWords.add(word)
                WordOccurrence.Kind.COMMENTS -> commentWords.add(word)
                WordOccurrence.Kind.LITERALS -> literalWords.add(word)
                else -> Unit
            }
            true
        }
        assertTrue("PRG_Main" in codeWords)
        assertTrue("nLocal" in codeWords)
        assertFalse("ignoredWord" in codeWords, "Comments must not be indexed as CODE identifier words")
        assertFalse("ignoredAlso" in codeWords, "Line comments must not be indexed as CODE identifier words")
        assertFalse("ignoredInString" in codeWords, "String literals must not be indexed as CODE identifier words")
        assertTrue("ignoredWord" in commentWords)
        assertTrue("ignoredAlso" in commentWords)
        assertTrue("ignoredInString" in literalWords)

        // PSI metadata test
        onEdt {
            val psiFile = fixture.configureByText(StFileType, code)
            ReadAction.run<RuntimeException> {
                val prg = PsiTreeUtil.findChildOfType(psiFile, StProgramDecl::class.java)!!
                val fb = PsiTreeUtil.findChildOfType(psiFile, StFunctionBlockDecl::class.java)!!
                val fn = PsiTreeUtil.findChildOfType(psiFile, StFunctionDecl::class.java)!!
                val iface = PsiTreeUtil.findChildOfType(psiFile, StInterfaceDecl::class.java)!!
                val method = PsiTreeUtil.findChildOfType(psiFile, StMethodDecl::class.java)!!
                val prop = PsiTreeUtil.findChildOfType(psiFile, StPropertyDecl::class.java)!!
                val action = PsiTreeUtil.findChildOfType(psiFile, StActionDecl::class.java)!!
                val struct = PsiTreeUtil.findChildOfType(psiFile, StStructTypeDef::class.java)!!
                val union = PsiTreeUtil.findChildOfType(psiFile, StUnionTypeDef::class.java)!!
                val enumDef = PsiTreeUtil.findChildOfType(psiFile, StEnumTypeDef::class.java)!!
                val alias = PsiTreeUtil.findChildOfType(psiFile, StAliasTypeDef::class.java)!!
                val enumVal = PsiTreeUtil.findChildOfType(psiFile, StEnumValue::class.java)!!
                val allVars = PsiTreeUtil.collectElementsOfType(psiFile, StVarNameDecl::class.java)
                val localVar = allVars.first { it.name == "nLocal" }
                val inputParam = allVars.first { it.name == "bIn" }
                val structField = allVars.first { it.name == "x" }

                val namedElements: List<StNamedElement> = listOf(
                    prg, fb, fn, iface, method, prop, action,
                    struct, union, enumDef, alias, enumVal, localVar, inputParam, structField,
                )
                assertTrue(namedElements.all { findUsagesProvider.canFindUsagesFor(it) })
                assertFalse(findUsagesProvider.canFindUsagesFor(psiFile))

                assertEquals("program", findUsagesProvider.getType(prg))
                assertEquals("function block", findUsagesProvider.getType(fb))
                assertEquals("function", findUsagesProvider.getType(fn))
                assertEquals("interface", findUsagesProvider.getType(iface))
                assertEquals("method", findUsagesProvider.getType(method))
                assertEquals("property", findUsagesProvider.getType(prop))
                assertEquals("action", findUsagesProvider.getType(action))
                assertEquals("struct", findUsagesProvider.getType(struct))
                assertEquals("union", findUsagesProvider.getType(union))
                assertEquals("enum", findUsagesProvider.getType(enumDef))
                assertEquals("type alias", findUsagesProvider.getType(alias))
                assertEquals("enum value", findUsagesProvider.getType(enumVal))
                assertEquals("variable", findUsagesProvider.getType(localVar))
                assertEquals("parameter", findUsagesProvider.getType(inputParam))
                assertEquals("field", findUsagesProvider.getType(structField))

                assertEquals("DoWork", findUsagesProvider.getDescriptiveName(method))
                assertEquals("DoWork", findUsagesProvider.getNodeText(method, false))
                assertEquals("FB_Unit.DoWork : BOOL", findUsagesProvider.getNodeText(method, true))
                assertEquals("E_State.Idle", findUsagesProvider.getNodeText(enumVal, true))
                assertEquals("ST_Point.x : REAL", findUsagesProvider.getNodeText(structField, true))
            }
        }
    }

    // =========================================================================
    // 5. StDocumentationProvider (User Symbols + Beckhoff Builtins)
    // =========================================================================

    @Test
    fun `StDocumentationProvider renders rich Quick-Doc HTML for user symbols and Beckhoff builtins`() {
        val code = """
            (* Drives a belt conveyor with speed ramping *)
            FUNCTION_BLOCK PUBLIC FB_Belt EXTENDS FB_Base IMPLEMENTS I_Belt
            VAR_INPUT
                bRun : BOOL := FALSE; // Starts the belt motor
            END_VAR
            VAR_OUTPUT
                bRunning : BOOL;
            END_VAR
            METHOD PUBLIC SetSpeed : BOOL
            VAR_INPUT
                fTarget : LREAL;
            END_VAR
                SetSpeed := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK

            TYPE ST_Info :
            STRUCT
                nCode : INT;
            END_STRUCT
            END_TYPE

            PROGRAM MAIN
            VAR
                fbBelt : FB_Belt;
                stInfo : ST_Info;
                fbTon : TON;
            END_VAR
                fbTon(IN := TRUE, PT := T#500ms);
                ADSLOGSTR(msgCtrlMask := ADSLOG_MSGTYPE_HINT, msgFmtStr := '%s', strArg := 'ok');
                fbBelt.SetSpeed(fTarget := 1.5);
            END_PROGRAM
        """.trimIndent()

        // 1) User FB Quick-Doc (from reference fbBelt : FB_Belt)
        val (fbDocTarget, fbOrig) = customDocTargetAtMarker(code.replace("fbBelt : FB_Belt;", "fbBelt : <caret>FB_Belt;"))
        assertNotNull(fbDocTarget)
        val fbDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(fbDocTarget, fbOrig) } }!!
        assertTrue(fbDoc.contains("FUNCTION_BLOCK"))
        assertTrue(fbDoc.contains("FB_Belt"))
        assertTrue(fbDoc.contains("EXTENDS FB_Base"))
        assertTrue(fbDoc.contains("IMPLEMENTS I_Belt"))
        assertTrue(fbDoc.contains("Drives a belt conveyor with speed ramping"))
        assertTrue(fbDoc.contains("bRun : BOOL"))
        assertTrue(fbDoc.contains("bRunning : BOOL"))
        assertTrue(fbDoc.contains("METHOD SetSpeed : BOOL"))

        // 2) User Variable Quick-Doc with inline comment
        val (varDocTarget, varOrig) = customDocTargetAtMarker(code.replace("bRun : BOOL", "<caret>bRun : BOOL"))
        val varDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(varDocTarget, varOrig) } }!!
        assertTrue(varDoc.contains("VAR_INPUT"))
        assertTrue(varDoc.contains("bRun : BOOL := FALSE"))
        assertTrue(varDoc.contains("Starts the belt motor"))
        assertNotNull(onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.getQuickNavigateInfo(varDocTarget, varOrig) } })

        // 3) User Struct Quick-Doc
        val (structTarget, structOrig) = customDocTargetAtMarker(code.replace("stInfo : ST_Info;", "stInfo : <caret>ST_Info;"))
        val structDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(structTarget, structOrig) } }!!
        assertTrue(structDoc.contains("TYPE ST_Info : STRUCT"))
        assertTrue(structDoc.contains("nCode : INT"))

        // 4) Builtin TON Quick-Doc
        val (tonTarget, tonOrig) = customDocTargetAtMarker(code.replace("fbTon : TON;", "fbTon : <caret>TON;"))
        assertInstanceOf(TcBuiltinDocElement::class.java, tonTarget)
        val tonDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(tonTarget, tonOrig) } }!!
        assertTrue(tonDoc.contains("FUNCTION_BLOCK TON"))
        assertTrue(tonDoc.contains("On-delay timer"))
        assertTrue(tonDoc.contains("IN : BOOL"))
        assertTrue(tonDoc.contains("PT : TIME"))
        assertTrue(tonDoc.contains("Q : BOOL"))
        assertTrue(tonDoc.contains("ET : TIME"))
        val tonQuick = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.getQuickNavigateInfo(tonTarget, tonOrig) } }!!
        assertTrue(tonQuick.contains("FUNCTION_BLOCK TON"))

        // 5) Builtin ADSLOGSTR Quick-Doc
        val (adsTarget, adsOrig) = customDocTargetAtMarker(code.replace("ADSLOGSTR(", "<caret>ADSLOGSTR("))
        assertInstanceOf(TcBuiltinDocElement::class.java, adsTarget)
        val adsDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(adsTarget, adsOrig) } }!!
        assertTrue(adsDoc.contains("ADSLOGSTR"))
        assertTrue(adsDoc.contains("msgCtrlMask : DWORD"))
        assertTrue(adsDoc.contains("msgFmtStr : T_MaxString"))
        assertTrue(adsDoc.contains("strArg : T_MaxString"))
        assertTrue(adsDoc.contains("DINT"))
        val adsQuick = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.getQuickNavigateInfo(adsTarget, adsOrig) } }!!
        assertTrue(adsQuick.contains("FUNCTION ADSLOGSTR"))

        // 6) Cross-file Quick-Doc on TcResolvedSymbolElement from real TcPOU fixture
        val dir = "doc_${caseCounter.incrementAndGet()}"
        createTempVirtualFile("$dir/POUs/FB_Conveyor.TcPOU", loadFixtureBytes("FB_Conveyor.TcPOU"))
        val mainVf = createTempVirtualFile("$dir/POUs/MAIN.TcPOU", loadFixtureBytes("MAIN.TcPOU"))
        val provider = TcStFileEditorProvider()
        val mainEditor = onEdt { provider.createEditor(fixture.project, mainVf) as TcStFileEditor }
        try {
            val mainPsi = onEdt {
                ReadAction.compute<PsiFile, RuntimeException> {
                    PsiDocumentManager.getInstance(fixture.project).getPsiFile(mainEditor.getStDocument())!!
                }
            }
            val mainText = onEdt { mainEditor.getStDocument().text }
            val offset = mainText.indexOf("FB_Conveyor;")
            val target = onEdt {
                ReadAction.compute<PsiElement?, RuntimeException> {
                    val leaf = mainPsi.findElementAt(offset)
                    docProvider.getCustomDocumentationElement(mainEditor.editor, mainPsi, leaf, offset)
                }
            }
            assertInstanceOf(TcResolvedSymbolElement::class.java, target)
            val crossDoc = onEdt { ReadAction.compute<String?, RuntimeException> { docProvider.generateDoc(target, null) } }!!
            assertTrue(crossDoc.contains("FUNCTION_BLOCK FB_Conveyor EXTENDS FB_BaseUnit IMPLEMENTS I_Conveyor"))
            assertTrue(crossDoc.contains("bEnable : BOOL"))
            assertTrue(crossDoc.contains("DriveState : ST_DriveState"))
            assertTrue(crossDoc.contains("FB_Conveyor.TcPOU"))
        } finally {
            runOnEdt {
                if (!Disposer.isDisposed(mainEditor)) {
                    Disposer.dispose(mainEditor)
                }
            }
        }
    }
}
