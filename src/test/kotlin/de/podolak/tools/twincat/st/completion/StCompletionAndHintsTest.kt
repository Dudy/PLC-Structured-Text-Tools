package de.podolak.tools.twincat.st.completion

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionContributorEP
import com.intellij.codeInsight.hints.declarative.HintColorKind
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayActionData
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayPayload
import com.intellij.codeInsight.hints.declarative.InlayPosition
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.PresentationTreeBuilder
import com.intellij.codeInsight.hints.declarative.SharedBypassCollector
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.LanguageParameterInfo
import com.intellij.lang.parameterInfo.ParameterInfoHandler
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.extensions.DefaultPluginDescriptor
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.UserDataHolderEx
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import de.podolak.tools.twincat.st.index.TcSymbolService
import de.podolak.tools.twincat.st.lang.StFileType
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.xml.TcStProjector
import de.podolak.tools.twincat.st.xml.TcXmlParser
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.awt.Color

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StCompletionAndHintsTest {

    private lateinit var fixture: CodeInsightTestFixture

    @BeforeAll
    fun setUpFixture() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val builder = factory.createLightFixtureBuilder(
            LightProjectDescriptor.EMPTY_PROJECT_DESCRIPTOR,
            "StCompletionAndHintsTest",
        )
        fixture = factory.createCodeInsightFixture(builder.fixture)
        fixture.setUp()

        // Programmatically register EPs under testRootDisposable since plugin.xml is managed separately
        val descriptor = PluginManagerCore.getPlugin(PluginId.getId("de.twincat.st.plugin"))
            ?: DefaultPluginDescriptor("de.twincat.st.plugin")
        val completionEp = CompletionContributorEP(
            StLanguage.id,
            StCompletionContributor::class.java.name,
            descriptor,
        )
        CompletionContributor.EP.point.registerExtension(completionEp, fixture.testRootDisposable)
        LanguageParameterInfo.INSTANCE.addExplicitExtension(
            StLanguage,
            StParameterInfoHandler(),
            fixture.testRootDisposable,
        )

        loadProjectSymbolsIntoService()
    }

    @AfterAll
    fun tearDownFixture() {
        fixture.tearDown()
    }

    private fun loadProjectSymbolsIntoService() {
        val symbolService = TcSymbolService.getInstance(fixture.project)
        val fixtureFiles = listOf(
            "FB_Conveyor.TcPOU",
            "FC_ScaleValue.TcPOU",
            "ST_DriveState.TcDUT",
            "E_MachineMode.TcDUT",
            "U_RawBytes.TcDUT",
            "GVL_Plant.TcGVL",
        )
        for (name in fixtureFiles) {
            val bytes = javaClass.getResourceAsStream("/fixtures/$name")?.use { it.readAllBytes() }
                ?: error("Missing test fixture resource: /fixtures/$name")
            val model = TcXmlParser.parseBytes(bytes, fileName = name)
            val projected = TcStProjector.project(model).stText
            symbolService.updateFromProjectedSt("virtual://fixtures/$name", projected)
        }

        // Base FB + Interface + Unqualified GVL + Unqualified Enum + Struct/Pointer helpers
        symbolService.updateLiveBuffer(
            "virtual://extra/ProjectTypes.st",
            """
            INTERFACE I_Conveyor
            METHOD Start : BOOL
            VAR_INPUT
                fRequestedSpeed : LREAL;
            END_VAR
            END_METHOD
            END_INTERFACE

            FUNCTION_BLOCK FB_BaseUnit
            VAR_INPUT
                bBasePower : BOOL;
            END_VAR
            VAR_OUTPUT
                bBaseReady : BOOL;
            END_VAR
            METHOD PUBLIC BaseDiagnose : UDINT
            VAR_INPUT
                nChannel : UINT;
            END_VAR
            END_METHOD
            PROPERTY PUBLIC UnitId : UDINT
            GET
            END_GET
            END_PROPERTY
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )

        symbolService.updateFromProjectedSt(
            "virtual://extra/GVL_Shared.TcGVL",
            """
            VAR_GLOBAL
                nSharedCounter : UDINT := 0;
                bSystemReady : BOOL := TRUE;
            END_VAR
            """.trimIndent(),
        )
    }

    private fun completeAtCaret(codeWithCaret: String): List<String> =
        EdtTestUtil.runInEdtAndGet(
            ThrowableComputable {
                fixture.configureByText(StFileType, codeWithCaret)
                val elements = fixture.completeBasic()
                elements?.map { it.lookupString } ?: fixture.lookupElementStrings.orEmpty()
            },
        )

    // =========================================================================
    // 1. Dot-Member Completion
    // =========================================================================

    @Test
    fun `dot completion on STRUCT, UNION, ENUM, GVL (including qualified_only), and builtin TON`() {
        // STRUCT
        val structMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                stDrive : ST_DriveState;
            END_VAR
            stDrive.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            structMembers.containsAll(
                listOf("bEnabled", "bFault", "fActualVelocity", "fActualTorque", "nErrorId", "sStatusText"),
            ),
            "Expected ST_DriveState fields, got: $structMembers",
        )

        // UNION
        val unionMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                uRaw : U_RawBytes;
            END_VAR
            uRaw.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            unionMembers.containsAll(listOf("aBytes", "aWords", "nDword", "fReal")),
            "Expected U_RawBytes fields, got: $unionMembers",
        )

        // ENUM (qualified_only)
        val enumMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                eMode : E_MachineMode;
            END_VAR
            eMode := E_MachineMode.<caret>;
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            enumMembers.containsAll(listOf("Idle", "Manual", "Auto", "Maintenance", "Error")),
            "Expected E_MachineMode enum values, got: $enumMembers",
        )

        // GVL (qualified_only)
        val gvlMembers = completeAtCaret(
            """
            PROGRAM P_Test
            GVL_Plant.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            gvlMembers.containsAll(listOf("bEmergencyStopOk", "nActiveStation", "fMaxLineSpeed", "sPlantName")),
            "Expected GVL_Plant variables, got: $gvlMembers",
        )

        // Builtin FB (TON)
        val tonMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                fbTimer : TON;
            END_VAR
            fbTimer.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            tonMembers.containsAll(listOf("IN", "PT", "Q", "ET")),
            "Expected TON parameters, got: $tonMembers",
        )
    }

    @Test
    fun `dot completion on FB (own + inherited), THIS^, SUPER^, chained access, and unwrapped POINTER or ARRAY`() {
        // FB instance: variables, methods, properties, actions + inherited from FB_BaseUnit
        val fbMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                fbConv : FB_Conveyor;
            END_VAR
            fbConv.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            fbMembers.containsAll(
                listOf(
                    "bEnable",
                    "bResetError",
                    "DriveState",
                    "TargetSpeed",
                    "Reset",
                    "Start",
                    "IsRunning",
                    "Act_EmergencyStop",
                    "bBasePower",
                    "BaseDiagnose",
                    "UnitId",
                ),
            ),
            "Expected FB_Conveyor own & inherited members, got: $fbMembers",
        )

        // Chained a.b. (fbConv.DriveState.)
        val chainedMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                fbConv : FB_Conveyor;
            END_VAR
            fbConv.DriveState.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            chainedMembers.containsAll(listOf("bEnabled", "fActualVelocity", "nErrorId")),
            "Expected chained ST_DriveState fields, got: $chainedMembers",
        )

        // Unwrapping POINTER TO / REFERENCE TO / ARRAY[...] OF
        val ptrMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                pDrive : POINTER TO ST_DriveState;
            END_VAR
            pDrive^.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(ptrMembers.containsAll(listOf("bEnabled", "sStatusText")), "Expected POINTER TO unwrap: $ptrMembers")

        val arrMembers = completeAtCaret(
            """
            PROGRAM P_Test
            VAR
                aDrives : ARRAY[0..3] OF ST_DriveState;
            END_VAR
            aDrives[0].<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(arrMembers.containsAll(listOf("bEnabled", "fActualTorque")), "Expected ARRAY OF unwrap: $arrMembers")

        // THIS^. inside FB_Conveyor method
        val thisMembers = completeAtCaret(
            """
            FUNCTION_BLOCK FB_Conveyor EXTENDS FB_BaseUnit
            VAR_INPUT
                bEnable : BOOL;
            END_VAR
            METHOD PUBLIC Check : BOOL
            THIS^.<caret>
            END_METHOD
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )
        assertTrue(
            thisMembers.containsAll(listOf("bEnable", "Check", "bBasePower", "BaseDiagnose")),
            "Expected THIS^. members, got: $thisMembers",
        )

        // SUPER^. inside FB_Conveyor method (must contain base members, NOT derived-only members)
        val superMembers = completeAtCaret(
            """
            FUNCTION_BLOCK FB_Conveyor EXTENDS FB_BaseUnit
            VAR_INPUT
                bDerivedOnly : BOOL;
            END_VAR
            METHOD PUBLIC Check : BOOL
            SUPER^.<caret>
            END_METHOD
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )
        assertTrue(
            superMembers.containsAll(listOf("bBasePower", "bBaseReady", "BaseDiagnose", "UnitId")),
            "Expected SUPER^. base members, got: $superMembers",
        )
        assertFalse(superMembers.contains("bDerivedOnly"), "SUPER^. must not include derived-only members")
    }

    // =========================================================================
    // 2. Type-Position Completion
    // =========================================================================

    @Test
    fun `type-position completion after colon, OF, TO, EXTENDS, and IMPLEMENTS`() {
        val afterColon = completeAtCaret(
            """
            PROGRAM P_Types
            VAR
                myVar : <caret>
            END_VAR
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            afterColon.containsAll(
                listOf("BOOL", "INT", "DINT", "LREAL", "STRING", "TIME", "ST_DriveState", "E_MachineMode", "FB_Conveyor", "I_Conveyor", "TON", "TOF", "R_TRIG"),
            ),
            "Expected elementary types, DUTs, FBs, Interfaces, and builtin FBs after ':', got: $afterColon",
        )
        assertFalse(afterColon.contains("IF"), "Control-flow keyword IF must not appear in type position")
        assertFalse(afterColon.contains("END_VAR"), "END_VAR must not appear in type position")

        val afterExtends = completeAtCaret(
            """
            FUNCTION_BLOCK FB_Custom EXTENDS <caret>
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )
        assertTrue(
            afterExtends.containsAll(listOf("FB_Conveyor", "FB_BaseUnit", "TON")),
            "Expected FBs after EXTENDS, got: $afterExtends",
        )
        assertFalse(afterExtends.contains("FB_Custom"), "EXTENDS should not suggest the declaring FB itself")
        assertFalse(afterExtends.contains("BOOL"), "EXTENDS on FB should not suggest elementary types")

        val afterImplements = completeAtCaret(
            """
            FUNCTION_BLOCK FB_Custom IMPLEMENTS <caret>
            END_FUNCTION_BLOCK
            """.trimIndent(),
        )
        assertTrue(afterImplements.contains("I_Conveyor"), "Expected interfaces after IMPLEMENTS: $afterImplements")
        assertFalse(afterImplements.contains("FB_BaseUnit"), "IMPLEMENTS should only suggest interfaces")
    }

    // =========================================================================
    // 3. General Completion, qualified_only Isolation & Comment/String Suppression
    // =========================================================================

    @Test
    fun `general completion offers keywords, locals, unqualified globals, builtins, and excludes qualified_only GVL vars`() {
        val general = completeAtCaret(
            """
            PROGRAM P_Main
            VAR
                localCounter : DINT;
                fbDrive : FB_Conveyor;
            END_VAR
            <caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(
            general.containsAll(
                listOf(
                    "IF",
                    "CASE",
                    "FOR",
                    "WHILE",
                    "REPEAT",
                    "RETURN",
                    "EXIT",
                    "VAR",
                    "END_VAR",
                    "localCounter",
                    "fbDrive",
                    "nSharedCounter",
                    "bSystemReady",
                    "GVL_Plant",
                    "E_MachineMode",
                    "FC_ScaleValue",
                    "ADSLOGSTR",
                    "ADSLOGDINT",
                    "ADSLOGLREAL",
                    "ADR",
                    "SIZEOF",
                    "ADSLOG_MSGTYPE_HINT",
                ),
            ),
            "Expected keywords, locals, unqualified globals, GVLs, functions, and builtins in general completion",
        )

        // qualified_only GVL variables (GVL_Plant) and qualified_only enum values (E_MachineMode) must NOT leak unqualified
        assertFalse(general.contains("fMaxLineSpeed"), "qualified_only GVL var must not leak unqualified")
        assertFalse(general.contains("bEmergencyStopOk"), "qualified_only GVL var must not leak unqualified")
        assertFalse(general.contains("Maintenance"), "qualified_only ENUM value must not leak unqualified")
    }

    @Test
    fun `completion is suppressed inside comments and string literals`() {
        val inLineComment = completeAtCaret(
            """
            PROGRAM P_Comment
            VAR
                x : INT;
            END_VAR
            // x.<caret>
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(inLineComment.isEmpty(), "Completion must be suppressed in line comments, got: $inLineComment")

        val inBlockComment = completeAtCaret(
            """
            PROGRAM P_Comment
            VAR
                x : INT;
            END_VAR
            (* <caret> *)
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(inBlockComment.isEmpty(), "Completion must be suppressed in block comments, got: $inBlockComment")

        val inString = completeAtCaret(
            """
            PROGRAM P_Str
            VAR
                s : STRING := '<caret>';
            END_VAR
            END_PROGRAM
            """.trimIndent(),
        )
        assertTrue(inString.isEmpty(), "Completion must be suppressed in string literals, got: $inString")
    }

    // =========================================================================
    // 4. StParameterInfoHandler (Signatures, Positional & Named Tracking)
    // =========================================================================

    @Test
    fun `parameter info resolves signatures and tracks positional and named arguments`() {
        val handler = StParameterInfoHandler()
        assertTrue(DumbAware::class.java.isAssignableFrom(StParameterInfoHandler::class.java))

        // Positional FB call: fbTimer(TRUE, T#500ms)
        val positionalCode = """
            PROGRAM P_Params
            VAR
                fbTimer : TON;
                fbConv : FB_Conveyor;
                fRes : LREAL;
                bOk : BOOL;
            END_VAR
            fbTimer(TRUE, T#500ms);
            ADSLOGSTR(ADSLOG_MSGTYPE_HINT, 'Val=%s', 'ok');
            fbConv.Start(42.5);
            fRes := FC_ScaleValue(10.0, 0.0, 100.0, 0.0, 1.0);
            fbTimer(PT := T#2s, IN := TRUE, Q => bOk);
            END_PROGRAM
        """.trimIndent()

        EdtTestUtil.runInEdtAndWait(
            com.intellij.util.ThrowableRunnable {
                val psiFile = fixture.configureByText(StFileType, positionalCode)
                val editor = fixture.editor
                ReadAction.run<RuntimeException> {
                    // 1. Positional TON call: arg 0 ("TRUE") and arg 1 ("T#500ms")
                    val trueOffset = positionalCode.indexOf("TRUE, T#500ms")
                    val createCtx0 = TestCreateParameterInfoContext(fixture.project, editor, psiFile, trueOffset)
                    val owner0 = handler.findElementForParameterInfo(createCtx0)
                    assertNotNull(owner0, "Expected parameter info owner for TON call")
                    val sigTon = createCtx0.itemsToShow?.single() as? TcCallableSignature
                    assertNotNull(sigTon)
                    assertEquals("TON", sigTon!!.name)
                    assertEquals(listOf("IN", "PT", "Q", "ET"), sigTon.parameters.map { it.name })

                    val upd0 = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, trueOffset, owner0!!, arrayOf(sigTon))
                    handler.updateParameterInfo(owner0, upd0)
                    assertEquals(0, upd0.currentParam, "Expected index 0 (IN) at first positional arg")

                    val ptValOffset = positionalCode.indexOf("T#500ms")
                    val upd1 = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, ptValOffset, owner0, arrayOf(sigTon))
                    handler.updateParameterInfo(owner0, upd1)
                    assertEquals(1, upd1.currentParam, "Expected index 1 (PT) at second positional arg")

                    // Verify UI highlight range for index 1 ("PT : TIME")
                    val uiCtx = TestParameterInfoUIContext(owner0, currentParameterIndex = 1)
                    handler.updateUI(sigTon, uiCtx)
                    assertNotNull(uiCtx.presentedText)
                    assertEquals(
                        "PT : TIME",
                        uiCtx.presentedText!!.substring(uiCtx.highlightStart, uiCtx.highlightEnd),
                    )

                    // 2. Builtin function ADSLOGSTR: 3rd positional arg ('ok') -> index 2 (strArg)
                    val strArgOffset = positionalCode.indexOf("'ok'")
                    val createAds = TestCreateParameterInfoContext(fixture.project, editor, psiFile, strArgOffset)
                    val adsOwner = handler.findElementForParameterInfo(createAds)
                    assertNotNull(adsOwner)
                    val sigAds = createAds.itemsToShow?.single() as TcCallableSignature
                    assertEquals("ADSLOGSTR", sigAds.name)
                    val updAds = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, strArgOffset, adsOwner!!, arrayOf(sigAds))
                    handler.updateParameterInfo(adsOwner, updAds)
                    assertEquals(2, updAds.currentParam, "Expected index 2 (strArg) in ADSLOGSTR")

                    // 3. Method call fbConv.Start(42.5)
                    val methodArgOffset = positionalCode.indexOf("42.5")
                    val createMethod = TestCreateParameterInfoContext(fixture.project, editor, psiFile, methodArgOffset)
                    val methodOwner = handler.findElementForParameterInfo(createMethod)
                    assertNotNull(methodOwner)
                    val sigMethod = createMethod.itemsToShow?.single() as TcCallableSignature
                    assertEquals("Start", sigMethod.name)
                    assertEquals(listOf("fRequestedSpeed"), sigMethod.parameters.map { it.name })

                    // 4. Function call FC_ScaleValue(...)
                    val fnArgOffset = positionalCode.indexOf("100.0")
                    val createFn = TestCreateParameterInfoContext(fixture.project, editor, psiFile, fnArgOffset)
                    val fnOwner = handler.findElementForParameterInfo(createFn)
                    assertNotNull(fnOwner)
                    val sigFn = createFn.itemsToShow?.single() as TcCallableSignature
                    assertEquals("FC_ScaleValue", sigFn.name)
                    val updFn = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, fnArgOffset, fnOwner!!, arrayOf(sigFn))
                    handler.updateParameterInfo(fnOwner, updFn)
                    assertEquals(2, updFn.currentParam, "Expected index 2 (fInMax) in FC_ScaleValue")

                    // 5. Named argument tracking: fbTimer(PT := T#2s, IN := TRUE, Q => bOk)
                    val namedPtOffset = positionalCode.indexOf("T#2s")
                    val createNamed = TestCreateParameterInfoContext(fixture.project, editor, psiFile, namedPtOffset)
                    val namedOwner = handler.findElementForParameterInfo(createNamed)!!
                    val updNamedPt = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, namedPtOffset, namedOwner, arrayOf(sigTon))
                    handler.updateParameterInfo(namedOwner, updNamedPt)
                    assertEquals(1, updNamedPt.currentParam, "Named arg PT := must highlight index 1 (PT) even when first")

                    val namedInOffset = positionalCode.lastIndexOf("TRUE")
                    val updNamedIn = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, namedInOffset, namedOwner, arrayOf(sigTon))
                    handler.updateParameterInfo(namedOwner, updNamedIn)
                    assertEquals(0, updNamedIn.currentParam, "Named arg IN := must highlight index 0 (IN)")

                    val namedQOffset = positionalCode.indexOf("bOk)")
                    val updNamedQ = TestUpdateParameterInfoContext(fixture.project, editor, psiFile, namedQOffset, namedOwner, arrayOf(sigTon))
                    handler.updateParameterInfo(namedOwner, updNamedQ)
                    assertEquals(2, updNamedQ.currentParam, "Named output arg Q => must highlight index 2 (Q)")
                }
            },
        )
    }

    // =========================================================================
    // 5. StInlayHintsProvider (Declarative Inlay Hints API 2026.3)
    // =========================================================================

    @Test
    fun `inlay hints provider uses modern declarative API and emits parameter hints for positional calls only`() {
        val provider = StInlayHintsProvider()
        assertTrue(InlayHintsProvider::class.java.isAssignableFrom(StInlayHintsProvider::class.java))
        assertTrue(DumbAware::class.java.isAssignableFrom(StInlayHintsProvider::class.java))

        val code = """
            PROGRAM P_Hints
            VAR
                fbTimer : TON;
                fbConv : FB_Conveyor;
                IN : BOOL;
                PT : TIME;
                fRequestedSpeed : LREAL;
                bDone : BOOL;
            END_VAR
            fbTimer(TRUE, T#500ms);
            fbTimer(IN := TRUE, PT := T#500ms, Q => bDone);
            fbTimer(IN, PT);
            fbConv.Start(75.0);
            fbConv.Start(fRequestedSpeed);
            ADSLOGDINT(16#10, 'Count=%d', 42);
            END_PROGRAM
        """.trimIndent()

        val collected = collectHints(provider, code)
        val byTextAtOffset = collected.map { code.substring(it.offset).takeWhile { ch -> ch != ',' && ch != ')' } to it }

        // Positional fbTimer(TRUE, T#500ms) -> IN: at TRUE, PT: at T#500ms
        assertEquals(
            listOf(
                code.indexOf("TRUE, T#500ms") to "IN:",
                code.indexOf("T#500ms);") to "PT:",
                code.indexOf("75.0);") to "fRequestedSpeed:",
                code.indexOf("16#10,") to "msgCtrlMask:",
                code.indexOf("'Count=%d'") to "msgFmtStr:",
                code.indexOf("42);") to "dintArg:",
            ),
            collected.map { it.offset to it.text },
            "Unexpected inlay hints: $byTextAtOffset",
        )

        // All parameter hints use HintColorKind.Parameter
        assertTrue(collected.all { it.hintFormat.colorKind == HintColorKind.Parameter })

        // Named arguments and parameter-name-matching arguments must be suppressed
        val namedStart = code.indexOf("fbTimer(IN := TRUE")
        val namedEnd = code.indexOf("bDone);")
        assertTrue(
            collected.none { it.offset in namedStart..namedEnd },
            "Named call arguments must not receive inlay hints",
        )

        val matchingStart = code.indexOf("fbTimer(IN, PT)")
        val matchingEnd = code.indexOf("fbConv.Start(75.0)")
        assertTrue(
            collected.none { it.offset in matchingStart until matchingEnd },
            "Arguments matching parameter names (IN, PT) must not receive inlay hints",
        )

        val matchingMethodOffset = code.indexOf("fRequestedSpeed);")
        assertTrue(
            collected.none { it.offset == matchingMethodOffset },
            "Argument matching method parameter name must not receive inlay hint",
        )
    }

    private data class RecordedHint(
        val offset: Int,
        val text: String,
        val tooltip: String?,
        val hintFormat: HintFormat,
    )

    private fun collectHints(provider: StInlayHintsProvider, code: String): List<RecordedHint> =
        EdtTestUtil.runInEdtAndGet(
            ThrowableComputable {
                val psiFile = fixture.configureByText(StFileType, code)
                val editor = fixture.editor
                ReadAction.compute<List<RecordedHint>, RuntimeException> {
                    val collector = provider.createCollector(psiFile, editor) as SharedBypassCollector
                    val hints = mutableListOf<RecordedHint>()
                    val sink = object : InlayTreeSink {
                        override fun addPresentation(
                            position: InlayPosition,
                            payloads: List<InlayPayload>?,
                            tooltip: String?,
                            hintFormat: HintFormat,
                            builder: PresentationTreeBuilder.() -> Unit,
                        ) {
                            val inlinePos = position as InlineInlayPosition
                            val textBuilder = StringBuilder()
                            val treeBuilder = object : PresentationTreeBuilder {
                                override fun list(builder: PresentationTreeBuilder.() -> Unit) {
                                    builder()
                                }

                                override fun collapsibleList(
                                    state: com.intellij.codeInsight.hints.declarative.CollapseState,
                                    expandedState: com.intellij.codeInsight.hints.declarative.CollapsiblePresentationTreeBuilder.() -> Unit,
                                    collapsedState: com.intellij.codeInsight.hints.declarative.CollapsiblePresentationTreeBuilder.() -> Unit,
                                ) = Unit

                                override fun text(text: String, actionData: InlayActionData?) {
                                    textBuilder.append(text)
                                }

                                override fun clickHandlerScope(
                                    actionData: InlayActionData,
                                    builder: PresentationTreeBuilder.() -> Unit,
                                ) {
                                    builder()
                                }
                            }
                            treeBuilder.builder()
                            hints.add(RecordedHint(inlinePos.offset, textBuilder.toString(), tooltip, hintFormat))
                        }

                        override fun whenOptionEnabled(optionId: String, block: () -> Unit) {
                            block()
                        }
                    }

                    psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
                        override fun visitElement(element: PsiElement) {
                            collector.collectFromElement(element, sink)
                            super.visitElement(element)
                        }
                    })
                    hints.sortedBy { it.offset }
                }
            },
        )

    // =========================================================================
    // Test Doubles for ParameterInfo Contexts
    // =========================================================================

    private class TestCreateParameterInfoContext(
        private val project: Project,
        private val editor: Editor,
        private val file: PsiFile,
        private val offset: Int,
    ) : CreateParameterInfoContext {
        private var items: Array<Any>? = null
        private var highlighted: PsiElement? = null

        override fun getProject(): Project = project
        override fun getFile(): PsiFile = file
        override fun getOffset(): Int = offset
        override fun getEditor(): Editor = editor
        override fun getParameterListStart(): Int = offset
        override fun getItemsToShow(): Array<Any>? = items
        override fun setItemsToShow(items: Array<Any>?) {
            this.items = items
        }
        override fun showHint(element: PsiElement, offset: Int, handler: ParameterInfoHandler<*, *>) = Unit
        override fun getHighlightedElement(): PsiElement? = highlighted
        override fun setHighlightedElement(elements: PsiElement?) {
            this.highlighted = elements
        }
    }

    private class TestUpdateParameterInfoContext(
        private val project: Project,
        private val editor: Editor,
        private val file: PsiFile,
        private val offset: Int,
        private var owner: PsiElement,
        private val objects: Array<Any>,
    ) : UpdateParameterInfoContext {
        var currentParam: Int = -1
        private var highlightedParam: Any? = null
        private val customData = UserDataHolderBase()

        override fun getProject(): Project = project
        override fun getFile(): PsiFile = file
        override fun getOffset(): Int = offset
        override fun getEditor(): Editor = editor
        override fun removeHint() = Unit
        override fun setParameterOwner(o: PsiElement?) {
            if (o != null) owner = o
        }
        override fun getParameterOwner(): PsiElement = owner
        override fun setHighlightedParameter(parameter: Any?) {
            highlightedParam = parameter
        }
        override fun getHighlightedParameter(): Any? = highlightedParam
        override fun setCurrentParameter(index: Int) {
            currentParam = index
        }
        override fun isUIComponentEnabled(index: Int): Boolean = true
        override fun setUIComponentEnabled(index: Int, enabled: Boolean) = Unit
        override fun getParameterListStart(): Int = offset
        override fun getObjectsToView(): Array<Any> = objects
        override fun isPreservedOnHintHidden(): Boolean = false
        override fun setPreservedOnHintHidden(value: Boolean) = Unit
        override fun isInnermostContext(): Boolean = true
        override fun isSingleParameterInfo(): Boolean = false
        override fun getCustomContext(): UserDataHolderEx = customData
    }

    private class TestParameterInfoUIContext(
        private val owner: PsiElement,
        private val currentParameterIndex: Int,
    ) : ParameterInfoUIContext {
        var presentedText: String? = null
        var highlightStart: Int = -1
        var highlightEnd: Int = -1
        private var enabled = true

        override fun setupUIComponentPresentation(
            text: String,
            highlightStartOffset: Int,
            highlightEndOffset: Int,
            isDisabled: Boolean,
            strikeout: Boolean,
            isDisabledBeforeHighlight: Boolean,
            background: Color?,
        ): String {
            presentedText = text
            highlightStart = highlightStartOffset
            highlightEnd = highlightEndOffset
            return text
        }

        override fun setupRawUIComponentPresentation(htmlText: String) {
            presentedText = htmlText
        }

        override fun isUIComponentEnabled(): Boolean = enabled
        override fun setUIComponentEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
        override fun getCurrentParameterIndex(): Int = currentParameterIndex
        override fun getParameterOwner(): PsiElement = owner
        override fun isSingleOverload(): Boolean = true
        override fun isSingleParameterInfo(): Boolean = false
        override fun getDefaultParameterColor(): Color = Color.LIGHT_GRAY
    }
}
